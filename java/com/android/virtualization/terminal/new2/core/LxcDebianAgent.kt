package com.android.virtualization.terminal.new2.core

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import com.android.virtualization.debian.aidl.IDebianService
import com.android.virtualization.debian.aidl.IFileSystemObserverCallback
import com.android.virtualization.debian.aidl.ISftpServerCallback
import com.android.virtualization.debian.aidl.IVmActivePortListener
import com.android.virtualization.debian.aidl.IVmLogCallback
import com.android.virtualization.debian.aidl.IVmUrlCallback
import com.android.virtualization.debian.aidl.IVmUrlResponseCallback
import com.android.virtualization.debian.aidl.RecentFileInfo
import com.android.virtualization.debian.aidl.SearchFileInfo
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONObject

class LxcDebianServiceBinder(
    private val agentSocketPath: String,
    private val onShutdownRequested: () -> Unit,
) : IDebianService.Stub() {

    private val alive = AtomicBoolean(true)
    private val openSockets = ConcurrentHashMap<String, LocalSocket>()
    private val wantedStreams = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var portListener: IVmActivePortListener? = null
    @Volatile private var urlCallback: IVmUrlCallback? = null
    @Volatile private var fsObserver: IFileSystemObserverCallback? = null

    fun close() {
        if (alive.compareAndSet(true, false)) {
            wantedStreams.clear()
            openSockets.values.forEach { try { it.close() } catch (_: Exception) {} }
            openSockets.clear()
        }
    }

    private fun connect(): LocalSocket {
        val sock = LocalSocket(LocalSocket.SOCKET_STREAM)
        sock.connect(LocalSocketAddress(agentSocketPath, LocalSocketAddress.Namespace.FILESYSTEM))
        return sock
    }

    private fun rpc(req: JSONObject, timeoutMs: Int = 5000): JSONObject? {
        return try {
            connect().use { sock ->
                sock.soTimeout = timeoutMs
                val out = BufferedWriter(OutputStreamWriter(sock.outputStream, StandardCharsets.UTF_8))
                val inp = BufferedReader(InputStreamReader(sock.inputStream, StandardCharsets.UTF_8))
                out.write(req.toString())
                out.newLine()
                out.flush()
                val line = inp.readLine() ?: return null
                JSONObject(line)
            }
        } catch (e: Exception) {
            Log.d(TAG, "agent rpc failed for ${req.optString("cmd")}: ${e.message}")
            null
        }
    }

    private fun startStream(key: String, req: JSONObject, onEvent: (JSONObject, BufferedWriter) -> Unit) {
        stopStream(key)
        if (!alive.get()) return
        wantedStreams.add(key)
        thread(name = "LxcAgent-$key", isDaemon = true) {
            while (alive.get() && wantedStreams.contains(key)) {
                var sock: LocalSocket? = null
                var connected = false
                var linesReceived = 0
                try {
                    sock = connect()
                    connected = true
                    openSockets[key] = sock
                    val out = BufferedWriter(OutputStreamWriter(sock.outputStream, StandardCharsets.UTF_8))
                    val inp = BufferedReader(InputStreamReader(sock.inputStream, StandardCharsets.UTF_8))
                    out.write(req.toString())
                    out.newLine()
                    out.flush()
                    while (alive.get() && wantedStreams.contains(key)) {
                        val line = inp.readLine() ?: break
                        linesReceived++
                        onEvent(JSONObject(line), out)
                    }
                } catch (_: Exception) {
                    if (!alive.get() || !wantedStreams.contains(key)) break
                } finally {
                    openSockets.remove(key, sock)
                    try { sock?.close() } catch (_: Exception) {}
                }
                if (!alive.get() || !wantedStreams.contains(key)) break
                if (connected && linesReceived == 0 && key.startsWith("log_")) break
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun stopStream(key: String) {
        wantedStreams.remove(key)
        openSockets.remove(key)?.let { try { it.close() } catch (_: Exception) {} }
    }

    override fun setVmActivePortListener(listener: IVmActivePortListener?) {
        portListener = listener
        if (listener == null) {
            stopStream("ports")
            return
        }
        startStream("ports", JSONObject().put("cmd", "watch_ports")) { msg, _ ->
            if (msg.optString("event") == "ports") {
                val arr = msg.optJSONArray("ports") ?: return@startStream
                val list = ArrayList<IVmActivePortListener.ActivePort>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val ap = IVmActivePortListener.ActivePort()
                    ap.port = obj.optInt("port", 0)
                    ap.comm = obj.optString("comm", "")
                    if (ap.port > 0) list.add(ap)
                }
                portListener?.reportActivePorts(list)
            }
        }
    }

    override fun setVmUrlCallback(callback: IVmUrlCallback?) {
        urlCallback = callback
        if (callback == null) {
            stopStream("urls")
            return
        }
        startStream("urls", JSONObject().put("cmd", "watch_urls")) { msg, _ ->
            if (msg.optString("event") == "open_url") {
                val reqId = msg.optString("id")
                val url = msg.optString("url")
                val cb = urlCallback
                if (cb == null || url.isEmpty()) {
                    rpc(JSONObject().put("cmd", "url_result").put("id", reqId).put("handled", false))
                    return@startStream
                }
                cb.openUrl(
                    url,
                    object : IVmUrlResponseCallback.Stub() {
                        override fun onUrlHandled(handled: Boolean) {
                            thread(isDaemon = true) {
                                rpc(JSONObject().put("cmd", "url_result").put("id", reqId).put("handled", handled))
                            }
                        }
                    },
                )
            }
        }
    }

    override fun requestStorageBalloon(availableBytes: Long) {
        // LXC dir: rootfs shares /data dynamically; nothing to balloon.
    }

    override fun startStreamingLogs(source: String, callback: IVmLogCallback?) {
        val key = "log_$source"
        if (callback == null) {
            stopStream(key)
            return
        }
        startStream(key, JSONObject().put("cmd", "stream_logs").put("source", source)) { msg, _ ->
            if (msg.optString("event") == "log") {
                callback.onLogLine(msg.optString("line", ""))
            }
        }
    }

    override fun startSftpServer(token: String, callback: ISftpServerCallback?) {
        if (callback == null) return
        thread(name = "LxcAgent-SftpInit", isDaemon = true) {
            for (attempt in 1..20) {
                if (!alive.get()) return@thread
                val resp = rpc(JSONObject().put("cmd", "register_sftp_token").put("token", token))
                if (resp?.optBoolean("ok", false) == true) {
                    callback.onSftpServerStarted(SFTP_VIRTUAL_PORT)
                    return@thread
                }
                try { Thread.sleep(500) } catch (_: InterruptedException) { return@thread }
            }
            callback.onSftpServerFailed("Guest agent unreachable on $agentSocketPath")
        }
    }

    override fun setFileSystemObserver(observer: IFileSystemObserverCallback?) {
        fsObserver = observer
        if (observer == null) {
            stopStream("fs")
            return
        }
        startStream("fs", JSONObject().put("cmd", "watch_fs")) { msg, _ ->
            if (msg.optString("event") == "fs_events") {
                val arr = msg.optJSONArray("paths") ?: return@startStream
                val paths = Array(arr.length()) { i -> arr.optString(i, "") }.filter { it.isNotEmpty() }.toTypedArray()
                if (paths.isNotEmpty()) fsObserver?.onFileSystemEvents(paths)
            }
        }
    }

    override fun querySearchFiles(rootPath: String, query: String, limit: Int): List<SearchFileInfo> {
        val resp = rpc(
            JSONObject()
                .put("cmd", "search_files")
                .put("root", rootPath)
                .put("query", query)
                .put("limit", limit),
            timeoutMs = 8000,
        ) ?: return emptyList()
        val arr = resp.optJSONArray("files") ?: return emptyList()
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            SearchFileInfo().apply {
                path = obj.optString("path", "")
                isDir = obj.optBoolean("isDir", false)
                size = obj.optLong("size", 0L)
                lastModifiedMs = obj.optLong("lastModifiedMs", 0L)
            }
        }
    }

    override fun queryRecentFiles(rootPath: String, limit: Int): List<RecentFileInfo> {
        val resp = rpc(
            JSONObject()
                .put("cmd", "recent_files")
                .put("root", rootPath)
                .put("limit", limit),
            timeoutMs = 8000,
        ) ?: return emptyList()
        val arr = resp.optJSONArray("files") ?: return emptyList()
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            RecentFileInfo().apply {
                path = obj.optString("path", "")
                size = obj.optLong("size", 0L)
                lastModifiedMs = obj.optLong("lastModifiedMs", 0L)
            }
        }
    }

    override fun updateClipboard(text: String) {
        rpc(JSONObject().put("cmd", "clipboard_set").put("text", text))
    }

    override fun readClipboard(): String {
        val resp = rpc(JSONObject().put("cmd", "clipboard_get")) ?: return ""
        return resp.optString("text", "")
    }

    override fun requestForwarding(guestTcpPort: Int, vsockPort: Int) {
        Log.d(TAG, "requestForwarding guest=$guestTcpPort vsock=$vsockPort (shared netns)")
    }

    fun requestShutdown() {
        onShutdownRequested()
    }

    companion object {
        private const val TAG = "LxcDebianService"
        const val SFTP_VIRTUAL_PORT = 4000
    }
}

class LxcGuestAgentBinder(
    private val debianService: LxcDebianServiceBinder,
) : LxcGuestAgent {
    override fun shutdownAsync() {
        debianService.requestShutdown()
    }
}

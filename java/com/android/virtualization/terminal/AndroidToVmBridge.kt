package com.android.virtualization.terminal

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.VmSocketAddress
import android.util.Log
import java.io.Closeable
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class AndroidToVmBridge(
    private val vmCid: Int,
    private val errorCallback: (String) -> Unit,
    private val vmPort: Int = 7681,
    public val secretKey: String = UUID.randomUUID().toString(),
    private val unixSocketPath: String? = null,
) {
    companion object {
        private const val TAG = "AndroidToVmBridge"
        private const val MAX_RETRIES = 600
        private const val RETRY_DELAY_MS = 100L
        private const val BUFFER_SIZE = 8192
    }

    private val authCookie = "access_token=$secretKey"
    private var serverSocket: ServerSocket? = null
    private val isRunning = AtomicBoolean(false)

    fun start(): Int? {
        if (isRunning.get()) return serverSocket?.localPort

        return try {
            val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            this.serverSocket = socket
            this.isRunning.set(true)

            val port = socket.localPort
            val target = unixSocketPath ?: "$vmCid:$vmPort"
            Log.i(TAG, "Bridge started on 127.0.0.1:$port (Target VM: $target)")

            thread(name = "Bridge-Listener") { listenLoop(socket) }
            port
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start bridge", e)
            null
        }
    }

    fun stop() {
        if (isRunning.compareAndSet(true, false)) {
            try {
                serverSocket?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error while closing server socket", e)
            }
            serverSocket = null
        }
    }

    private fun listenLoop(socket: ServerSocket) {
        try {
            while (isRunning.get()) {
                val clientSocket = socket.accept()
                thread(name = "Bridge-Client") { handleClient(clientSocket) }
            }
        } catch (e: Exception) {
            if (isRunning.get()) {
                Log.w(TAG, "Accept loop stopped unexpectedly", e)
            } else {
                Log.d(TAG, "Accept loop finished")
            }
        }
    }

    private class VmStream(
        val input: InputStream,
        val output: OutputStream,
        val closer: Closeable,
    )

    private fun handleClient(clientSocket: Socket) {
        var vmStream: VmStream? = null
        try {
            val clientIn = clientSocket.getInputStream()
            val clientOut = clientSocket.getOutputStream()

            val buffer = ByteArray(4096)
            val bytesRead = clientIn.read(buffer)
            if (bytesRead == -1) return

            val headers = String(buffer, 0, bytesRead, StandardCharsets.UTF_8)

            if (!headers.contains(authCookie)) {
                Log.w(TAG, "Auth failed: Missing cookie")
                clientOut.write("HTTP/1.1 403 Forbidden\r\n\r\nAccess Denied".toByteArray())
                return
            }

            vmStream = connectWithRetry()
            if (vmStream == null) {
                clientOut.write("HTTP/1.1 504 Gateway Timeout\r\n\r\nVM Not Ready".toByteArray())
                return
            }

            vmStream.output.write(buffer, 0, bytesRead)
            vmStream.output.flush()

            val closeConnection = {
                try { clientSocket.close() } catch (_: Exception) {}
                try { vmStream.closer.close() } catch (_: Exception) {}
            }

            val t1 = thread {
                pipe("Client->VM", clientIn, vmStream.output)
                closeConnection()
            }
            val t2 = thread {
                pipe("VM->Client", vmStream.input, clientOut)
                closeConnection()
            }
            t1.join()
            t2.join()
        } catch (e: Exception) {
            Log.d(TAG, "Session ended: ${e.message}")
        } finally {
            try { clientSocket.close() } catch (_: Exception) {}
            try { vmStream?.closer?.close() } catch (_: Exception) {}
        }
    }

    private fun connectWithRetry(): VmStream? {
        val uPath = unixSocketPath
        if (uPath != null) {
            val addr = LocalSocketAddress(uPath, LocalSocketAddress.Namespace.FILESYSTEM)
            for (i in 1..MAX_RETRIES) {
                if (!isRunning.get()) return null
                var ls: LocalSocket? = null
                try {
                    ls = LocalSocket(LocalSocket.SOCKET_STREAM)
                    ls.connect(addr)
                    val s = ls
                    return VmStream(s.inputStream, s.outputStream, Closeable { s.close() })
                } catch (_: Exception) {
                    try { ls?.close() } catch (_: Exception) {}
                    try { Thread.sleep(Constants.adjustTimeout(RETRY_DELAY_MS)) } catch (_: InterruptedException) {}
                }
            }
            Log.e(TAG, "Unix socket connection failed after $MAX_RETRIES attempts: $uPath")
            errorCallback("VM connection failed")
            return null
        }

        val vmAddress = VmSocketAddress(vmPort, vmCid)
        for (i in 1..MAX_RETRIES) {
            if (!isRunning.get()) return null
            var fd: FileDescriptor? = null
            try {
                fd = Os.socket(OsConstants.AF_VSOCK, OsConstants.SOCK_STREAM, 0)
                Os.connect(fd, vmAddress)
                val connectedFd = fd
                return VmStream(
                    FileInputStream(connectedFd),
                    FileOutputStream(connectedFd),
                    Closeable {
                        if (connectedFd.valid()) {
                            try { Os.close(connectedFd) } catch (_: Exception) {}
                        }
                    },
                )
            } catch (_: ErrnoException) {
                if (fd != null && fd.valid()) {
                    try { Os.close(fd) } catch (_: Exception) {}
                }
                try { Thread.sleep(Constants.adjustTimeout(RETRY_DELAY_MS)) } catch (_: InterruptedException) {}
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error in connectWithRetry", e)
                return null
            }
        }
        Log.e(TAG, "VM connection failed after $MAX_RETRIES attempts")
        errorCallback("VM connection failed")
        return null
    }

    private fun pipe(direction: String, input: InputStream, output: OutputStream) {
        val buf = ByteArray(BUFFER_SIZE)
        var len: Int
        try {
            while (input.read(buf).also { len = it } != -1) {
                output.write(buf, 0, len)
                output.flush()
            }
        } catch (e: Exception) {
            Log.d(TAG, "Pipe [$direction] closed: ${e.message}")
        }
    }
}

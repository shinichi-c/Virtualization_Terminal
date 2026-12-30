package com.android.virtualization.terminal

import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.Cleaner
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.AbstractList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock
import org.json.JSONObject

class SftpClient(pfd: ParcelFileDescriptor, token: String) : AutoCloseable {
    private val nativePtr = AtomicLong(0L)
    private val closeLock = ReentrantReadWriteLock()
    private val ioLock = ReentrantLock()
    private val nextTransferId = AtomicLong(1)
    private val activeCancels = ConcurrentHashMap<Long, AtomicBoolean>()

    private val isNativeMode: Boolean
    private var streamPfd: ParcelFileDescriptor? = null
    private var streamIn: BufferedInputStream? = null
    private var streamOut: FileOutputStream? = null
    private val closed = AtomicBoolean(false)
    private var cleanable: Cleaner.Cleanable? = null

    fun generateTransferId(): Long = nextTransferId.getAndIncrement()

    init {
        if (nativeAvailable) {
            isNativeMode = true
            var ptr = 0L
            var registeredCleanable: Cleaner.Cleanable? = null
            try {
                ptr = nativeInit(pfd, token)
                if (ptr == 0L) throw IOException("Failed to initialize native SFTP client")
                nativePtr.set(ptr)
                val c = sCleaner.register(this, CleanupTask(ptr))
                cleanable = c
                registeredCleanable = c
                Log.d(TAG, "Native SFTP client initialized")
            } catch (t: Throwable) {
                if (registeredCleanable != null) registeredCleanable.clean()
                else if (ptr != 0L) nativeClose(ptr)
                throw t
            }
        } else {
            isNativeMode = false
            streamPfd = pfd
            val input = BufferedInputStream(FileInputStream(pfd.fileDescriptor), 65536)
            val output = FileOutputStream(pfd.fileDescriptor)
            streamIn = input
            streamOut = output
            try {
                val resp = rpcLocked(JSONObject().put("cmd", "sftp_session").put("token", token))
                if (!resp.optBoolean("ok", false)) {
                    throw IOException(resp.optString("error", "SFTP handshake failed"))
                }
                Log.d(TAG, "LXC agent SFTP client initialized")
            } catch (t: Throwable) {
                try { pfd.close() } catch (_: Exception) {}
                throw t
            }
        }
    }

    override fun close() {
        closeLock.writeLock().withLock {
            if (isNativeMode) {
                val ptr = nativePtr.getAndSet(0L)
                if (ptr != 0L) {
                    cleanable?.clean()
                    Log.d(TAG, "Native SFTP client closed")
                }
            } else if (closed.compareAndSet(false, true)) {
                activeCancels.values.forEach { it.set(true) }
                try { streamPfd?.close() } catch (_: Exception) {}
                streamPfd = null
                streamIn = null
                streamOut = null
                Log.d(TAG, "LXC agent SFTP client closed")
            }
        }
    }

    private class CleanupTask(private val ptr: Long) : Runnable {
        override fun run() {
            if (ptr != 0L) nativeClose(ptr)
        }
    }

    private fun readLineUtf8(input: BufferedInputStream): String {
        val baos = ByteArrayOutputStream(256)
        while (true) {
            val b = input.read()
            if (b == -1) throw EOFException("SFTP agent socket closed")
            if (b == '\n'.code) break
            baos.write(b)
        }
        return baos.toString(StandardCharsets.UTF_8.name())
    }

    private fun readExactBytes(input: BufferedInputStream, dest: ByteArray, length: Int) {
        var off = 0
        while (off < length) {
            val n = input.read(dest, off, length - off)
            if (n == -1) throw EOFException("Unexpected EOF reading SFTP payload")
            off += n
        }
    }

    private fun rpcLocked(req: JSONObject): JSONObject {
        val input = streamIn ?: throw IllegalStateException("SFTP client is closed")
        val output = streamOut ?: throw IllegalStateException("SFTP client is closed")
        output.write((req.toString() + "\n").toByteArray(StandardCharsets.UTF_8))
        output.flush()
        val line = readLineUtf8(input)
        val resp = JSONObject(line)
        if (!resp.optBoolean("ok", false)) {
            val msg = resp.optString("error", "SFTP error")
            if (resp.optBoolean("security", false)) throw SecurityException(msg)
            throw IOException(msg)
        }
        return resp
    }

    private fun parseFile(obj: JSONObject): SftpFile = SftpFile(
        name = obj.optString("name", ""),
        size = obj.optLong("size", 0L),
        isDir = obj.optBoolean("isDir", false),
        lastModified = obj.optLong("lastModified", 0L),
    )

    @Throws(IOException::class)
    fun listDir(path: String): List<SftpFile> = closeLock.readLock().withLock {
        if (isNativeMode) {
            val bytes = nativeListDir(getNativePtrOrThrow(), path) ?: return emptyList()
            return LazySftpFileList(ByteBuffer.wrap(bytes))
        }
        ioLock.withLock {
            val resp = rpcLocked(JSONObject().put("op", "list").put("path", path))
            val arr = resp.optJSONArray("entries") ?: return emptyList()
            return List(arr.length()) { i -> parseFile(arr.getJSONObject(i)) }
        }
    }

    private class LazySftpFileList(buffer: ByteBuffer) : AbstractList<SftpFile>() {
        private val fileInfoList = FileInfoList.getRootAsFileInfoList(buffer)
        override val size: Int = fileInfoList.entriesLength()
        override fun get(index: Int): SftpFile {
            val entry = fileInfoList.entries(index)
                ?: throw IndexOutOfBoundsException("Index: $index, Size: $size")
            return SftpFile(
                name = entry.name() ?: "",
                size = entry.size(),
                isDir = entry.isDir(),
                lastModified = entry.lastModified(),
            )
        }
    }

    @Throws(IOException::class)
    fun stat(path: String): SftpFile? = closeLock.readLock().withLock {
        if (isNativeMode) {
            val bytes = nativeStat(getNativePtrOrThrow(), path) ?: return null
            if (bytes.isEmpty()) return null
            val entry = FileInfo.getRootAsFileInfo(ByteBuffer.wrap(bytes))
            return SftpFile(
                name = entry.name() ?: "",
                size = entry.size(),
                isDir = entry.isDir(),
                lastModified = entry.lastModified(),
            )
        }
        ioLock.withLock {
            val resp = rpcLocked(JSONObject().put("op", "stat").put("path", path))
            if (!resp.optBoolean("exists", false)) return null
            return parseFile(resp.getJSONObject("file"))
        }
    }

    @Throws(IOException::class, SecurityException::class)
    fun readFile(path: String, pfd: ParcelFileDescriptor, transferId: Long) = closeLock.readLock().withLock {
        if (isNativeMode) {
            nativeReadFile(getNativePtrOrThrow(), path, pfd.fd, transferId)
            return@withLock
        }
        val cancelFlag = AtomicBoolean(false)
        activeCancels[transferId] = cancelFlag
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(pfd.dup()).use { out ->
                var offset = 0L
                val buf = ByteArray(CHUNK_SIZE)
                while (true) {
                    if (cancelFlag.get() || closed.get()) throw IOException("Transfer cancelled")
                    val readLen = ioLock.withLock {
                        val resp = rpcLocked(
                            JSONObject()
                                .put("op", "pread")
                                .put("path", path)
                                .put("offset", offset)
                                .put("len", CHUNK_SIZE)
                        )
                        val sz = resp.optInt("size", 0)
                        if (sz > 0) {
                            readExactBytes(streamIn!!, buf, sz)
                        }
                        sz
                    }
                    if (readLen <= 0) break
                    out.write(buf, 0, readLen)
                    offset += readLen
                }
                out.flush()
            }
        } finally {
            activeCancels.remove(transferId)
        }
    }

    @Throws(IOException::class)
    fun writeFile(path: String, pfd: ParcelFileDescriptor, transferId: Long) = closeLock.readLock().withLock {
        if (isNativeMode) {
            nativeWriteFile(getNativePtrOrThrow(), path, pfd.fd, transferId)
            return@withLock
        }
        val cancelFlag = AtomicBoolean(false)
        activeCancels[transferId] = cancelFlag
        try {
            ParcelFileDescriptor.AutoCloseInputStream(pfd.dup()).use { input ->
                val buf = ByteArray(CHUNK_SIZE)
                var offset = 0L
                var first = true
                while (true) {
                    if (cancelFlag.get() || closed.get()) throw IOException("Transfer cancelled")
                    val n = input.read(buf)
                    if (n <= 0) {
                        if (first) {
                            ioLock.withLock {
                                rpcLocked(
                                    JSONObject()
                                        .put("op", "pwrite")
                                        .put("path", path)
                                        .put("offset", 0)
                                        .put("len", 0)
                                        .put("truncate", true)
                                )
                            }
                        }
                        break
                    }
                    ioLock.withLock {
                        val output = streamOut ?: throw IllegalStateException("SFTP client is closed")
                        val req = JSONObject()
                            .put("op", "pwrite")
                            .put("path", path)
                            .put("offset", offset)
                            .put("len", n)
                            .put("truncate", first)
                        output.write((req.toString() + "\n").toByteArray(StandardCharsets.UTF_8))
                        output.write(buf, 0, n)
                        output.flush()
                        val resp = JSONObject(readLineUtf8(streamIn!!))
                        if (!resp.optBoolean("ok", false)) {
                            val msg = resp.optString("error", "SFTP write error")
                            if (resp.optBoolean("security", false)) throw SecurityException(msg)
                            throw IOException(msg)
                        }
                    }
                    first = false
                    offset += n
                }
            }
        } finally {
            activeCancels.remove(transferId)
        }
    }

    fun cancelTransfer(transferId: Long) {
        if (isNativeMode) {
            closeLock.readLock().withLock {
                val ptr = nativePtr.get()
                if (ptr != 0L) nativeCancelTransfer(ptr, transferId)
            }
        } else {
            activeCancels[transferId]?.set(true)
        }
    }

    @Throws(IOException::class)
    fun createDirectory(path: String) = closeLock.readLock().withLock {
        if (isNativeMode) { nativeCreateDirectory(getNativePtrOrThrow(), path); return@withLock }
        ioLock.withLock { rpcLocked(JSONObject().put("op", "mkdir").put("path", path)) }
    }

    @Throws(IOException::class)
    fun createFile(path: String) = closeLock.readLock().withLock {
        if (isNativeMode) { nativeCreateFile(getNativePtrOrThrow(), path); return@withLock }
        ioLock.withLock { rpcLocked(JSONObject().put("op", "create").put("path", path)) }
    }

    @Throws(IOException::class)
    fun removeDirectory(path: String) = closeLock.readLock().withLock {
        if (isNativeMode) { nativeRemoveDirectory(getNativePtrOrThrow(), path); return@withLock }
        ioLock.withLock { rpcLocked(JSONObject().put("op", "rmdir").put("path", path)) }
    }

    @Throws(IOException::class)
    fun removeFile(path: String) = closeLock.readLock().withLock {
        if (isNativeMode) { nativeRemoveFile(getNativePtrOrThrow(), path); return@withLock }
        ioLock.withLock { rpcLocked(JSONObject().put("op", "rm").put("path", path)) }
    }

    @Throws(IOException::class)
    fun rename(oldPath: String, newPath: String) = closeLock.readLock().withLock {
        if (isNativeMode) { nativeRename(getNativePtrOrThrow(), oldPath, newPath); return@withLock }
        ioLock.withLock { rpcLocked(JSONObject().put("op", "rename").put("old", oldPath).put("new", newPath)) }
    }

    @Throws(IOException::class)
    fun copyFile(sourcePath: String, targetPath: String) = closeLock.readLock().withLock {
        if (isNativeMode) { nativeCopyFile(getNativePtrOrThrow(), sourcePath, targetPath); return@withLock }
        ioLock.withLock { rpcLocked(JSONObject().put("op", "copy").put("src", sourcePath).put("dst", targetPath)) }
    }

    private fun getNativePtrOrThrow(): Long {
        val ptr = nativePtr.get()
        if (ptr == 0L) throw IllegalStateException("SFTP client is closed")
        return ptr
    }

    private external fun nativeListDir(ptr: Long, path: String): ByteArray?
    private external fun nativeStat(ptr: Long, path: String): ByteArray?
    private external fun nativeReadFile(ptr: Long, path: String, fd: Int, transferId: Long)
    private external fun nativeWriteFile(ptr: Long, path: String, fd: Int, transferId: Long)
    private external fun nativeCancelTransfer(ptr: Long, transferId: Long)
    private external fun nativeCreateDirectory(ptr: Long, path: String)
    private external fun nativeCreateFile(ptr: Long, path: String)
    private external fun nativeRemoveDirectory(ptr: Long, path: String)
    private external fun nativeRemoveFile(ptr: Long, path: String)
    private external fun nativeRename(ptr: Long, oldPath: String, newPath: String)
    private external fun nativeCopyFile(ptr: Long, sourcePath: String, targetPath: String)

    companion object {
        private const val TAG = "SftpClient"
        private const val CHUNK_SIZE = 65536
        private val sCleaner = Cleaner.create()

        private val nativeAvailable: Boolean = try {
            System.loadLibrary("sftp_client_jni")
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.i(TAG, "libsftp_client_jni not bundled; using LXC guest agent SFTP stream")
            false
        }

        @JvmStatic private external fun nativeInit(pfd: ParcelFileDescriptor, token: String): Long
        @JvmStatic private external fun nativeClose(ptr: Long)
    }
}

data class SftpFile(val name: String, val size: Long, val isDir: Boolean, val lastModified: Long)

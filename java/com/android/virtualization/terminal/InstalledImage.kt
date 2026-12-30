package com.android.virtualization.terminal

import android.content.Context
import androidx.annotation.VisibleForTesting
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZonedDateTime
import kotlin.math.ceil

public class InstalledImage private constructor(val installDir: Path) {
    val backupFile: Path = installDir.resolve(BACKUP_FILENAME)
    val configPath: Path = installDir.resolve(LxcConfigGenerator.CONTAINER_NAME).resolve("config")
    private val rootfsPath: Path = installDir.resolve(LxcConfigGenerator.CONTAINER_NAME).resolve("rootfs")
    private val marker: Path = installDir.resolve(MARKER_FILENAME)

    data class BuildInfo(
        val rawString: String,
        val target: String,
        val buildId: Int,
        val timestamp: ZonedDateTime,
    )

    val buildInfo: BuildInfo? by lazy { readBuildInfo() }

    private fun readBuildInfo(): BuildInfo? {
        val file = installDir.resolve("build_id")
        if (!Files.exists(file)) return null
        return try {
            val raw = java.io.BufferedReader(java.io.FileReader(file.toFile())).use { it.readLine() } ?: return null
            val pattern = """^(.*?)-(\d+)-(.*)$""".toRegex()
            val m = pattern.find(raw) ?: return null
            val (target, idStr, dateStr) = m.destructured
            val fmt = java.time.format.DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss z yyyy", java.util.Locale.US)
            BuildInfo(raw, target, idStr.toInt(), ZonedDateTime.parse(dateStr, fmt))
        } catch (_: Exception) {
            null
        }
    }
    var cidataBuildId: String? = "lxc"
        private set

    @VisibleForTesting
    public fun isInstalled(): Boolean = Files.exists(marker)

    fun isAidlGuestAgent(): Boolean = true

    fun isCompatible(context: Context): Boolean = true

    @Throws(IOException::class)
    fun uninstallFully() {
        Files.deleteIfExists(marker)
        try {
            LxcRootClient.cached()?.removeDir(installDir.toAbsolutePath().toString())
                ?: installDir.toFile().deleteRecursively()
        } catch (_: Exception) {
            installDir.toFile().deleteRecursively()
        }
    }

    @Throws(IOException::class)
    fun uninstallAndBackup(): Path {
        Files.deleteIfExists(marker)
        return backupFile
    }

    fun hasBackup(): Boolean = false

    @Throws(IOException::class)
    fun deleteBackup() {
        Files.deleteIfExists(backupFile)
    }

    @Throws(IOException::class)
    fun getApparentSize(): Long {
        return try {
            LxcRootClient.cached()?.getDirSizeBytes(rootfsPath.toAbsolutePath().toString()) ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    @Throws(IOException::class)
    fun getPhysicalSize(): Long = getApparentSize()

    @Throws(IOException::class)
    fun getSmallestSizePossible(): Long = getApparentSize()

    @Throws(IOException::class)
    fun resize(desiredSize: Long): Long = getApparentSize()

    @Throws(IOException::class)
    fun shrinkToMinimumSize(): Long = getApparentSize()

    @Throws(IOException::class)
    fun truncate(size: Long) {}

    companion object {
        private const val INSTALL_DIRNAME = "linux"
        private const val BACKUP_FILENAME = "root_part_backup"
        const val CIDATA_BUILD_ID_FILENAME = "cidata.build_id"
        const val MARKER_FILENAME: String = "completed"
        const val RESIZE_STEP_BYTES: Long = 4 shl 20
        const val RELEASE_YEAR: Int = 2026

        fun getDefault(context: Context): InstalledImage {
            val installDir = context.filesDir.toPath().resolve(INSTALL_DIRNAME)
            return InstalledImage(installDir)
        }

        internal fun roundUp(bytes: Long): Long =
            ceil(bytes.toDouble() / RESIZE_STEP_BYTES).toLong() * RESIZE_STEP_BYTES
    }
}

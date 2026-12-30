package com.android.virtualization.terminal.new2.core

import android.content.Context
import android.content.Intent
import android.util.Log
import com.android.virtualization.terminal.InstalledImage
import com.android.virtualization.terminal.LxcConfigGenerator
import com.android.virtualization.terminal.LxcRootClient
import com.android.virtualization.terminal.new2.util.LoggingMutableStateFlow
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream

object Installer {
    private const val TAG = "Installer"
    private lateinit var context: Context
    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var installedImage: InstalledImage

    private val _installState =
        LoggingMutableStateFlow(MutableStateFlow<InstallState>(InstallState.Checking), TAG)
    val installState: StateFlow<InstallState> = _installState.asStateFlow()

    private val _wifiOnly = MutableStateFlow(false)
    val wifiOnly = _wifiOnly.asStateFlow()

    private val _totalImageSizeBytes = MutableStateFlow(128L * 1024 * 1024)
    val totalImageSizeBytes = _totalImageSizeBytes.asStateFlow()

    var isMobileNetworkSupported: Boolean = false
        private set

    private var installJob: Job? = null
    val isInstalling: Boolean get() = installJob?.isActive == true

    fun initialize(context: Context) {
        this.context = context.applicationContext
        this.installedImage = InstalledImage.getDefault(this.context)
        _installState.value = InstallState.Checking
        repositoryScope.launch { checkInstallStatus() }
    }

    fun install() {
        if (installState.value.isStarted() || installState.value is InstallState.Installed) return
        installInternal()
    }

    fun upgrade() {
        if (installState.value.isStarted()) return
        installInternal()
    }

    private fun installInternal() {
        context.startForegroundService(Intent(context, VmService::class.java))
        installJob = repositoryScope.launch {
            val progressFlow = MutableStateFlow(0L)
            _installState.value = InstallState.Installing(progressFlow.asStateFlow(), true)
            val tmpXz = File(context.cacheDir, "rootfs.tar.xz")
            val tmpTar = File(context.cacheDir, "rootfs.tar")
            try {
                val root = LxcRootClient.getService(context)
                val rootfsDir = LxcConfigGenerator.rootfsDir(context).absolutePath
                val containerDir = LxcConfigGenerator.containerDir(context).absolutePath
                val extractedStamp = "$containerDir/.extracted"
                val markerPath = File(
                    LxcConfigGenerator.lxcBaseDir(context),
                    InstalledImage.MARKER_FILENAME
                ).absolutePath

                val alreadyExtracted = root.fileExists(extractedStamp) &&
                    root.execShell("test -x '$rootfsDir/bin/sh' || test -L '$rootfsDir/bin/sh'") == 0

                if (!alreadyExtracted) {
                    val candidates = listOf(
                        "/sdcard/linux/rootfs.tar.xz",
                        "/sdcard/linux/rootfs.tar.gz",
                        "/sdcard/linux/rootfs.tar",
                    )
                    val archive = candidates.firstOrNull { root.execShell("test -f '$it'") == 0 }
                        ?: throw IOException("Put rootfs.tar.xz in /sdcard/linux/")

                    root.removeDir(rootfsDir)
                    root.mkdirs(rootfsDir, "0755")
                    val tarPath = if (archive.endsWith(".xz")) {
                        val cpRc = root.execShell("cp '$archive' '${tmpXz.absolutePath}' && chmod 644 '${tmpXz.absolutePath}'")
                        if (cpRc != 0 || !tmpXz.exists()) {
                            throw IOException("Failed to copy $archive to cache (exit $cpRc)")
                        }
                        _totalImageSizeBytes.value = (tmpXz.length() * 3).coerceAtLeast(1L)
                        XZInputStream(BufferedInputStream(FileInputStream(tmpXz))).use { input ->
                            FileOutputStream(tmpTar).use { output ->
                                val buf = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    val r = input.read(buf)
                                    if (r <= 0) break
                                    output.write(buf, 0, r)
                                    total += r
                                    progressFlow.value = total
                                }
                            }
                        }
                        tmpXz.delete()
                        tmpTar.absolutePath
                    } else {
                        val sz = File(archive).length()
                        if (sz > 0) _totalImageSizeBytes.value = sz
                        archive
                    }

                    val code = root.extractRootfs(tarPath, rootfsDir)
                    tmpTar.delete()
                    if (code != 0) {
                        root.removeDir(rootfsDir)
                        throw IOException("tar failed (exit $code)")
                    }
                    progressFlow.value = _totalImageSizeBytes.value
                    root.writeTextFile(extractedStamp, "ok\n")
                }

                root.mkdirs(containerDir, "0755")
                root.mkdirs(LxcConfigGenerator.waylandHostDir(context).absolutePath, "0777")
                if (root.writeTextFile(
                        LxcConfigGenerator.configFile(context).absolutePath,
                        LxcConfigGenerator.buildConfig(context),
                    ) != 0
                ) {
                    throw IOException("Failed to write LXC config")
                }
                val env = LxcConfigGenerator.buildGuestEnv()
                root.writeTextFile("$rootfsDir/etc/environment", env)
                root.writeTextFile("$rootfsDir/etc/environment.d/10-app-gui.conf", env)
                root.writeTextFile(
                    "$rootfsDir/etc/profile.d/99-wayland.sh",
                    env.lines().filter { it.isNotBlank() }.joinToString("\n") { "export $it" } + "\n",
                )
                root.writeTextFile("$rootfsDir/etc/resolv.conf", "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
                if (root.writeTextFile(markerPath, "ok\n") != 0) {
                    throw IOException("Failed to write installation marker")
                }
                _installState.value = InstallState.Installed
            } catch (e: Exception) {
                Log.e(TAG, "LXC install failed", e)
                _installState.value = InstallState.Error(e, InstallState.ErrorCause.InstallFailedUnknown)
            } finally {
                tmpXz.delete()
                tmpTar.delete()
            }
        }
    }

    fun cancelInstall() { installJob?.cancel() }
    fun retryCheck() { repositoryScope.launch { checkInstallStatus() } }
    fun prepareForUninstall() { _installState.value = InstallState.Checking }
    suspend fun uninstall(backupRootfs: Boolean) {
        withContext(Dispatchers.IO) {
            try {
                _installState.value = InstallState.Checking
                installedImage.uninstallFully()
                checkInstallStatus()
            } catch (e: IOException) {
                _installState.value = InstallState.Error(e, InstallState.ErrorCause.UninstallFailed)
            }
        }
    }
    fun hasBackup(): Boolean = false
    suspend fun deleteBackup(): Boolean = true
    fun setWifiOnly(enabled: Boolean) { _wifiOnly.value = enabled }

    private suspend fun checkInstallStatus() = withContext(Dispatchers.IO) {
        _installState.value = if (installedImage.isInstalled()) {
            InstallState.Installed
        } else {
            InstallState.NotInstalled
        }
    }
}

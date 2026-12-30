package com.android.virtualization.terminal.new2.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.android.virtualization.terminal.ImageArchive
import com.android.virtualization.terminal.InstalledImage
import com.android.virtualization.terminal.LxcConfigGenerator
import com.android.virtualization.terminal.LxcRootClient
import com.android.virtualization.terminal.new2.util.LoggingMutableStateFlow
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Prevents background status checks from resetting an active download back to
 * Checking/NotInstalled.
 */
private class InstallStateFlow(private val original: MutableStateFlow<InstallState>) :
    MutableStateFlow<InstallState> by original {
    override var value: InstallState
        get() = original.value
        set(newValue) {
            if (shouldIgnore(original.value, newValue)) return
            original.value = newValue
        }

    override suspend fun emit(value: InstallState) {
        if (shouldIgnore(original.value, value)) return
        original.emit(value)
    }

    override fun tryEmit(value: InstallState): Boolean {
        if (shouldIgnore(original.value, value)) return false
        return original.tryEmit(value)
    }

    private fun shouldIgnore(current: InstallState, next: InstallState): Boolean {
        if (
            current.isStarted() &&
                (next is InstallState.Checking || next is InstallState.NotInstalled) &&
                Installer.isInstalling
        ) {
            Log.d("Installer", "Ignoring background update while installation is active.")
            return true
        }
        return false
    }
}

object Installer {
    private const val TAG = "Installer"
    private const val ESTIMATED_DOWNLOAD_SIZE = 607L * 1000 * 1000

    private lateinit var context: Context
    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var installedImage: InstalledImage

    private val _installState =
        InstallStateFlow(
            LoggingMutableStateFlow(MutableStateFlow(InstallState.Checking), TAG)
        )
    val installState: StateFlow<InstallState> = _installState.asStateFlow()

    private val _wifiOnly = MutableStateFlow(true)
    val wifiOnly = _wifiOnly.asStateFlow()

    private val _totalImageSizeBytes = MutableStateFlow(ESTIMATED_DOWNLOAD_SIZE)
    val totalImageSizeBytes = _totalImageSizeBytes.asStateFlow()

    var isMobileNetworkSupported: Boolean = false
        private set

    private var installJob: Job? = null

    val isInstalling: Boolean
        get() = installJob?.isActive == true

    fun initialize(context: Context) {
        this.context = context.applicationContext
        this.installedImage = InstalledImage.getDefault(this.context)
        this.isMobileNetworkSupported = checkMobileNetworkSupported(this.context)

        _installState.value = InstallState.Checking
        repositoryScope.launch { checkInstallStatus() }
        repositoryScope.launch { checkInstallSize() }
    }

    private fun checkMobileNetworkSupported(context: Context): Boolean {
        val pm = context.packageManager
        return pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) ||
            pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_DATA)
    }

    fun install() {
        if (installState.value.isStarted() || installState.value is InstallState.Installed) {
            return
        }
        installInternal()
    }

    fun upgrade() {
        if (installState.value.isStarted()) {
            return
        }
        installInternal()
    }

    private fun installInternal() {
        context.startForegroundService(Intent(context, VmService::class.java))
        installJob = repositoryScope.launch {
            val stagingDir = File(LxcConfigGenerator.lxcBaseDir(context), "_staging")
            NetworkMonitor(context).use { monitor ->
                val progressFlow = MutableStateFlow(0L)
                _installState.value =
                    InstallState.Installing(
                        progressFlow.asStateFlow(),
                        monitor.isWifiConnected.value,
                    )
                try {
                    // 1. Download & stream-extract official Debian images.tar.gz into staging dir.
                    stagingDir.deleteRecursively()
                    stagingDir.mkdirs()
                    downloadAndExtractStaging(monitor, stagingDir, progressFlow)

                    // 2. Unpack raw ext4 root_part into open LXC rootfs folder via root service.
                    val rootPart = File(stagingDir, "root_part")
                    if (!rootPart.exists()) {
                        throw IOException("Official archive did not contain root_part")
                    }

                    val root = LxcRootClient.getService(context)
                    val lxcBase = LxcConfigGenerator.lxcBaseDir(context)
                    val containerDir = LxcConfigGenerator.containerDir(context).absolutePath
                    val rootfsDir = LxcConfigGenerator.rootfsDir(context).absolutePath
                    val markerPath = File(lxcBase, InstalledImage.MARKER_FILENAME).absolutePath
                    val extractedStamp = "$containerDir/.extracted"

                    root.mkdirs(containerDir, "0755")
                    val extractRc = root.extractExt4ToDir(rootPart.absolutePath, rootfsDir)
                    if (extractRc != 0) {
                        root.removeDir(rootfsDir)
                        throw IOException("Failed to unpack root_part into open rootfs (exit $extractRc)")
                    }

                    // Preserve official build_id for reference if present.
                    val stagedBuildId = File(stagingDir, "build_id")
                    if (stagedBuildId.exists()) {
                        try {
                            Files.copy(
                                stagedBuildId.toPath(),
                                File(lxcBase, "build_id").toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                        } catch (_: Exception) {}
                    }

                    // Remove closed root_part and staging files; only open rootfs folder remains.
                    stagingDir.deleteRecursively()
                    root.removeDir(stagingDir.absolutePath)

                    // 3. Configure open Debian rootfs for LXC (hostname, hosts, fstab, env, dirs).
                    root.mkdirs(LxcConfigGenerator.waylandHostDir(context).absolutePath, "0777")
                    root.mkdirs("${LxcConfigGenerator.waylandHostDir(context).absolutePath}/xdg", "0700")
                    root.mkdirs(LxcConfigGenerator.sharedHostDir(context).absolutePath, "0755")
                    root.mkdirs("$rootfsDir/home/droid", "0755")
                    root.mkdirs("$rootfsDir/mnt/shared", "0755")

                    if (
                        root.writeTextFile(
                            LxcConfigGenerator.configFile(context).absolutePath,
                            LxcConfigGenerator.buildConfig(context),
                        ) != 0
                    ) {
                        throw IOException("Failed to write LXC config")
                    }

                    val hostName = LxcConfigGenerator.CONTAINER_NAME
                    root.writeTextFile("$rootfsDir/etc/hostname", "$hostName\n")
                    val existingHosts = root.readTextFile("$rootfsDir/etc/hosts")
                    root.writeTextFile(
                        "$rootfsDir/etc/hosts",
                        LxcConfigGenerator.patchHostsContent(existingHosts),
                    )

                    // Neutralize VM-only block device / virtiofs entries in /etc/fstab.
                    val existingFstab = root.readTextFile("$rootfsDir/etc/fstab")
                    if (existingFstab.isNotBlank()) {
                        if (!root.fileExists("$rootfsDir/etc/fstab.avf")) {
                            root.writeTextFile("$rootfsDir/etc/fstab.avf", existingFstab)
                        }
                        root.writeTextFile(
                            "$rootfsDir/etc/fstab",
                            LxcConfigGenerator.neutralizeFstab(existingFstab),
                        )
                    }

                    // Mask VM-only services that could stall or conflict under LXC.
                    root.execShell(
                        "mkdir -p '$rootfsDir/etc/systemd/system' && " +
                            "ln -sf /dev/null '$rootfsDir/etc/systemd/system/ttyd.service' && " +
                            "ln -sf /dev/null '$rootfsDir/etc/systemd/system/cloud-init.service' && " +
                            "ln -sf /dev/null '$rootfsDir/etc/systemd/system/cloud-init-local.service' && " +
                            "ln -sf /dev/null '$rootfsDir/etc/systemd/system/cloud-config.service' && " +
                            "ln -sf /dev/null '$rootfsDir/etc/systemd/system/cloud-final.service'"
                    )

                    val env = LxcConfigGenerator.buildGuestEnv()
                    root.writeTextFile("$rootfsDir/etc/environment", env)
                    root.mkdirs("$rootfsDir/etc/environment.d", "0755")
                    root.writeTextFile("$rootfsDir/etc/environment.d/10-app-gui.conf", env)
                    root.mkdirs("$rootfsDir/etc/profile.d", "0755")
                    root.writeTextFile(
                        "$rootfsDir/etc/profile.d/99-wayland.sh",
                        env.lines().filter { it.isNotBlank() }.joinToString("\n") { "export $it" } + "\n",
                    )
                    root.writeTextFile(
                        "$rootfsDir/etc/resolv.conf",
                        "nameserver 1.1.1.1\nnameserver 8.8.8.8\n",
                    )
                    root.writeTextFile(extractedStamp, "ok\n")
                    if (root.writeTextFile(markerPath, "ok\n") != 0) {
                        throw IOException("Failed to write installation marker")
                    }

                    _installState.value = InstallState.Installed
                } catch (e: CancellationException) {
                    stagingDir.deleteRecursively()
                    _installState.value = InstallState.NotInstalled
                } catch (e: IOException) {
                    Log.e(TAG, "Official Debian installation failed", e)
                    val cause =
                        if (e.message?.contains("No space left on device") == true) {
                            InstallState.ErrorCause.InstallFailedNoSpace
                        } else {
                            InstallState.ErrorCause.InstallFailedUnknown
                        }
                    stagingDir.deleteRecursively()
                    _installState.value = InstallState.Error(e, cause)
                } catch (e: Exception) {
                    Log.e(TAG, "Official Debian installation failed", e)
                    stagingDir.deleteRecursively()
                    _installState.value =
                        InstallState.Error(e, InstallState.ErrorCause.InstallFailedUnknown)
                }
            }
        }
    }

    fun cancelInstall() {
        installJob?.cancel()
        synchronized(this) { (this as Object).notifyAll() }
    }

    fun retryCheck() {
        repositoryScope.launch {
            checkInstallStatus()
            checkInstallSize()
        }
    }

    fun prepareForUninstall() {
        _installState.value = InstallState.Checking
    }

    suspend fun uninstall(backupRootfs: Boolean) {
        withContext(Dispatchers.IO) {
            try {
                _installState.value = InstallState.Checking
                installedImage.uninstallFully()
                checkInstallStatus()
            } catch (e: IOException) {
                Log.e(TAG, "Failed to uninstall container", e)
                _installState.value = InstallState.Error(e, InstallState.ErrorCause.UninstallFailed)
            }
        }
    }

    fun hasBackup(): Boolean = false

    suspend fun deleteBackup(): Boolean = true

    fun setWifiOnly(enabled: Boolean) {
        _wifiOnly.value = enabled
        synchronized(this) { (this as Object).notifyAll() }
    }

    private suspend fun downloadAndExtractStaging(
        monitor: NetworkMonitor,
        stagingDir: File,
        progressFlow: MutableStateFlow<Long>,
    ) {
        waitForNetwork(monitor)

        while (coroutineContextIsActive()) {
            try {
                val archive = ImageArchive.getDefault()
                _installState.value =
                    InstallState.Installing(
                        progressFlow.asStateFlow(),
                        monitor.isWifiConnected.value,
                    )
                waitForNetwork(monitor)
                archive
                    .extractArchiveOnly(stagingDir.toPath()) { inputStream ->
                        SuspendableInputStream(monitor, archive, inputStream)
                    }
                    .collect { bytesRead -> progressFlow.value = bytesRead }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (!coroutineContextIsActive()) {
                    throw CancellationException("Installation cancelled")
                }
                if (isPermanentError(e)) {
                    throw e
                }
                Log.w(TAG, "Download/extract failed, retrying...", e)
                delay(1000)
            }
        }
        throw CancellationException("Installation cancelled")
    }

    private fun coroutineContextIsActive(): Boolean = installJob?.isActive == true

    private fun isPermanentError(e: IOException): Boolean {
        if (e is java.io.FileNotFoundException) return true
        if (e is java.nio.file.AccessDeniedException) return true
        val msg = e.message
        if (msg != null && msg.contains("No space left on device")) return true
        return false
    }

    private suspend fun checkInstallStatus(): Unit =
        withContext(Dispatchers.IO) {
            if (!_installState.value.isUnset()) {
                return@withContext
            }
            val state =
                if (installedImage.isInstalled()) {
                    InstallState.Installed
                } else {
                    InstallState.NotInstalled
                }
            _installState.update { if (it.isUnset()) state else it }
        }

    private suspend fun checkInstallSize(): Unit =
        withContext(Dispatchers.IO) {
            for (retryCount in 1..3) {
                try {
                    val sz = ImageArchive.getDefault().getSize()
                    if (sz > 0L) {
                        _totalImageSizeBytes.value = sz
                        return@withContext
                    }
                } catch (_: IOException) {
                    delay(1000)
                }
            }
            Log.w(TAG, "Failed to get image size, using estimate")
        }

    private fun canInstall(monitor: NetworkMonitor): Boolean {
        if (ImageArchive.isLocalImage()) return true
        if (!monitor.isNetworkConnected.value) {
            Log.d(TAG, "cannot install because network disconnected")
            return false
        }
        if (isMobileNetworkSupported && wifiOnly.value && monitor.isNetworkMetered.value) {
            Log.d(TAG, "cannot install because wifi not available")
            return false
        }
        return true
    }

    private fun waitForNetwork(monitor: NetworkMonitor) {
        synchronized(Installer) {
            while (!Installer.canInstall(monitor)) {
                if (Installer.installJob?.isActive != true) {
                    throw CancellationException("Installation cancelled")
                }
                val currentState = Installer._installState.value
                if (currentState is InstallState.Installing) {
                    Installer._installState.value =
                        InstallState.InstallSuspended(currentState.progress)
                }
                try {
                    (Installer as Object).wait()
                } catch (e: InterruptedException) {
                    throw CancellationException("Installation interrupted")
                }
                if (Installer.installJob?.isActive != true) {
                    throw CancellationException("Installation cancelled")
                }
            }
            val currentState = Installer._installState.value
            if (currentState is InstallState.InstallSuspended) {
                Installer._installState.value =
                    InstallState.Installing(currentState.progress, monitor.isWifiConnected.value)
            }
        }
    }

    private class SuspendableInputStream(
        private val monitor: NetworkMonitor,
        private val archive: ImageArchive,
        initialInputStream: InputStream,
    ) : InputStream() {
        private var inputStream = initialInputStream
        private var position = 0L

        @Throws(IOException::class)
        override fun read(buf: ByteArray, offset: Int, numToRead: Int): Int {
            while (true) {
                try {
                    Installer.waitForNetwork(monitor)
                    val result = inputStream.read(buf, offset, numToRead)
                    if (result != -1) {
                        position += result
                    }
                    return result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    Log.d(TAG, "Read error, attempting to resume at $position", e)
                    reconnect()
                }
            }
        }

        @Throws(IOException::class)
        override fun read(): Int {
            while (true) {
                try {
                    Installer.waitForNetwork(monitor)
                    val result = inputStream.read()
                    if (result != -1) {
                        position++
                    }
                    return result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    Log.d(TAG, "Read error, attempting to resume at $position", e)
                    reconnect()
                }
            }
        }

        override fun close() {
            try {
                inputStream.close()
            } catch (_: IOException) {}
        }

        private fun reconnect() {
            Installer.waitForNetwork(monitor)
            try {
                inputStream.close()
            } catch (_: IOException) {}
            try {
                inputStream = archive.getInputStream(position)
            } catch (e: IOException) {
                Log.e(TAG, "Failed to reconnect at offset $position: ${e.message}")
            }
        }
    }

    private class NetworkMonitor(context: Context) : AutoCloseable {
        private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)

        private val _isNetworkConnected = MutableStateFlow(false)
        val isNetworkConnected = _isNetworkConnected.asStateFlow()

        private val _isNetworkMetered = MutableStateFlow(false)
        val isNetworkMetered = _isNetworkMetered.asStateFlow()

        private val _isWifiConnected = MutableStateFlow(false)
        val isWifiConnected = _isWifiConnected.asStateFlow()

        private val networkCallback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {}

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    processCapabilities(networkCapabilities)
                }

                override fun onLost(network: Network) {
                    updateNetworkState(isConnected = false, isWifi = false, isMetered = false)
                }
            }

        init {
            val network = connectivityManager?.activeNetwork
            val caps = network?.let { connectivityManager.getNetworkCapabilities(it) }
            processCapabilities(caps)
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
        }

        override fun close() {
            try {
                connectivityManager?.unregisterNetworkCallback(networkCallback)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Failed to unregister network callback", e)
            }
        }

        private fun processCapabilities(caps: NetworkCapabilities?) {
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val isConnected =
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val isMetered =
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
            updateNetworkState(isConnected, isWifi, isMetered)
        }

        private fun updateNetworkState(isConnected: Boolean, isWifi: Boolean, isMetered: Boolean) {
            _isWifiConnected.value = isWifi
            _isNetworkConnected.value = isConnected
            _isNetworkMetered.value = isMetered
            Log.d(
                TAG,
                "network state: wifi=$isWifi connected=$isConnected metered=$isMetered",
            )
            synchronized(Installer) { (Installer as Object).notifyAll() }
        }
    }
}

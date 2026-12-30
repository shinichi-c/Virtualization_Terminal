package com.android.virtualization.terminal.new2.core

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.virtualmachine.VirtualMachine
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.android.system.virtualmachine.flags.Flags
import com.android.virtualization.debian.aidl.RecentFileInfo
import com.android.virtualization.debian.aidl.SearchFileInfo
import com.android.virtualization.terminal.AndroidToVmBridge
import com.android.virtualization.terminal.Application
import com.android.virtualization.terminal.Constants
import com.android.virtualization.terminal.GraphicsManager
import com.android.virtualization.terminal.ILxcRootService
import com.android.virtualization.terminal.Logger
import com.android.virtualization.terminal.LxcConfigGenerator
import com.android.virtualization.terminal.LxcRootClient
import com.android.virtualization.terminal.SftpClient
import com.android.virtualization.terminal.new2.ui.main.SettingsViewModel
import com.android.virtualization.terminal.new2.util.LoggingMutableStateFlow
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@SuppressLint("StaticFieldLeak")
object VmController {
    private const val TAG = Constants.TAG
    private const val ACTION_USB_PERMISSION = "com.android.virtualization.terminal.USB_PERMISSION"

    private lateinit var context: Context
    private val vmExecutor = Executors.newSingleThreadExecutor()
    private val vmDispatcher = vmExecutor.asCoroutineDispatcher()
    private val logExecutor: ExecutorService = Executors.newFixedThreadPool(2)
    internal val repositoryScope = CoroutineScope(SupervisorJob() + vmDispatcher)

    private val _vmState = LoggingMutableStateFlow<VmState>(MutableStateFlow(VmState.Ready), TAG)
    val vmState: StateFlow<VmState> = _vmState.asStateFlow()

    private val _sharedFolders = MutableStateFlow<List<String>>(emptyList())
    val sharedFolders: StateFlow<List<String>> = _sharedFolders.asStateFlow()

    class OomException : RuntimeException("Container died due to OOM")

    private val _sessionDiscarded = MutableSharedFlow<String>()
    val sessionDiscarded: SharedFlow<String> = _sessionDiscarded.asSharedFlow()

    internal val _guestAgentController = MutableStateFlow<GuestAgentController?>(null)
    private val _useVirtioConsole = MutableStateFlow(false)
    val useVirtioConsole: StateFlow<Boolean> = _useVirtioConsole.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val ports: StateFlow<List<OpenPort>> =
        _guestAgentController
            .flatMapLatest { controller -> controller?.ports ?: flowOf(emptyList()) }
            .stateIn(scope = repositoryScope, started = SharingStarted.WhileSubscribed(5000), initialValue = emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val sftpClient: StateFlow<SftpClient?> =
        combine(_guestAgentController, _vmState) { controller, state -> controller to state }
            .flatMapLatest { (controller, state) ->
                if (controller == null || (state !is VmState.Running && state !is VmState.Starting)) {
                    flowOf(null)
                } else {
                    controller.sftpClient
                }
            }
            .stateIn(scope = repositoryScope, started = SharingStarted.Eagerly, initialValue = null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val fileSystemEvents: SharedFlow<Set<String>> =
        _guestAgentController
            .flatMapLatest { controller -> controller?.fileSystemEvents ?: emptyFlow() }
            .shareIn(scope = repositoryScope, started = SharingStarted.WhileSubscribed(5000), replay = 0)

    @Volatile var virtualMachine: VirtualMachine? = null
        private set
    @Volatile var lxcVm: LxcVmHandle? = null
        private set
    @Volatile private var displayScale = 1.0f
    @Volatile private var surfaceWidth = 0f
    @Volatile private var surfaceHeight = 0f
    @Volatile private var virtualCursorX = 320f
    @Volatile private var virtualCursorY = 320f
    @Volatile private var syntheticMetaState = 0
    private var tpDownX = 0f
    private var tpDownY = 0f
    private var tpLastX = 0f
    private var tpLastY = 0f
    private var tpDownTime = 0L
    private var tpMoved = false

    private var ttydBridge: AndroidToVmBridge? = null
    private var debianServiceBinder: LxcDebianServiceBinder? = null
    @Volatile private var kumquatProcess: Process? = null
    private lateinit var usbDenylist: UsbDenylist
    private val attachedUsbDevices = Collections.synchronizedSet(mutableSetOf<UsbDevice>())
    private val usbReceiverLock = Any()
    private var usbHotplugReceiver: BroadcastReceiver? = null
    private var usbPreferenceJob: Job? = null

    private val sharedPreferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { sharedPreferences, key ->
            when (key) {
                SettingsViewModel.KEY_USB_PASSTHROUGH -> {
                    onUsbPassthroughPreferenceChanged(sharedPreferences.getBoolean(key, false))
                }
                SettingsViewModel.KEY_WAYLAND_BRIDGE -> {
                    Application.useEmbeddedDisplay = !sharedPreferences.getBoolean(key, false)
                }
            }
        }

    fun initialize(context: Context) {
        this.context = context.applicationContext
        this.usbDenylist = UsbDenylist(this.context)
        val prefs = this.context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        Application.useEmbeddedDisplay = !prefs.getBoolean(SettingsViewModel.KEY_WAYLAND_BRIDGE, false)
        loadSharedFolders()
    }

    private fun loadSharedFolders() {
        _sharedFolders.value = SafUriResolver.getSharedFolders(context).sorted()
    }

    fun reset() {
        if (_vmState.value == VmState.Stopped || _vmState.value is VmState.Error || _vmState.value == VmState.Rebooting) {
            _vmState.value = VmState.Ready
        }
    }

    fun enablePortForwarding(port: Int, enable: Boolean) {
        repositoryScope.launch { _guestAgentController.value?.enablePortForwarding(port, enable) }
    }

    fun enableTransientAppPorts(comm: String, ports: IntArray?) {
        repositoryScope.launch { _guestAgentController.value?.enableTransientAppPorts(comm, ports) }
    }

    fun enablePersistedApp(comm: String): Int =
        _guestAgentController.value?.enablePersistedApp(comm) ?: 0

    fun updateEnabledApp(comm: String, enabled: Boolean) {
        repositoryScope.launch { _guestAgentController.value?.updateEnabledApp(comm, enabled) }
    }

    val graphicsAccelerationType: GraphicsManager.AccelerationType
        get() = GraphicsManager.getInstance(context).accelerationType

    val isGraphicsAccelerationSupported: Boolean
        get() = true

    fun isGfxstreamEnabled(): Boolean =
        GraphicsManager.getInstance(context).accelerationType == GraphicsManager.AccelerationType.Gfxstream

    fun setGraphicsAccelerationType(type: GraphicsManager.AccelerationType) {
        GraphicsManager.getInstance(context).accelerationType = type
    }

    fun shutdownVm() {
        repositoryScope.launch { _guestAgentController.value?.shutdownVm() ?: stop() }
    }

    suspend fun querySearchFiles(rootPath: String, query: String, limit: Int): List<SearchFileInfo>? =
        _guestAgentController.value?.querySearchFiles(rootPath, query, limit)

    fun getSftpClient(): SftpClient? {
        val state = _vmState.value
        if (state !is VmState.Running && state !is VmState.Starting) return null
        return sftpClient.value
    }

    suspend fun queryRecentFiles(rootPath: String, limit: Int): List<RecentFileInfo>? =
        _guestAgentController.value?.queryRecentFiles(rootPath, limit)

    fun setMemoryBalloonPercent(percent: Int) {}

    fun pullClipboardFromGuest() {
        repositoryScope.launch { _guestAgentController.value?.pullClipboardFromGuest() }
    }

    fun pushClipboardToGuest() {
        repositoryScope.launch { _guestAgentController.value?.pushClipboardToGuest() }
    }

    fun requestSessionDiscard(sessionId: String) {
        repositoryScope.launch { _sessionDiscarded.emit(sessionId) }
    }

    fun updateSurfaceDimensions(width: Float, height: Float) {
        if (width > 0f && height > 0f) {
            surfaceWidth = width
            surfaceHeight = height
        }
    }

    fun resizeDisplay(width: Int, height: Int, dpi: Int, refreshRate: Int) {
        if (width <= 0 || height <= 0) return
        updateSurfaceDimensions(width.toFloat(), height.toFloat())
        val app = Application.appObject
        if (Application.waylandBridgeAvailable && Application.embeddedActivityId != -1L) {
            app.onEmbeddedSurfaceChanged(0, width, height)
        }
    }

    private fun buildLxcVmHandle(): LxcVmHandle {
        val backend = object : LxcVmHandle.Backend {
            override fun isRunning(): Boolean = _vmState.value is VmState.Running

            override fun stop() {
                val root = LxcRootClient.getService(context, 10)
                root.stopContainer(
                    LxcConfigGenerator.CONTAINER_NAME,
                    LxcConfigGenerator.lxcBaseDir(context).absolutePath,
                    context.applicationInfo.nativeLibraryDir,
                    true,
                )
            }

            override fun connectVsock(port: Long): ParcelFileDescriptor {
                val agentSock = LxcConfigGenerator.agentSocketFile(context).absolutePath
                val ls = LocalSocket(LocalSocket.SOCKET_STREAM)
                ls.connect(LocalSocketAddress(agentSock, LocalSocketAddress.Namespace.FILESYSTEM))
                return try {
                    ParcelFileDescriptor.dup(ls.fileDescriptor)
                } finally {
                    try { ls.close() } catch (_: Exception) {}
                }
            }

            override fun getConsoleOutput(): InputStream {
                val f = LxcConfigGenerator.consoleLogFile(context)
                return if (f.exists()) FileInputStream(f) else ByteArrayInputStream(ByteArray(0))
            }

            override fun getConsoleInput(): OutputStream? = null

            override fun getLogOutput(): InputStream {
                val f = LxcConfigGenerator.logFile(context)
                return if (f.exists()) FileInputStream(f) else ByteArrayInputStream(ByteArray(0))
            }

            override fun shareDirectory(hostPath: String) {
                val root = LxcRootClient.getService(context, 10)
                val folderName = File(hostPath).name.ifEmpty { "shared" }
                val target = File(LxcConfigGenerator.sharedHostDir(context), folderName).absolutePath
                val code = root.bindMount(hostPath, target)
                if (code != 0) throw IOException("bindMount failed ($code): $hostPath -> $target")
            }

            override fun unshareDirectory(hostPath: String) {
                val root = LxcRootClient.getService(context, 10)
                val folderName = File(hostPath).name.ifEmpty { "shared" }
                val target = File(LxcConfigGenerator.sharedHostDir(context), folderName).absolutePath
                root.unmountPath(target)
            }

            override fun attachUsbDevice(connection: UsbDeviceConnection, device: UsbDevice) {
                val root = LxcRootClient.getService(context, 10)
                val code = root.attachUsbNode(
                    LxcConfigGenerator.CONTAINER_NAME,
                    LxcConfigGenerator.lxcBaseDir(context).absolutePath,
                    context.applicationInfo.nativeLibraryDir,
                    LxcConfigGenerator.rootfsDir(context).absolutePath,
                    device.deviceName,
                )
                if (code != 0) throw IOException("attachUsbNode failed ($code) for ${device.deviceName}")
            }

            override fun detachUsbDevice(device: UsbDevice) {
                val root = LxcRootClient.getService(context, 10)
                root.detachUsbNode(
                    LxcConfigGenerator.CONTAINER_NAME,
                    LxcConfigGenerator.lxcBaseDir(context).absolutePath,
                    LxcConfigGenerator.rootfsDir(context).absolutePath,
                    device.deviceName,
                )
            }

            override fun sendMultiTouchEvent(event: MotionEvent): Boolean {
                val id = Application.embeddedActivityId
                if (id == -1L || !Application.waylandBridgeAvailable) return false
                virtualCursorX = event.x
                virtualCursorY = event.y
                Application.appObject.motionEventHandler(id, event)
                return true
            }

            private fun currentMaxBounds(): Pair<Float, Float> {
                val w = if (surfaceWidth > 0f) surfaceWidth else context.resources.displayMetrics.widthPixels * displayScale
                val h = if (surfaceHeight > 0f) surfaceHeight else context.resources.displayMetrics.heightPixels * displayScale
                return w.coerceAtLeast(1f) to h.coerceAtLeast(1f)
            }

            override fun sendTrackpadEvent(event: MotionEvent): Boolean {
                val id = Application.embeddedActivityId
                if (id == -1L || !Application.waylandBridgeAvailable) return false
                val (maxW, maxH) = currentMaxBounds()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        tpDownX = event.x; tpDownY = event.y
                        tpLastX = event.x; tpLastY = event.y
                        tpDownTime = event.eventTime
                        tpMoved = false
                        dispatchMousePoint(id, MotionEvent.ACTION_HOVER_MOVE, virtualCursorX, virtualCursorY, 0, event.eventTime)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.x - tpLastX) * 1.5f
                        val dy = (event.y - tpLastY) * 1.5f
                        tpLastX = event.x; tpLastY = event.y
                        if (kotlin.math.hypot((event.x - tpDownX).toDouble(), (event.y - tpDownY).toDouble()) > 10.0) {
                            tpMoved = true
                        }
                        virtualCursorX = (virtualCursorX + dx).coerceIn(0f, maxW)
                        virtualCursorY = (virtualCursorY + dy).coerceIn(0f, maxH)
                        dispatchMousePoint(id, MotionEvent.ACTION_HOVER_MOVE, virtualCursorX, virtualCursorY, 0, event.eventTime)
                    }
                    MotionEvent.ACTION_SCROLL -> {
                        dispatchMousePoint(
                            id,
                            MotionEvent.ACTION_SCROLL,
                            virtualCursorX,
                            virtualCursorY,
                            event.buttonState,
                            event.eventTime,
                            event.getAxisValue(MotionEvent.AXIS_VSCROLL),
                            event.getAxisValue(MotionEvent.AXIS_HSCROLL),
                        )
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!tpMoved && (event.eventTime - tpDownTime) < 350L) {
                            val t = event.eventTime
                            dispatchMousePoint(id, MotionEvent.ACTION_DOWN, virtualCursorX, virtualCursorY, MotionEvent.BUTTON_PRIMARY, t)
                            dispatchMousePoint(id, MotionEvent.ACTION_UP, virtualCursorX, virtualCursorY, 0, t + 10L)
                        }
                    }
                }
                return true
            }

            override fun sendMouseEvent(event: MotionEvent): Boolean {
                val id = Application.embeddedActivityId
                if (id == -1L || !Application.waylandBridgeAvailable) return false
                if (event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
                    val (maxW, maxH) = currentMaxBounds()
                    if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
                        dispatchMousePoint(
                            id,
                            MotionEvent.ACTION_SCROLL,
                            virtualCursorX,
                            virtualCursorY,
                            event.buttonState,
                            event.eventTime,
                            event.getAxisValue(MotionEvent.AXIS_VSCROLL),
                            event.getAxisValue(MotionEvent.AXIS_HSCROLL),
                        )
                    } else {
                        virtualCursorX = (virtualCursorX + event.x).coerceIn(0f, maxW)
                        virtualCursorY = (virtualCursorY + event.y).coerceIn(0f, maxH)
                        dispatchMousePoint(id, event.actionMasked, virtualCursorX, virtualCursorY, event.buttonState, event.eventTime)
                    }
                } else {
                    val scaled = MotionEvent.obtain(event)
                    try {
                        val m = android.graphics.Matrix()
                        m.setScale(displayScale, displayScale)
                        scaled.transform(m)
                        virtualCursorX = scaled.x
                        virtualCursorY = scaled.y
                        Application.appObject.motionEventHandler(id, scaled)
                    } finally {
                        scaled.recycle()
                    }
                }
                return true
            }

            override fun sendKeyEvent(scanCode: Short, down: Boolean): Boolean {
                val id = Application.embeddedActivityId
                if (id == -1L || !Application.waylandBridgeAvailable) return false
                val keyCode = evdevToAndroidKeyCode(scanCode) ?: return false
                updateSyntheticMeta(keyCode, down)
                val now = SystemClock.uptimeMillis()
                val action = if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
                val ev = KeyEvent(now, now, action, keyCode, 0, syntheticMetaState, 0, 0, 0, InputDevice.SOURCE_KEYBOARD)
                Application.appObject.keyEventHandler(id, ev)
                return true
            }

            override fun sendRawKeyEvent(event: KeyEvent): Boolean {
                val id = Application.embeddedActivityId
                if (id == -1L || !Application.waylandBridgeAvailable) return false
                val meta = syntheticMetaState
                val patched = if (meta != 0 && event.keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                    KeyEvent(
                        event.downTime,
                        event.eventTime,
                        event.action,
                        event.keyCode,
                        event.repeatCount,
                        event.metaState or meta,
                        event.deviceId,
                        event.scanCode,
                        event.flags,
                        event.source,
                    )
                } else {
                    event
                }
                Application.appObject.keyEventHandler(id, patched)
                return true
            }

            override fun sendTabletModeEvent(tabletMode: Boolean) {}

            override fun setDisplayResolutionScale(scale: Float) {
                displayScale = scale.coerceIn(0.1f, 2.0f)
            }
        }

        return LxcVmHandle(LxcConfigGenerator.CONTAINER_NAME, 3, backend)
    }

    private fun resolveVulkanIcd(
        root: ILxcRootService,
        rootfsDir: String,
        useGpu: Boolean,
        kumquatReady: Boolean,
    ): String {
        val gfxstreamIcd = LxcConfigGenerator.GFXSTREAM_ICD_PATH
        val gpuIcd = "/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json"
        val lvpIcd = "/usr/share/vulkan/icd.d/lvp_icd.aarch64.json"
        if (useGpu && kumquatReady && root.fileExists("$rootfsDir$gfxstreamIcd")) {
            return gfxstreamIcd
        }
        if (useGpu && root.fileExists("/dev/kgsl-3d0") && root.fileExists("$rootfsDir$gpuIcd")) {
            return gpuIcd
        }
        return lvpIcd
    }

    private fun installGfxstreamIcdIfAvailable(root: ILxcRootService, rootfsDir: String): Boolean {
        val libDst = "$rootfsDir/usr/local/lib/aarch64-linux-gnu/libvulkan_gfxstream.so"
        val icdDst = "$rootfsDir${LxcConfigGenerator.GFXSTREAM_ICD_PATH}"
        return try {
            val tmpSo = File(context.cacheDir, "libvulkan_gfxstream.so")
            context.assets.open("libvulkan_gfxstream.so").use { input ->
                tmpSo.outputStream().use { output -> input.copyTo(output) }
            }
            val tmpJson = File(context.cacheDir, "gfxstream_vk_icd.aarch64.json")
            context.assets.open("gfxstream_vk_icd.aarch64.json").use { input ->
                tmpJson.outputStream().use { output -> input.copyTo(output) }
            }
            val code = root.execShell(
                "mkdir -p '$rootfsDir/usr/local/lib/aarch64-linux-gnu' '$rootfsDir/usr/share/vulkan/icd.d' && " +
                    "cp '${tmpSo.absolutePath}' '$libDst' && chmod 755 '$libDst' && " +
                    "cp '${tmpJson.absolutePath}' '$icdDst' && chmod 644 '$icdDst'"
            )
            tmpSo.delete()
            tmpJson.delete()
            if (code == 0) {
                Log.i(TAG, "Auto-installed bundled gfxstream Vulkan ICD")
            }
            code == 0
        } catch (e: Exception) {
            Log.w(TAG, "Could not auto-install gfxstream ICD: ${e.message}")
            root.fileExists(libDst) && root.fileExists(icdDst)
        }
    }

    private fun startKumquatServer(root: ILxcRootService, wlDir: String, libDir: String): Boolean {
        val kumquatBin = File(libDir, "libkumquat.so").absolutePath
        if (!File(kumquatBin).exists()) {
            Log.w(TAG, "libkumquat.so not found in $libDir; skipping gfxstream host server")
            return false
        }
        val sockFile = LxcConfigGenerator.kumquatSocketFile(context)
        val sockPath = sockFile.absolutePath
        val logFile = File(wlDir, "kumquat.log")

        stopKumquatServer()
        root.execArgs(arrayOf("rm", "-f", sockPath))

        return try {
            val pb = ProcessBuilder(
                kumquatBin,
                "--capset-names=gfxstream-vulkan",
                "--gpu-socket-path=$sockPath",
                "--renderer-features=ExternalBlob:enabled",
            ).redirectErrorStream(true)
                .redirectOutput(logFile)
            pb.environment()["LD_LIBRARY_PATH"] = libDir
            val proc = pb.start()
            kumquatProcess = proc

            var ready = false
            for (attempt in 1..30) {
                if (!proc.isAlive) {
                    val err = try { logFile.readText().take(400) } catch (_: Exception) { "" }
                    Log.e(TAG, "kumquat exited early (code=${proc.exitValue()}): $err")
                    break
                }
                if (sockFile.exists()) {
                    ready = true
                    break
                }
                Thread.sleep(100)
            }
            if (ready) {
                root.execArgs(arrayOf("chmod", "0666", sockPath))
                Log.i(TAG, "kumquat gfxstream server ready at $sockPath")
            } else {
                stopKumquatServer()
            }
            ready
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start kumquat gfxstream server", e)
            stopKumquatServer()
            false
        }
    }

    private fun stopKumquatServer() {
        val proc = kumquatProcess
        kumquatProcess = null
        if (proc != null) {
            try {
                proc.destroy()
                if (proc.isAlive) proc.destroyForcibly()
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping kumquat process", e)
            }
        }
        try {
            LxcConfigGenerator.kumquatSocketFile(context).delete()
        } catch (_: Exception) {}
    }

    private fun installNoMemfdIfAvailable(root: ILxcRootService, rootfsDir: String): Boolean {
        val dst = "$rootfsDir/usr/local/lib/libnomemfd.so"
        return try {
            val tmpSo = File(context.cacheDir, "libnomemfd.so")
            context.assets.open("libnomemfd.so").use { input ->
                tmpSo.outputStream().use { output -> input.copyTo(output) }
            }
            val code = root.execShell(
                "mkdir -p '$rootfsDir/usr/local/lib' && cp '${tmpSo.absolutePath}' '$dst' && chmod 755 '$dst'"
            )
            tmpSo.delete()
            code == 0
        } catch (_: Exception) {
            root.fileExists(dst)
        }
    }

    private fun installTtydIfNeeded(root: ILxcRootService, rootfsDir: String) {
        try {
            val dst = "$rootfsDir/usr/local/bin/ttyd"
            if (!root.fileExists(dst)) {
                val tmp = File(context.cacheDir, "ttyd")
                context.assets.open("ttyd").use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                root.mkdirs("$rootfsDir/usr/local/bin", "0755")
                val rc = root.execArgs(arrayOf("cp", tmp.absolutePath, dst))
                if (rc == 0) {
                    root.execArgs(arrayOf("chmod", "0755", dst))
                    Log.i(TAG, "Auto-installed bundled ttyd to $dst")
                }
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not auto-install ttyd: ${e.message}")
        }
    }

    private fun installGuestAgentAndShims(root: ILxcRootService, rootfsDir: String) {
        val agentPath = "$rootfsDir/usr/local/bin/terminal-guest-agent"
        val xdgOpenPath = "$rootfsDir/usr/local/bin/xdg-open"
        root.mkdirs("$rootfsDir/usr/local/bin", "0755")
        root.writeTextFile(agentPath, LxcConfigGenerator.buildGuestAgentPy())
        root.execArgs(arrayOf("chmod", "0755", agentPath))
        root.writeTextFile(xdgOpenPath, LxcConfigGenerator.buildXdgOpenShimPy())
        root.execArgs(arrayOf("chmod", "0755", xdgOpenPath))
        root.mkdirs("$rootfsDir/home/droid", "0755")
        root.mkdirs("$rootfsDir/mnt/shared", "0755")
        val westonStartPath = "$rootfsDir/usr/local/bin/weston_start"
        root.writeTextFile(westonStartPath, context.assets.open("weston_start").bufferedReader().use { it.readText() })
        root.execArgs(arrayOf("chmod", "0755", westonStartPath))
        val gm = GraphicsManager.getInstance(context)
        val waylandBridge = !Application.useEmbeddedDisplay
        root.mkdirs("$rootfsDir/etc/ferrochrome", "0755")
        root.writeTextFile(
            "$rootfsDir/etc/ferrochrome/display.conf",
            LxcConfigGenerator.buildDisplayConfig(
                waylandBridge = waylandBridge,
                gfxstreamEnabled = isGfxstreamEnabled(),
                westonForcePixman = gm.isWestonForcePixman || !isGfxstreamEnabled(),
            ),
        )
    }

    private fun detectDesktopCommand(root: ILxcRootService, rootfsDir: String): Pair<String, String>? {
        val candidates = listOf(
            "startplasma-wayland" to "startplasma-wayland",
            "gnome-session" to "gnome-session --session=gnome",
            "sway" to "sway",
            "labwc" to "labwc",
            "wayfire" to "wayfire",
            "weston" to "weston --use-pixman --fullscreen --socket=wayland-1",
        )
        for ((bin, cmd) in candidates) {
            if (root.fileExists("$rootfsDir/usr/bin/$bin") || root.fileExists("$rootfsDir/usr/local/bin/$bin")) {
                return bin to cmd
            }
        }
        return null
    }

    fun start(customConfigPath: String? = null) {
        if (_vmState.value is VmState.Running || _vmState.value is VmState.Starting) return
        context.startForegroundService(Intent(context, VmService::class.java))

        repositoryScope.launch {
            if (_vmState.value is VmState.Running || _vmState.value is VmState.Starting) return@launch
            _vmState.value = VmState.Starting
            try {
                val (vmInstance, bridgePort, bridgeSecret) = withContext(Dispatchers.IO) {
                    val root = LxcRootClient.getService(context)
                    val name = LxcConfigGenerator.CONTAINER_NAME
                    val filesDir = context.filesDir
                    val lxcPath = LxcConfigGenerator.lxcBaseDir(context).absolutePath
                    val configPath = LxcConfigGenerator.configFile(context).absolutePath
                    val logPath = LxcConfigGenerator.logFile(context).absolutePath
                    val libDir = context.applicationInfo.nativeLibraryDir
                    val runDir = File(filesDir, "run").absolutePath
                    val wlDir = LxcConfigGenerator.waylandHostDir(context).absolutePath
                    val sharedDir = LxcConfigGenerator.sharedHostDir(context).absolutePath
                    val rootfsDir = LxcConfigGenerator.rootfsDir(context).absolutePath
                    val agentSock = LxcConfigGenerator.agentSocketFile(context).absolutePath
                    val ttydSock = LxcConfigGenerator.ttydSocketFile(context).absolutePath

                    root.mkdirs(wlDir, "0777")
                    root.mkdirs("$wlDir/xdg", "0700")
                    root.mkdirs(sharedDir, "0755")
                    root.mkdirs(runDir, "0700")
                    root.writeTextFile(configPath, LxcConfigGenerator.buildConfig(context))
                    root.writeTextFile("$rootfsDir/etc/hostname", "${LxcConfigGenerator.CONTAINER_NAME}\n")
                    root.writeTextFile("$rootfsDir/etc/hosts", LxcConfigGenerator.patchHostsContent(root.readTextFile("$rootfsDir/etc/hosts")))
                    installNoMemfdIfAvailable(root, rootfsDir)
                    installTtydIfNeeded(root, rootfsDir)
                    installGfxstreamIcdIfAvailable(root, rootfsDir)
                    installGuestAgentAndShims(root, rootfsDir)

                    val useGpu = isGfxstreamEnabled()
                    val kumquatReady = if (useGpu) startKumquatServer(root, wlDir, libDir) else false
                    val icd = resolveVulkanIcd(root, rootfsDir, useGpu, kumquatReady)
                    val useKumquat = icd == LxcConfigGenerator.GFXSTREAM_ICD_PATH
                    val guestEnv = LxcConfigGenerator.buildGuestEnv(
                        useGpu = useGpu,
                        icdPath = icd,
                        useKumquat = useKumquat,
                    )
                    root.writeTextFile("$rootfsDir/etc/environment", guestEnv)
                    root.writeTextFile("$rootfsDir/etc/environment.d/10-app-gui.conf", guestEnv)
                    root.writeTextFile(
                        "$rootfsDir/etc/profile.d/99-wayland.sh",
                        guestEnv.lines().filter { it.isNotBlank() }.joinToString("\n") { "export $it" } + "\n",
                    )

                    root.execShell(
                        "mkdir -p '$rootfsDir/etc/systemd/system' && " +
                        "ln -sf /dev/null '$rootfsDir/etc/systemd/system/ttyd.service'"
                    )

                    root.execShell(
                        "(mountpoint -q '$sharedDir' || mount --bind '$sharedDir' '$sharedDir') && " +
                        "mount --make-rshared '$sharedDir' 2>/dev/null || true"
                    )

                    if (root.getState(name, lxcPath, libDir) != "RUNNING") {
                        root.execArgs(arrayOf("rm", "-f", agentSock, ttydSock))
                        val code = root.startContainer(name, lxcPath, configPath, logPath, libDir)
                        Log.i(TAG, "lxc-start exit=$code")
                        delay(1500)
                        val newState = root.getState(name, lxcPath, libDir)
                        if (newState != "RUNNING") {
                            throw IllegalStateException("LXC failed to start (state=$newState). Check $logPath")
                        }
                    }

                    val attachBin = File(libDir, "liblxc_attach.so").absolutePath
                    val appUid = android.os.Process.myUid()

                    val probeCmd =
                        "LD_LIBRARY_PATH='$libDir' XDG_RUNTIME_DIR='$runDir' TMPDIR='$runDir' '$attachBin' -n '$name' -P '$lxcPath' -- /bin/true"
                    if (root.execShell(probeCmd) != 0) {
                        Log.w(TAG, "lxc-attach probe failed on $name; forcing restart")
                        root.stopContainer(name, lxcPath, libDir, true)
                        root.execArgs(arrayOf("rm", "-f", agentSock, ttydSock))
                        delay(500)
                        root.startContainer(name, lxcPath, configPath, logPath, libDir)
                        delay(1500)
                        val retryState = root.getState(name, lxcPath, libDir)
                        if (retryState != "RUNNING") {
                            throw IllegalStateException("LXC failed to restart (state=$retryState). Check $logPath")
                        }
                    }

                    // Ensure python3 exists inside the running container
                    val ensurePyCmd =
                        "LD_LIBRARY_PATH='$libDir' XDG_RUNTIME_DIR='$runDir' TMPDIR='$runDir' '$attachBin' -n '$name' -P '$lxcPath' -- " +
                        "env -u LD_LIBRARY_PATH PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root " +
                        "/bin/sh -c 'command -v python3 >/dev/null 2>&1 || (apt-get update && apt-get install -y python3 curl wl-clipboard) >/mnt/wayland/pkg-init.log 2>&1 || true'"
                    root.execShell(ensurePyCmd)

                    // Start Python 3 guest agent daemon on /mnt/wayland/agent.sock
                    val agentCmd =
                        "LD_LIBRARY_PATH='$libDir' XDG_RUNTIME_DIR='$runDir' TMPDIR='$runDir' '$attachBin' -n '$name' -P '$lxcPath' -- " +
                        "env -u LD_LIBRARY_PATH PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root TMPDIR=/tmp " +
                        "XKB_CONFIG_ROOT=/mnt/wayland/xkb XDG_RUNTIME_DIR=/mnt/wayland/xdg WAYLAND_DISPLAY=/mnt/wayland/wayland-0 " +
                        "/bin/sh -c 'if ! pgrep -f /usr/local/bin/[t]erminal-guest-agent >/dev/null 2>&1; then " +
                        "nohup /usr/bin/env python3 /usr/local/bin/terminal-guest-agent >/mnt/wayland/guest-agent.log 2>&1 & fi'"
                    val agentRc = root.execShell(agentCmd)
                    Log.i(TAG, "guest-agent attach exit=$agentRc")
                    for (attempt in 1..20) {
                        if (root.fileExists(agentSock)) break
                        delay(200)
                    }

                    // Start ttyd bound to AF_UNIX socket (/mnt/wayland/ttyd.sock)
                    val kumquatEnv = if (useKumquat) {
                        "VIRTGPU_KUMQUAT=1 VIRTGPU_KUMQUAT_SOCKET_PATH=${LxcConfigGenerator.KUMQUAT_GUEST_SOCKET} MESA_LOADER_DRIVER_OVERRIDE=zink "
                    } else {
                        ""
                    }
                    val ttydCmd =
                        "LD_LIBRARY_PATH='$libDir' XDG_RUNTIME_DIR='$runDir' TMPDIR='$runDir' '$attachBin' -n '$name' -P '$lxcPath' -- " +
                        "env -u LD_LIBRARY_PATH PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root TMPDIR=/tmp " +
                        "HOSTNAME=${LxcConfigGenerator.CONTAINER_NAME} " +
                        "XKB_CONFIG_ROOT=/mnt/wayland/xkb XDG_RUNTIME_DIR=/mnt/wayland/xdg WAYLAND_DISPLAY=/mnt/wayland/wayland-0 " +
                        "${kumquatEnv}VK_ICD_FILENAMES=$icd BROWSER=/usr/local/bin/xdg-open " +
                        "GDK_BACKEND=wayland QT_QPA_PLATFORM=wayland SDL_VIDEODRIVER=wayland MOZ_ENABLE_WAYLAND=1 " +
                        "/bin/sh -c 'hostname ${LxcConfigGenerator.CONTAINER_NAME} 2>/dev/null || true; chmod 777 /mnt/wayland 2>/dev/null || true; chmod 700 /mnt/wayland/xdg 2>/dev/null || true; " +
                        "chmod 666 /mnt/wayland/wayland-0 2>/dev/null || true; " +
                        "pkill -9 -x ttyd 2>/dev/null || true; rm -f /mnt/wayland/ttyd.sock /tmp/ttyd.log; " +
                        "if command -v ttyd >/dev/null 2>&1; then " +
                        "nohup ttyd -W -i /mnt/wayland/ttyd.sock -t fontSize=14 -t disableLeaveAlert=true -t disableResizeOverlay=true /bin/bash -l >/mnt/wayland/ttyd.log 2>&1 & " +
                        "else " +
                        "nohup /usr/local/bin/ttyd -W -i /mnt/wayland/ttyd.sock -t fontSize=14 -t disableLeaveAlert=true -t disableResizeOverlay=true /bin/bash -l >/mnt/wayland/ttyd.log 2>&1 & " +
                        "fi'"
                    root.execShell(ttydCmd)

                    for (attempt in 1..25) {
                        if (root.fileExists(ttydSock)) break
                        delay(200)
                    }
                    if (!root.fileExists(ttydSock)) {
                        val ttydErr = root.readTextFile("$wlDir/ttyd.log").take(400)
                        Log.e(TAG, "ttyd.sock missing! ttyd.log=$ttydErr")
                    } else {
                        root.execArgs(arrayOf("chown", "$appUid:$appUid", ttydSock))
                        root.execArgs(arrayOf("chmod", "0660", ttydSock))
                    }

                    val vm = buildLxcVmHandle()
                    val bridge = AndroidToVmBridge(
                        vmCid = vm.cid,
                        errorCallback = { msg -> Log.e(TAG, "Bridge error: $msg") },
                        unixSocketPath = ttydSock,
                    )
                    val port = bridge.start() ?: throw IOException("Failed to start AndroidToVmBridge")
                    ttydBridge?.stop()
                    ttydBridge = bridge

                    Triple(vm, port, bridge.secretKey)
                }

                lxcVm = vmInstance
                Logger.setupLxc(context, vmInstance.name, { vmInstance.getLogOutput() }, logExecutor)

                val agentSock = LxcConfigGenerator.agentSocketFile(context).absolutePath
                debianServiceBinder?.close()
                val debianBinder = LxcDebianServiceBinder(agentSock) { stopInBackground() }
                debianServiceBinder = debianBinder
                val guestAgentBinder = LxcGuestAgentBinder(debianBinder)

                _guestAgentController.value?.stop()
                val controller = GuestAgentController(context, aidlGuestAgent = true, scope = repositoryScope)
                _guestAgentController.value = controller
                controller.start(vmInstance, guestAgentBinder, debianBinder)

                registerPreferenceListener()
                if (isUsbPassthroughEnabled()) {
                    usbPreferenceJob?.cancel()
                    usbPreferenceJob = repositoryScope.launch(Dispatchers.IO) {
                        registerUsbHotplugReceiver(vmInstance)
                        attachAllUsbDevices(vmInstance)
                    }
                }

                _vmState.value = VmState.Running(TerminalAddress("127.0.0.1", bridgePort, bridgeSecret))
                autoShareFolders()
                if (Application.useEmbeddedDisplay) {
                    startDesktopSession()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start LXC container", e)
                _vmState.value = VmState.Error("Failed to start LXC: ${e.message}", e)
            }
        }
    }

    fun startWestonDesktop() = startDesktopSession()

    fun startDesktopSession() {
        repositoryScope.launch(Dispatchers.IO) {
            try {
                val root = LxcRootClient.getService(context, 10)
                val name = LxcConfigGenerator.CONTAINER_NAME
                val lxcPath = LxcConfigGenerator.lxcBaseDir(context).absolutePath
                val libDir = context.applicationInfo.nativeLibraryDir
                val runDir = File(context.filesDir, "run").absolutePath
                val rootfsDir = LxcConfigGenerator.rootfsDir(context).absolutePath
                val attachBin = File(libDir, "liblxc_attach.so").absolutePath

                installNoMemfdIfAvailable(root, rootfsDir)
                val gm = GraphicsManager.getInstance(context)
                val waylandBridge = !Application.useEmbeddedDisplay
                val metrics = context.resources.displayMetrics
                val dw = (metrics.widthPixels * displayScale).toInt().coerceAtLeast(320)
                val dh = (metrics.heightPixels * displayScale).toInt().coerceAtLeast(240)
                val kumquatReady = kumquatProcess?.isAlive == true &&
                    LxcConfigGenerator.kumquatSocketFile(context).exists()
                val useGpu = isGfxstreamEnabled() && (
                    (kumquatReady && root.fileExists("$rootfsDir${LxcConfigGenerator.GFXSTREAM_ICD_PATH}")) ||
                        (root.fileExists("/dev/kgsl-3d0") &&
                            root.fileExists("$rootfsDir/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json"))
                    )
                val displayConf = buildString {
                    appendLine("wayland_bridge=$waylandBridge")
                    appendLine("gfxstream_enabled=$useGpu")
                    appendLine("weston_force_pixman=${gm.isWestonForcePixman || !useGpu}")
                    appendLine("display_width=$dw")
                    appendLine("display_height=$dh")
                }
                root.mkdirs("$rootfsDir/etc/ferrochrome", "0755")
                root.writeTextFile("$rootfsDir/etc/ferrochrome/display.conf", displayConf)

                val westonStartScript = context.assets.open("weston_start").bufferedReader().use { it.readText() }
                val westonStartPath = "$rootfsDir/usr/local/bin/weston_start"
                root.writeTextFile(westonStartPath, westonStartScript)
                root.execArgs(arrayOf("chmod", "0755", westonStartPath))

                if (waylandBridge) return@launch

                val cmd =
                    "LD_LIBRARY_PATH='$libDir' XDG_RUNTIME_DIR='$runDir' TMPDIR='$runDir' '$attachBin' -n '$name' -P '$lxcPath' -- " +
                    "env -u LD_LIBRARY_PATH PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root TMPDIR=/tmp " +
                    "/usr/local/bin/weston_start"
                val rc = root.execShell(cmd)
                Log.i(TAG, "weston_start exit=$rc")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to invoke weston_start", e)
            }
        }
    }

    suspend fun stop() = withContext(vmDispatcher) {
        if (_vmState.value == VmState.Stopped) return@withContext
        _vmState.value = VmState.Stopping
        try {
            usbPreferenceJob?.cancel()
            unregisterPreferenceListener()
            unregisterUsbHotplugReceiver()
            attachedUsbDevices.clear()
            debianServiceBinder?.close()
            debianServiceBinder = null
            _guestAgentController.value?.stop()
            _guestAgentController.value = null
            ttydBridge?.stop()
            ttydBridge = null
            stopKumquatServer()
            withContext(Dispatchers.IO) {
                val root = LxcRootClient.getService(context, 10)
                root.stopContainer(
                    LxcConfigGenerator.CONTAINER_NAME,
                    LxcConfigGenerator.lxcBaseDir(context).absolutePath,
                    context.applicationInfo.nativeLibraryDir,
                    true,
                )
                root.execArgs(
                    arrayOf(
                        "rm", "-f",
                        LxcConfigGenerator.agentSocketFile(context).absolutePath,
                        LxcConfigGenerator.ttydSocketFile(context).absolutePath,
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping LXC", e)
        } finally {
            lxcVm = null
            virtualMachine = null
            _vmState.value = VmState.Stopped
        }
    }

    fun stopInBackground() {
        repositoryScope.launch { stop() }
    }

    fun autoShareFolders() {
        if (!Flags.selectiveHostFileSharing()) return
        val vm = lxcVm ?: return
        if (_vmState.value !is VmState.Running) return
        repositoryScope.launch(Dispatchers.IO) {
            val uris = SafUriResolver.getSharedFolders(context).toList()
            for (uriStr in uris) {
                val path = SafUriResolver.resolveUriToPath(context, Uri.parse(uriStr)) ?: continue
                try { vm.shareDirectory(path) } catch (e: Exception) {
                    Log.e(TAG, "Failed to auto-share $path", e)
                }
            }
        }
    }

    suspend fun shareDirectory(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        if (!Flags.selectiveHostFileSharing()) {
            return@withContext Result.failure(IllegalStateException("Feature flag disabled"))
        }
        val path = SafUriResolver.resolveUriToPath(context, uri)
            ?: return@withContext Result.failure(IllegalArgumentException("Failed to resolve URI to path"))
        val vm = lxcVm
        if (vm != null && _vmState.value is VmState.Running) {
            try {
                vm.shareDirectory(path)
            } catch (e: Exception) {
                return@withContext Result.failure(e)
            }
        }
        SafUriResolver.addSharedFolder(context, uri.toString())
        loadSharedFolders()
        Result.success(Unit)
    }

    suspend fun unshareDirectory(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        if (!Flags.selectiveHostFileSharing()) {
            return@withContext Result.failure(IllegalStateException("Feature flag disabled"))
        }
        val path = SafUriResolver.resolveUriToPath(context, uri)
            ?: return@withContext Result.failure(IllegalArgumentException("Failed to resolve URI to path"))
        val vm = lxcVm
        if (vm != null && _vmState.value is VmState.Running) {
            try {
                vm.unshareDirectory(path)
            } catch (e: Exception) {
                return@withContext Result.failure(e)
            }
        }
        SafUriResolver.removeSharedFolder(context, uri.toString())
        loadSharedFolders()
        Result.success(Unit)
    }

    private fun registerPreferenceListener() {
        val prefs = context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(sharedPreferenceChangeListener)
    }

    private fun unregisterPreferenceListener() {
        val prefs = context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.unregisterOnSharedPreferenceChangeListener(sharedPreferenceChangeListener)
    }

    private fun isUsbPassthroughEnabled(): Boolean {
        if (!Flags.terminalUsbSupport()) return false
        val prefs = context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(SettingsViewModel.KEY_USB_PASSTHROUGH, false)
    }

    private fun attachAllUsbDevices(vm: LxcVmHandle) {
        if (!isUsbPassthroughEnabled()) return
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        for (device in usbManager.deviceList.values) {
            if (usbDenylist.isDenylisted(device)) continue
            if (!usbManager.hasPermission(device)) {
                requestUsbPermission(usbManager, device)
            } else {
                openAndAttachDevice(vm, usbManager, device)
            }
        }
    }

    private fun requestUsbPermission(usbManager: UsbManager, device: UsbDevice) {
        repositoryScope.launch(Dispatchers.Main) {
            val permissionIntent = PendingIntent.getBroadcast(
                context,
                0,
                Intent(ACTION_USB_PERMISSION).apply { setPackage(context.packageName) },
                PendingIntent.FLAG_MUTABLE,
            )
            val filter = IntentFilter(ACTION_USB_PERMISSION)
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (ACTION_USB_PERMISSION == intent.action &&
                            intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        ) {
                            @Suppress("DEPRECATION")
                            val dev: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                            val vm = lxcVm
                            if (dev != null && vm != null) {
                                repositoryScope.launch(Dispatchers.IO) {
                                    if (isUsbPassthroughEnabled()) openAndAttachDevice(vm, usbManager, dev)
                                }
                            }
                        }
                        try { context.unregisterReceiver(this) } catch (_: Exception) {}
                    }
                },
                filter,
                Context.RECEIVER_NOT_EXPORTED,
            )
            usbManager.requestPermission(device, permissionIntent)
        }
    }

    private fun openAndAttachDevice(vm: LxcVmHandle, usbManager: UsbManager, device: UsbDevice) {
        if (!isUsbPassthroughEnabled()) return
        synchronized(attachedUsbDevices) {
            if (attachedUsbDevices.contains(device)) return
        }
        try {
            val conn = usbManager.openDevice(device) ?: return
            try {
                vm.attachUsbDevice(conn, device)
                attachedUsbDevices.add(device)
            } finally {
                conn.close()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach USB device ${device.deviceName}", e)
        }
    }

    private fun registerUsbHotplugReceiver(vm: LxcVmHandle) {
        if (!isUsbPassthroughEnabled()) return
        synchronized(usbReceiverLock) {
            if (usbHotplugReceiver != null) return
            val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    @Suppress("DEPRECATION")
                    val dev: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    dev ?: return
                    repositoryScope.launch(Dispatchers.IO) {
                        when (intent.action) {
                            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                                if (!isUsbPassthroughEnabled() || usbDenylist.isDenylisted(dev)) return@launch
                                if (!usbManager.hasPermission(dev)) requestUsbPermission(usbManager, dev)
                                else openAndAttachDevice(vm, usbManager, dev)
                            }
                            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                                try { vm.detachUsbDevice(dev) } catch (_: Exception) {}
                                finally { attachedUsbDevices.remove(dev) }
                            }
                        }
                    }
                }
            }
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            usbHotplugReceiver = receiver
        }
    }

    private fun unregisterUsbHotplugReceiver() {
        synchronized(usbReceiverLock) {
            usbHotplugReceiver?.let {
                try { context.unregisterReceiver(it) } catch (_: Exception) {}
                usbHotplugReceiver = null
            }
        }
    }

    private fun onUsbPassthroughPreferenceChanged(enabled: Boolean) {
        if (!Flags.terminalUsbSupport()) return
        val vm = lxcVm ?: return
        if (_vmState.value !is VmState.Running) return
        usbPreferenceJob?.cancel()
        usbPreferenceJob = repositoryScope.launch(Dispatchers.IO) {
            if (enabled) {
                registerUsbHotplugReceiver(vm)
                attachAllUsbDevices(vm)
            } else {
                unregisterUsbHotplugReceiver()
                val list = synchronized(attachedUsbDevices) {
                    attachedUsbDevices.toList().also { attachedUsbDevices.clear() }
                }
                for (dev in list) {
                    try { vm.detachUsbDevice(dev) } catch (_: Exception) {}
                }
            }
        }
    }

    private fun dispatchMousePoint(
        activityId: Long,
        action: Int,
        x: Float,
        y: Float,
        buttonState: Int,
        eventTime: Long,
        vScroll: Float = 0f,
        hScroll: Float = 0f,
    ) {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            if (vScroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
            if (hScroll != 0f) setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
        })
        val ev = MotionEvent.obtain(
            eventTime, eventTime, action, 1, props, coords,
            syntheticMetaState, buttonState, 1f, 1f, 0, 0,
            InputDevice.SOURCE_MOUSE, 0,
        )
        try {
            Application.appObject.motionEventHandler(activityId, ev)
        } finally {
            ev.recycle()
        }
    }

    private fun updateSyntheticMeta(keyCode: Int, down: Boolean) {
        val mask = when (keyCode) {
            KeyEvent.KEYCODE_SHIFT_LEFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
            KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
            KeyEvent.KEYCODE_CTRL_LEFT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
            KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_RIGHT_ON
            KeyEvent.KEYCODE_ALT_LEFT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
            else -> 0
        }
        if (mask != 0) {
            syntheticMetaState = if (down) syntheticMetaState or mask else syntheticMetaState and mask.inv()
        }
    }

    private fun evdevToAndroidKeyCode(scanCode: Short): Int? = when (scanCode.toInt()) {
        0x1E -> KeyEvent.KEYCODE_A
        0x30 -> KeyEvent.KEYCODE_B
        0x2E -> KeyEvent.KEYCODE_C
        0x20 -> KeyEvent.KEYCODE_D
        0x12 -> KeyEvent.KEYCODE_E
        0x21 -> KeyEvent.KEYCODE_F
        0x22 -> KeyEvent.KEYCODE_G
        0x23 -> KeyEvent.KEYCODE_H
        0x17 -> KeyEvent.KEYCODE_I
        0x24 -> KeyEvent.KEYCODE_J
        0x25 -> KeyEvent.KEYCODE_K
        0x26 -> KeyEvent.KEYCODE_L
        0x32 -> KeyEvent.KEYCODE_M
        0x31 -> KeyEvent.KEYCODE_N
        0x18 -> KeyEvent.KEYCODE_O
        0x19 -> KeyEvent.KEYCODE_P
        0x10 -> KeyEvent.KEYCODE_Q
        0x13 -> KeyEvent.KEYCODE_R
        0x1F -> KeyEvent.KEYCODE_S
        0x14 -> KeyEvent.KEYCODE_T
        0x16 -> KeyEvent.KEYCODE_U
        0x2F -> KeyEvent.KEYCODE_V
        0x11 -> KeyEvent.KEYCODE_W
        0x2D -> KeyEvent.KEYCODE_X
        0x15 -> KeyEvent.KEYCODE_Y
        0x2C -> KeyEvent.KEYCODE_Z
        0x3B -> KeyEvent.KEYCODE_F1
        0x3C -> KeyEvent.KEYCODE_F2
        0x3D -> KeyEvent.KEYCODE_F3
        0x3E -> KeyEvent.KEYCODE_F4
        0x3F -> KeyEvent.KEYCODE_F5
        0x40 -> KeyEvent.KEYCODE_F6
        0x41 -> KeyEvent.KEYCODE_F7
        0x42 -> KeyEvent.KEYCODE_F8
        0x43 -> KeyEvent.KEYCODE_F9
        0x44 -> KeyEvent.KEYCODE_F10
        0x57 -> KeyEvent.KEYCODE_F11
        0x58 -> KeyEvent.KEYCODE_F12
        0x0B -> KeyEvent.KEYCODE_0
        0x02 -> KeyEvent.KEYCODE_1
        0x03 -> KeyEvent.KEYCODE_2
        0x04 -> KeyEvent.KEYCODE_3
        0x05 -> KeyEvent.KEYCODE_4
        0x06 -> KeyEvent.KEYCODE_5
        0x07 -> KeyEvent.KEYCODE_6
        0x08 -> KeyEvent.KEYCODE_7
        0x09 -> KeyEvent.KEYCODE_8
        0x0A -> KeyEvent.KEYCODE_9
        0x39 -> KeyEvent.KEYCODE_SPACE
        0x1C -> KeyEvent.KEYCODE_ENTER
        0x0E -> KeyEvent.KEYCODE_DEL
        0x6F -> KeyEvent.KEYCODE_FORWARD_DEL
        0x0F -> KeyEvent.KEYCODE_TAB
        0x01 -> KeyEvent.KEYCODE_ESCAPE
        0x0C -> KeyEvent.KEYCODE_MINUS
        0x0D -> KeyEvent.KEYCODE_EQUALS
        0x1A -> KeyEvent.KEYCODE_LEFT_BRACKET
        0x1B -> KeyEvent.KEYCODE_RIGHT_BRACKET
        0x2B -> KeyEvent.KEYCODE_BACKSLASH
        0x27 -> KeyEvent.KEYCODE_SEMICOLON
        0x28 -> KeyEvent.KEYCODE_APOSTROPHE
        0x29 -> KeyEvent.KEYCODE_GRAVE
        0x33 -> KeyEvent.KEYCODE_COMMA
        0x34 -> KeyEvent.KEYCODE_PERIOD
        0x35 -> KeyEvent.KEYCODE_SLASH
        0x1D -> KeyEvent.KEYCODE_CTRL_LEFT
        0x38 -> KeyEvent.KEYCODE_ALT_LEFT
        0x2A -> KeyEvent.KEYCODE_SHIFT_LEFT
        0x36 -> KeyEvent.KEYCODE_SHIFT_RIGHT
        0x66 -> KeyEvent.KEYCODE_MOVE_HOME
        0x6B -> KeyEvent.KEYCODE_MOVE_END
        0x68 -> KeyEvent.KEYCODE_PAGE_UP
        0x6D -> KeyEvent.KEYCODE_PAGE_DOWN
        0x67 -> KeyEvent.KEYCODE_DPAD_UP
        0x6C -> KeyEvent.KEYCODE_DPAD_DOWN
        0x69 -> KeyEvent.KEYCODE_DPAD_LEFT
        0x6A -> KeyEvent.KEYCODE_DPAD_RIGHT
        else -> null
    }
}

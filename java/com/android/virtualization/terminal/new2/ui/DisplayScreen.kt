package com.android.virtualization.terminal.new2.ui

import android.content.Context
import android.graphics.Matrix
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isCaptionBarVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Monitor
import androidx.compose.material.icons.outlined.Mouse
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.virtualization.terminal.Application
import com.android.virtualization.terminal.DisplayProvider
import com.android.virtualization.terminal.DisplaySurfaceView
import com.android.virtualization.terminal.InputForwarder
import com.android.virtualization.terminal.R
import com.android.virtualization.terminal.new2.core.VmController
import com.android.virtualization.terminal.new2.core.VmState
import com.android.virtualization.terminal.new2.ui.main.DisplayState
import com.android.virtualization.terminal.new2.ui.main.MainViewModel
import com.android.virtualization.terminal.new2.ui.main.SettingsViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun DisplayScreen(viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val settingsViewModel: SettingsViewModel = viewModel()
    val resolution by settingsViewModel.displayResolution.collectAsStateWithLifecycle()
    val waylandMultiWindow by settingsViewModel.waylandBridgeEnabled.collectAsStateWithLifecycle()
    val vmState by VmController.vmState.collectAsStateWithLifecycle()
    val vm = VmController.lxcVm
    if (vmState !is VmState.Running || vm == null) return

    val context = LocalContext.current
    val appContext = context.applicationContext as Application

    if (waylandMultiWindow) {
        Box(
            modifier = modifier.fillMaxSize().background(Color.Black).padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Multi-window Wayland is enabled.\nLaunch any Linux GUI app from the terminal to open it in its own window.",
                color = Color.White,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        return
    }

    var displaySurfaceView by remember { mutableStateOf<DisplaySurfaceView?>(null) }
    var toggledKeys by remember { mutableStateOf(setOf<ExtraKey>()) }

    val isImeVisible by viewModel.isImeVisible.collectAsStateWithLifecycle()
    val hasPhysicalKeyboard by viewModel.hasPhysicalKeyboard.collectAsStateWithLifecycle()
    val isPanZoomMode by viewModel.isPanZoomMode.collectAsStateWithLifecycle()
    val isFullscreen by viewModel.isFullscreen.collectAsStateWithLifecycle()
    val isMouseLocked by viewModel.isMouseLocked.collectAsStateWithLifecycle()
    val useDisplayAsTouchpad by viewModel.useDisplayAsTouchpad.collectAsStateWithLifecycle()
    val hasMouse by viewModel.hasMouse.collectAsStateWithLifecycle()
    val isWindowFocused = LocalWindowInfo.current.isWindowFocused
    var isFocused by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        Application.useEmbeddedDisplay = true
        VmController.startDesktopSession()
        onDispose {
            if (toggledKeys.isNotEmpty()) {
                val toRelease = toggledKeys
                toggledKeys = emptySet()
                val dsv = displaySurfaceView
                if (dsv != null) {
                    toRelease.forEach { mod ->
                        mod.keyCode?.let { modCode ->
                            val modScan = dsv.convertAndroidKeyCodeToEvdevScanCode(modCode)
                            if (modScan != (-1).toShort()) {
                                vm.sendKeyEvent(modScan, false)
                            }
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(displaySurfaceView) {
        displaySurfaceView?.requestFocus()
    }

    LaunchedEffect(displaySurfaceView, isImeVisible) {
        val dsv = displaySurfaceView ?: return@LaunchedEffect
        if (isImeVisible) {
            dsv.post { dsv.showSoftInput() }
        } else {
            dsv.post { dsv.hideSoftInput() }
        }
    }

    LaunchedEffect(isMouseLocked, displaySurfaceView, isWindowFocused) {
        val dsv = displaySurfaceView ?: return@LaunchedEffect
        if (isMouseLocked && isWindowFocused) {
            dsv.requestFocus()
            dsv.requestPointerCapture()
        } else if (!isMouseLocked) {
            dsv.releasePointerCapture()
        }

        if (isWindowFocused) {
            VmController.pushClipboardToGuest()
        } else {
            VmController.pullClipboardFromGuest()
        }
    }

    ImeAwareContainer(
        modifier = modifier.background(Color.Black),
        isFocused = isFocused,
        isFullscreen = isFullscreen,
        hasPhysicalKeyboard = hasPhysicalKeyboard,
        isImeRequested = isImeVisible,
        onImeVisibilityChanged = { visible ->
            if (isImeVisible != visible) {
                viewModel.setIsImeVisible(visible)
            }
        },
        toggledKeys = toggledKeys,
        onKeyAction = { key, action ->
            val dsv = displaySurfaceView ?: return@ImeAwareContainer
            if (TOGGLEABLE_KEYS.contains(key)) {
                if (action == KeyEvent.ACTION_DOWN) {
                    val adding = !toggledKeys.contains(key)
                    toggledKeys = if (adding) toggledKeys + key else toggledKeys - key
                    key.keyCode?.let {
                        val scanCode = dsv.convertAndroidKeyCodeToEvdevScanCode(it)
                        if (scanCode != (-1).toShort()) {
                            vm.sendKeyEvent(scanCode, adding)
                        }
                    }
                }
                return@ImeAwareContainer
            }
            val down = action == KeyEvent.ACTION_DOWN
            key.keyCode?.let {
                val scanCode = dsv.convertAndroidKeyCodeToEvdevScanCode(it)
                if (scanCode != (-1).toShort()) {
                    vm.sendKeyEvent(scanCode, down)
                }
            }
            if (action == KeyEvent.ACTION_UP && toggledKeys.isNotEmpty()) {
                val toRelease = toggledKeys
                toggledKeys = emptySet()
                toRelease.forEach { mod ->
                    mod.keyCode?.let { modCode ->
                        val modScan = dsv.convertAndroidKeyCodeToEvdevScanCode(modCode)
                        if (modScan != (-1).toShort()) {
                            vm.sendKeyEvent(modScan, false)
                        }
                    }
                }
            }
        },
    ) { stablePadding ->
        Box(modifier = Modifier.fillMaxSize()) {
            Viewport(
                keyboardAreaHeight = with(LocalDensity.current) { stablePadding.toPx() },
                isPanZoomMode = isPanZoomMode,
                isMouseLocked = isMouseLocked,
                hasMouse = hasMouse,
                onTouchEvent = { event, _ ->
                    if (useDisplayAsTouchpad) {
                        vm.sendTrackpadEvent(event)
                    } else {
                        val matrix = Matrix()
                        matrix.setScale(resolution.scale, resolution.scale)
                        event.transform(matrix)
                        vm.sendMultiTouchEvent(event)
                    }
                },
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize().focusable(),
                    factory = { ctx ->
                        val container =
                            FrameLayout(ctx).apply {
                                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                            }
                        val mainView =
                            DisplaySurfaceView(ctx, null).apply {
                                layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
                                isFocusable = true
                                isFocusableInTouchMode = true
                                setOnFocusChangeListener { _, hasFocus ->
                                    isFocused = hasFocus
                                }
                            }
                        mainView.onImeKeySent = {
                            if (toggledKeys.isNotEmpty()) {
                                val toRelease = toggledKeys
                                toggledKeys = emptySet()
                                toRelease.forEach { mod ->
                                    mod.keyCode?.let { modCode ->
                                        val modScan = mainView.convertAndroidKeyCodeToEvdevScanCode(modCode)
                                        if (modScan != (-1).toShort()) {
                                            vm.sendKeyEvent(modScan, false)
                                        }
                                    }
                                }
                            }
                        }
                        container.addView(mainView)

                        val metrics = ctx.resources.displayMetrics
                        val displayProvider =
                            DisplayProvider(
                                mainView,
                                null,
                                metrics.widthPixels,
                                metrics.heightPixels,
                                resolution,
                                vm.cid,
                            )

                        val dummyView = View(ctx)
                        val inputForwarder =
                            InputForwarder(ctx, vm, dummyView, mainView, mainView) {
                                viewModel.setMouseLocked(false)
                            }
                        container.tag = Pair(inputForwarder, displayProvider)
                        displaySurfaceView = mainView
                        container
                    },
                    update = { view ->
                        val pair = view.tag as? Pair<*, *>
                        val displayProvider = pair?.second as? DisplayProvider
                        displayProvider?.setResolution(resolution)
                    },
                    onRelease = { view ->
                        val pair = view.tag as? Pair<*, *>
                        (pair?.first as? InputForwarder)?.cleanUp()
                    },
                )
            }
            if (isMouseLocked && hasPhysicalKeyboard) {
                Box(modifier = Modifier.padding(16.dp)) {
                    val text = stringResource(R.string.mouse_lock_release_hint)
                    Text(
                        text = text,
                        style =
                            TextStyle(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                drawStyle = Stroke(width = 2f),
                                color = Color.Black,
                            ),
                    )
                    Text(
                        text = text,
                        style =
                            TextStyle(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                            ),
                    )
                }
            }
            FullscreenToggleButton(
                viewModel = viewModel,
                modifier =
                    Modifier.align(Alignment.BottomEnd)
                        .padding(16.dp)
                        .padding(bottom = stablePadding),
            )
        }
    }
}

@Composable
fun FullscreenToggleButton(viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val isFullscreen by viewModel.isFullscreen.collectAsStateWithLifecycle()
    if (isFullscreen) {
        Box(modifier = modifier) { DisplayController(viewModel = viewModel) }
    } else {
        IconButton(onClick = { viewModel.setIsFullscreen(true) }, modifier = modifier) {
            Icon(
                imageVector = Icons.Default.Fullscreen,
                contentDescription = stringResource(R.string.fullscreen_enter),
                tint = Color.White.copy(alpha = 0.5f),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DisplayController(viewModel: MainViewModel) {
    val isDesktop = WindowInsets.isCaptionBarVisible
    val btnSize = if (isDesktop) DESKTOP_TOOLBAR_BTN_SIZE else MOBILE_TOOLBAR_BTN_SIZE
    val cornerRadius =
        if (isDesktop) DESKTOP_TOOLBAR_BTN_CORNER_RADIUS else MOBILE_TOOLBAR_BTN_CORNER_RADIUS
    val displayState by viewModel.displayState.collectAsStateWithLifecycle()
    val isFullscreen by viewModel.isFullscreen.collectAsStateWithLifecycle()

    var isExpandedLocally by remember(isFullscreen) { mutableStateOf(true) }
    var isInteracting by remember { mutableStateOf(false) }
    val isExpanded = if (isFullscreen) isExpandedLocally else (displayState == DisplayState.Normal)

    LaunchedEffect(isFullscreen, isExpandedLocally, isInteracting) {
        if (isFullscreen && isExpandedLocally && !isInteracting) {
            delay(2000)
            isExpandedLocally = false
        }
    }

    val onAction = { action: () -> Unit ->
        action()
        if (isFullscreen) isExpandedLocally = false
    }

    val isImeVisible by viewModel.isImeVisible.collectAsStateWithLifecycle()
    val isPanZoomMode by viewModel.isPanZoomMode.collectAsStateWithLifecycle()
    val isMouseLocked by viewModel.isMouseLocked.collectAsStateWithLifecycle()
    val useDisplayAsTouchpad by viewModel.useDisplayAsTouchpad.collectAsStateWithLifecycle()
    val hasMouse by viewModel.hasMouse.collectAsStateWithLifecycle()

    Surface(
        modifier =
            Modifier.height(btnSize).padding(end = 8.dp).pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        when (event.type) {
                            PointerEventType.Enter,
                            PointerEventType.Move,
                            PointerEventType.Press -> isInteracting = true
                            PointerEventType.Exit,
                            PointerEventType.Release -> {
                                if (event.changes.none { it.pressed }) isInteracting = false
                            }
                        }
                    }
                }
            },
        shape = RoundedCornerShape(cornerRadius),
        color =
            if (isDesktop || isExpanded) MaterialTheme.colorScheme.secondaryContainer
            else Color.Transparent,
        contentColor =
            if (isDesktop || isExpanded) MaterialTheme.colorScheme.onSecondaryContainer
            else MaterialTheme.colorScheme.onSurface,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AnimatedVisibility(visible = isExpanded) {
                Row {
                    DisplayControllerButton(
                        checked = isPanZoomMode,
                        onCheckedChange = { onAction { viewModel.setPanZoomMode(!isPanZoomMode) } },
                        pressedIcon = Icons.Filled.PanTool,
                        unpressedIcon = Icons.Outlined.PanTool,
                        pressedContentDescription = stringResource(R.string.dispctrl_hint_exit_zoom),
                        unpressedContentDescription = stringResource(R.string.dispctrl_hint_enter_zoom),
                    )
                    DisplayControllerButton(
                        checked = isImeVisible,
                        onCheckedChange = { onAction { viewModel.setIsImeVisible(!isImeVisible) } },
                        pressedIcon = Icons.Filled.Keyboard,
                        unpressedIcon = Icons.Outlined.Keyboard,
                        pressedContentDescription = stringResource(R.string.dispctrl_hint_hide_keyboard),
                        unpressedContentDescription = stringResource(R.string.dispctrl_hint_show_keyboard),
                    )

                    val mouseControlIcons =
                        if (hasMouse) Icons.Filled.Mouse to Icons.Outlined.Mouse
                        else Icons.Filled.TouchApp to Icons.Outlined.TouchApp
                    val mouseControlDescriptions =
                        if (hasMouse) {
                            stringResource(R.string.dispctrl_hint_release_mouse) to
                                stringResource(R.string.dispctrl_hint_lock_mouse)
                        } else {
                            stringResource(R.string.dispctrl_hint_trackpad_mode_off) to
                                stringResource(R.string.dispctrl_hint_trackpad_mode_on)
                        }

                    DisplayControllerButton(
                        checked = if (hasMouse) isMouseLocked else useDisplayAsTouchpad,
                        onCheckedChange = {
                            onAction {
                                if (hasMouse) viewModel.setMouseLocked(!isMouseLocked)
                                else viewModel.setUseDisplayAsTouchpad(!useDisplayAsTouchpad)
                            }
                        },
                        pressedIcon = mouseControlIcons.first,
                        unpressedIcon = mouseControlIcons.second,
                        pressedContentDescription = mouseControlDescriptions.first,
                        unpressedContentDescription = mouseControlDescriptions.second,
                    )

                    if (isFullscreen) {
                        DisplayControllerButton(
                            checked = true,
                            onCheckedChange = { onAction { viewModel.setIsFullscreen(false) } },
                            pressedIcon = Icons.Filled.FullscreenExit,
                            unpressedIcon = Icons.Filled.FullscreenExit,
                            pressedContentDescription = stringResource(R.string.fullscreen_exit),
                            unpressedContentDescription = stringResource(R.string.fullscreen_exit),
                        )
                    }
                }
            }

            DisplayControllerButton(
                checked = isExpanded,
                onCheckedChange = {
                    if (isFullscreen) isExpandedLocally = !isExpandedLocally
                    else viewModel.toggleDisplay()
                },
                pressedIcon = Icons.Filled.Close,
                unpressedIcon = Icons.Outlined.Monitor,
                pressedContentDescription = stringResource(R.string.dispctrl_hint_close),
                unpressedContentDescription = stringResource(R.string.dispctrl_hint_options),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DisplayControllerButton(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    pressedIcon: ImageVector,
    unpressedIcon: ImageVector,
    pressedContentDescription: String,
    unpressedContentDescription: String,
    modifier: Modifier = Modifier,
) {
    val isDesktop = WindowInsets.isCaptionBarVisible
    val btnSize = if (isDesktop) DESKTOP_TOOLBAR_BTN_SIZE else MOBILE_TOOLBAR_BTN_SIZE
    IconToggleButton(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier.size(btnSize),
        colors =
            IconButtonDefaults.iconToggleButtonColors(
                checkedContentColor = MaterialTheme.colorScheme.primary
            ),
    ) {
        Icon(
            imageVector = if (checked) pressedIcon else unpressedIcon,
            contentDescription = if (checked) pressedContentDescription else unpressedContentDescription,
            modifier = Modifier.size(TOOLBAR_BTN_ICON_SIZE),
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Viewport(
    keyboardAreaHeight: Float,
    isPanZoomMode: Boolean,
    isMouseLocked: Boolean,
    hasMouse: Boolean,
    onTouchEvent: (MotionEvent, IntSize) -> Unit,
    content: @Composable () -> Unit,
) {
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }

    val scope = rememberCoroutineScope()
    var animationJob by remember { mutableStateOf<Job?>(null) }

    fun updateTransform(event: PointerEvent) {
        if (event.changes.any { it.isConsumed }) return
        val zoom = event.calculateZoom()
        val pan = event.calculatePan()
        val centroid = event.calculateCentroid(useCurrent = false)
        if (zoom == 1f && pan == Offset.Zero) return

        val currentScale = scale
        val newScale = (currentScale * zoom).coerceIn(1f, 10f)
        val zoomChange = newScale / currentScale
        scale = newScale

        val viewportCenter = Offset(size.width / 2f, size.height / 2f)
        val zoomCenter = viewportCenter + offset
        val centroidAfterZoom = (centroid - zoomCenter) * zoomChange + zoomCenter
        val counterOffset = (centroid - centroidAfterZoom)
        offset = offset + pan + counterOffset
    }

    suspend fun clampOffset() {
        val maxX = size.width * (scale - 1) / 2f
        val minX = -maxX
        val maxY = size.height * (scale - 1) / 2f
        val minY = -maxY - keyboardAreaHeight
        val targetOffset =
            Offset(x = offset.x.coerceIn(minX, maxX), y = offset.y.coerceIn(minY, maxY))
        animate(
            initialValue = offset,
            targetValue = targetOffset,
            typeConverter = Offset.VectorConverter,
            animationSpec = tween(durationMillis = 200),
        ) { value, _ ->
            offset = value
        }
    }

    LaunchedEffect(keyboardAreaHeight, size) {
        animationJob?.cancel()
        animationJob = launch { clampOffset() }
    }

    val gestureHandler: suspend androidx.compose.ui.input.pointer.PointerInputScope.() -> Unit = {
        if (isPanZoomMode) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                animationJob?.cancel()
                do {
                    val event = awaitPointerEvent()
                    updateTransform(event)
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                } while (event.changes.any { it.pressed })
                animationJob = scope.launch { clampOffset() }
            }
        }
    }

    val touchHandler = { event: MotionEvent ->
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) && isMouseLocked && hasMouse) {
            false
        } else if (!isPanZoomMode) {
            val centerX = size.width / 2f
            val centerY = size.height / 2f

            val matrix = Matrix()
            val graphicsLayerMatrix = Matrix()
            graphicsLayerMatrix.preScale(scale, scale, centerX, centerY)
            graphicsLayerMatrix.postTranslate(offset.x, offset.y)
            val inverseMatrix = Matrix()
            if (graphicsLayerMatrix.invert(inverseMatrix)) {
                matrix.postConcat(inverseMatrix)
            }
            val transformedEvent = MotionEvent.obtain(event)
            transformedEvent.transform(matrix)
            try {
                onTouchEvent(transformedEvent, size)
            } finally {
                transformedEvent.recycle()
            }
            true
        } else {
            false
        }
    }

    Box(modifier = Modifier.fillMaxSize().clipToBounds()) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offset.x,
                        translationY = offset.y,
                    )
        ) {
            content()
        }
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .onSizeChanged { size = it }
                    .pointerInteropFilter(onTouchEvent = touchHandler)
                    .pointerInput(isPanZoomMode, gestureHandler)
                    .background(Color.Transparent)
        )
    }
}

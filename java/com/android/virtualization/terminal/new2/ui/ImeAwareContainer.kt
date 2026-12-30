package com.android.virtualization.terminal.new2.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImeAwareContainer(
    modifier: Modifier = Modifier,
    isFocused: Boolean = true,
    isFullscreen: Boolean = false,
    hasPhysicalKeyboard: Boolean = false,
    isImeRequested: Boolean = false,
    onImeVisibilityChanged: (Boolean) -> Unit = {},
    toggledKeys: Set<ExtraKey> = emptySet(),
    onKeyAction: (ExtraKey, Int) -> Unit,
    content: @Composable (stablePadding: Dp) -> Unit,
) {
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val modifierKeysHeight = if (isLandscape) 40.dp else 80.dp

    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    val liveKeyboardDp = with(density) {
        if (isFullscreen) imeBottomPx.toDp()
        else (imeBottomPx - navBottomPx).coerceAtLeast(0).toDp()
    }

    val showBar = liveKeyboardDp > 0.dp && !hasPhysicalKeyboard
    val isWindowImeVisible = WindowInsets.isImeVisible

    var settledBottomPadding by remember { mutableStateOf(0.dp) }
    LaunchedEffect(liveKeyboardDp, showBar) {
        delay(150)
        settledBottomPadding = liveKeyboardDp + (if (showBar) modifierKeysHeight else 0.dp)
    }

    LaunchedEffect(isWindowImeVisible, isFocused) {
        if (isFocused) {
            onImeVisibilityChanged(isWindowImeVisible)
        }
    }

    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        content(settledBottomPadding)

        if (showBar) {
            val imeInsets = if (isFullscreen) {
                WindowInsets.ime
            } else {
                WindowInsets.ime.exclude(WindowInsets.navigationBars)
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(imeInsets)
            ) {
                ModifierKeys(toggledKeys = toggledKeys, onKeyAction = onKeyAction)
            }
        }
    }
}

package com.android.virtualization.terminal

import android.graphics.PixelFormat
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.android.virtualization.terminal.new2.core.VmController
import com.android.virtualization.terminal.new2.ui.main.DisplayResolution

internal class DisplayProvider(
    private val mainView: SurfaceView,
    private val cursorView: SurfaceView?,
    private val width: Int,
    private val height: Int,
    initialResolution: DisplayResolution,
    private val cid: Int,
) {
    private var currentResolution = initialResolution
    private val appContext = mainView.context.applicationContext as Application
    private var lastScaledW = 0
    private var lastScaledH = 0

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mainView.setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
            cursorView?.setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
        }
        mainView.holder.addCallback(Callback(SurfaceKind.MAIN))
        cursorView?.holder?.setFormat(PixelFormat.TRANSLUCENT)
        VmController.lxcVm?.setDisplayResolutionScale(initialResolution.scale)
    }

    fun setResolution(resolution: DisplayResolution) {
        if (currentResolution != resolution) {
            currentResolution = resolution
            VmController.lxcVm?.setDisplayResolutionScale(resolution.scale)
            mainView.post {
                if (mainView.holder.surface.isValid) {
                    updateDisplayResolution(mainView.holder, resolution)
                }
            }
        }
    }

    enum class SurfaceKind {
        MAIN,
        CURSOR,
    }

    inner class Callback(private val surfaceKind: SurfaceKind) : SurfaceHolder.Callback2 {
        override fun surfaceCreated(holder: SurfaceHolder) {
            if (surfaceKind != SurfaceKind.MAIN) return
            mainView.post {
                if (!holder.surface.isValid) return@post
                val (scaledW, scaledH) = computeScaledSize(currentResolution)
                lastScaledW = scaledW
                lastScaledH = scaledH
                holder.setFixedSize(scaledW, scaledH)
                VmController.lxcVm?.setDisplayResolutionScale(currentResolution.scale)
                VmController.updateSurfaceDimensions(scaledW.toFloat(), scaledH.toFloat())
                appContext.setEmbeddedSurface(holder.surface, 0, scaledW, scaledH)
                if (mainView is DisplaySurfaceView) {
                    mainView.refreshDisplay()
                }
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (surfaceKind != SurfaceKind.MAIN) return
            if (width <= 0 || height <= 0) return
            if (width == lastScaledW && height == lastScaledH) return
            lastScaledW = width
            lastScaledH = height
            VmController.updateSurfaceDimensions(width.toFloat(), height.toFloat())
            appContext.onEmbeddedSurfaceChanged(format, width, height)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (surfaceKind == SurfaceKind.MAIN) {
                lastScaledW = 0
                lastScaledH = 0
                appContext.onEmbeddedSurfaceDestroyed()
            }
        }

        override fun surfaceRedrawNeeded(holder: SurfaceHolder) {}
    }

    private fun computeScaledSize(resolution: DisplayResolution): Pair<Int, Int> {
        val w = if (mainView.width > 0) mainView.width else width
        val h = if (mainView.height > 0) mainView.height else height
        val scale = resolution.scale
        return (w * scale).toInt().coerceAtLeast(1) to (h * scale).toInt().coerceAtLeast(1)
    }

    private fun updateDisplayResolution(holder: SurfaceHolder, resolution: DisplayResolution) {
        if (mainView.width == 0 || mainView.height == 0) return
        val (scaledW, scaledH) = computeScaledSize(resolution)
        if (scaledW == lastScaledW && scaledH == lastScaledH) return
        lastScaledW = scaledW
        lastScaledH = scaledH
        holder.setFixedSize(scaledW, scaledH)
        VmController.updateSurfaceDimensions(scaledW.toFloat(), scaledH.toFloat())
        appContext.onEmbeddedSurfaceChanged(0, scaledW, scaledH)
    }
}

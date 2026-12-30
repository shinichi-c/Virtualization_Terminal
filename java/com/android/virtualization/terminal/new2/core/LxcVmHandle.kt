package com.android.virtualization.terminal.new2.core

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

interface LxcGuestAgent {
    fun shutdownAsync()
}

class LxcVmHandle(
    val name: String,
    val cid: Int,
    private val backend: Backend,
) {
    interface Backend {
        fun isRunning(): Boolean
        @Throws(IOException::class) fun stop()
        @Throws(IOException::class) fun connectVsock(port: Long): ParcelFileDescriptor
        @Throws(IOException::class) fun getConsoleOutput(): InputStream
        @Throws(IOException::class) fun getConsoleInput(): OutputStream?
        @Throws(IOException::class) fun getLogOutput(): InputStream
        @Throws(IOException::class) fun shareDirectory(hostPath: String)
        @Throws(IOException::class) fun unshareDirectory(hostPath: String)
        @Throws(IOException::class) fun attachUsbDevice(connection: UsbDeviceConnection, device: UsbDevice)
        @Throws(IOException::class) fun detachUsbDevice(device: UsbDevice)

        // Input forwarding (DisplayScreen / DisplaySurfaceView / InputForwarder -> wayland_android_bridge)
        fun sendMultiTouchEvent(event: MotionEvent): Boolean
        fun sendTrackpadEvent(event: MotionEvent): Boolean
        fun sendMouseEvent(event: MotionEvent): Boolean
        fun sendKeyEvent(scanCode: Short, down: Boolean): Boolean
        fun sendRawKeyEvent(event: KeyEvent): Boolean
        fun sendTabletModeEvent(tabletMode: Boolean)
        fun setDisplayResolutionScale(scale: Float)
    }

    fun isRunning(): Boolean = backend.isRunning()
    fun stop() = backend.stop()
    fun connectVsock(port: Long): ParcelFileDescriptor = backend.connectVsock(port)
    fun getConsoleOutput(): InputStream = backend.getConsoleOutput()
    fun getConsoleInput(): OutputStream? = backend.getConsoleInput()
    fun getLogOutput(): InputStream = backend.getLogOutput()
    fun shareDirectory(hostPath: String) = backend.shareDirectory(hostPath)
    fun unshareDirectory(hostPath: String) = backend.unshareDirectory(hostPath)
    fun attachUsbDevice(connection: UsbDeviceConnection, device: UsbDevice) =
        backend.attachUsbDevice(connection, device)
    fun detachUsbDevice(device: UsbDevice) = backend.detachUsbDevice(device)

    fun sendMultiTouchEvent(event: MotionEvent): Boolean = backend.sendMultiTouchEvent(event)
    fun sendTrackpadEvent(event: MotionEvent): Boolean = backend.sendTrackpadEvent(event)
    fun sendMouseEvent(event: MotionEvent): Boolean = backend.sendMouseEvent(event)
    fun sendKeyEvent(scanCode: Short, down: Boolean): Boolean = backend.sendKeyEvent(scanCode, down)
    fun sendRawKeyEvent(event: KeyEvent): Boolean = backend.sendRawKeyEvent(event)
    fun sendTabletModeEvent(tabletMode: Boolean) = backend.sendTabletModeEvent(tabletMode)
    fun setDisplayResolutionScale(scale: Float) = backend.setDisplayResolutionScale(scale)
}

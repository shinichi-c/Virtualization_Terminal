package com.android.virtualization.terminal

import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.android.virtualization.terminal.Constants.TAG
import com.android.virtualization.terminal.new2.core.LxcVmHandle

internal class InputForwarder(
    private val context: Context,
    private val lxcVm: LxcVmHandle,
    touchReceiver: View,
    mouseReceiver: View,
    keyReceiver: DisplaySurfaceView,
    private val onMouseLockRelease: () -> Unit,
) {
    private var inputDeviceListener: InputManager.InputDeviceListener? = null
    private var isTabletMode = false

    init {
        setupMouseReceiver(mouseReceiver)
        setupKeyReceiver(keyReceiver)
        setupTabletModeHandler(touchReceiver.handler)
    }

    fun cleanUp() {
        if (inputDeviceListener != null) {
            val im = context.getSystemService(InputManager::class.java)
            im?.unregisterInputDeviceListener(inputDeviceListener)
            inputDeviceListener = null
        }
    }

    private fun setupMouseReceiver(receiver: View) {
        receiver.requestUnbufferedDispatch(InputDevice.SOURCE_ANY)
        receiver.setOnCapturedPointerListener { _, event ->
            if (event == null) return@setOnCapturedPointerListener false
            val eventSource = event.source
            if ((eventSource and InputDevice.SOURCE_CLASS_POSITION) != 0) {
                return@setOnCapturedPointerListener lxcVm.sendTrackpadEvent(event)
            }
            lxcVm.sendMouseEvent(event)
        }
    }

    private fun setupKeyReceiver(receiver: DisplaySurfaceView) {
        receiver.lxcVm = lxcVm
        receiver.setOnKeyListener { _, code, event ->
            if (isVolumeKey(code)) return@setOnKeyListener false
            if (event != null) {
                if (event.isCtrlPressed && event.isAltPressed) {
                    onMouseLockRelease()
                }
                if (event.scanCode != 0) {
                    lxcVm.sendRawKeyEvent(event)
                } else {
                    val scanCode = receiver.convertAndroidKeyCodeToEvdevScanCode(event.keyCode)
                    if (scanCode != (-1).toShort()) {
                        lxcVm.sendKeyEvent(scanCode, event.action != KeyEvent.ACTION_UP)
                    } else {
                        lxcVm.sendRawKeyEvent(event)
                    }
                }
            } else {
                false
            }
        }
    }

    private fun setupTabletModeHandler(handler: Handler?) {
        val im = context.getSystemService(InputManager::class.java) ?: return
        inputDeviceListener =
            object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(deviceId: Int) = setTabletModeConditionally()
                override fun onInputDeviceRemoved(deviceId: Int) = setTabletModeConditionally()
                override fun onInputDeviceChanged(deviceId: Int) = setTabletModeConditionally()
            }
        im.registerInputDeviceListener(inputDeviceListener, handler)
    }

    fun setTabletModeConditionally() {
        val tabletModeNeeded = !hasPhysicalKeyboard()
        if (tabletModeNeeded != isTabletMode) {
            Log.d(TAG, "switching to ${if (tabletModeNeeded) "tablet mode" else "desktop mode"}")
            isTabletMode = tabletModeNeeded
            lxcVm.sendTabletModeEvent(tabletModeNeeded)
        }
    }

    companion object {
        private fun isVolumeKey(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                keyCode == KeyEvent.KEYCODE_VOLUME_MUTE

        private fun hasPhysicalKeyboard(): Boolean {
            for (id in InputDevice.getDeviceIds()) {
                val d = InputDevice.getDevice(id) ?: continue
                val isKeyboard =
                    (d.sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
                if (!d.isVirtual && d.isEnabled && isKeyboard) return true
            }
            return false
        }
    }
}

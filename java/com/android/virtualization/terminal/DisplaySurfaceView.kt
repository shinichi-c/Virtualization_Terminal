package com.android.virtualization.terminal

import android.content.Context
import android.os.SystemClock
import android.system.virtualmachine.VirtualMachine
import android.text.InputType
import android.util.AttributeSet
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import com.android.virtualization.terminal.new2.core.LxcVmHandle

val HARDWARE_KEYCODE_SHIFT: Short = 42

class DisplaySurfaceView(context: Context, attrs: AttributeSet?) : SurfaceView(context, attrs) {
    lateinit var virtualMachine: VirtualMachine
    var lxcVm: LxcVmHandle? = null
    var onImeKeySent: (() -> Unit)? = null

    var isSoftInputAllowed: Boolean = true
        set(value) {
            field = value
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.restartInput(this)
        }

    init {
        setFocusable(true)
        setFocusableInTouchMode(true)
    }

    fun showSoftInput() {
        if (requestFocus()) {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(this, 0)
        }
    }

    fun hideSoftInput() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    fun refreshDisplay() {
        try {
            val handle = lxcVm
            if (handle != null) {
                val now = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, 0f, 0f, 0)
                event.source = InputDevice.SOURCE_MOUSE
                try {
                    handle.sendMouseEvent(event)
                } finally {
                    event.recycle()
                }
            } else if (::virtualMachine.isInitialized) {
                val now = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_MOVE, 0f, 0f, 0)
                event.source = InputDevice.SOURCE_MOUSE
                try {
                    virtualMachine.sendMouseEvent(event)
                    event.setLocation(1f, 0f)
                    virtualMachine.sendMouseEvent(event)
                    event.setLocation(0f, 0f)
                    virtualMachine.sendMouseEvent(event)
                } finally {
                    event.recycle()
                }
            }
        } catch (_: Exception) {}
    }

    fun convertAndroidKeyCodeToEvdevScanCode(androidKeyCode: Int): Short {
        return when (androidKeyCode) {
            KeyEvent.KEYCODE_A -> 0x1E
            KeyEvent.KEYCODE_B -> 0x30
            KeyEvent.KEYCODE_C -> 0x2E
            KeyEvent.KEYCODE_D -> 0x20
            KeyEvent.KEYCODE_E -> 0x12
            KeyEvent.KEYCODE_F -> 0x21
            KeyEvent.KEYCODE_G -> 0x22
            KeyEvent.KEYCODE_H -> 0x23
            KeyEvent.KEYCODE_I -> 0x17
            KeyEvent.KEYCODE_J -> 0x24
            KeyEvent.KEYCODE_K -> 0x25
            KeyEvent.KEYCODE_L -> 0x26
            KeyEvent.KEYCODE_M -> 0x32
            KeyEvent.KEYCODE_N -> 0x31
            KeyEvent.KEYCODE_O -> 0x18
            KeyEvent.KEYCODE_P -> 0x19
            KeyEvent.KEYCODE_Q -> 0x10
            KeyEvent.KEYCODE_R -> 0x13
            KeyEvent.KEYCODE_S -> 0x1F
            KeyEvent.KEYCODE_T -> 0x14
            KeyEvent.KEYCODE_U -> 0x16
            KeyEvent.KEYCODE_V -> 0x2F
            KeyEvent.KEYCODE_W -> 0x11
            KeyEvent.KEYCODE_X -> 0x2D
            KeyEvent.KEYCODE_Y -> 0x15
            KeyEvent.KEYCODE_Z -> 0x2C

            KeyEvent.KEYCODE_F1 -> 0x3B
            KeyEvent.KEYCODE_F2 -> 0x3C
            KeyEvent.KEYCODE_F3 -> 0x3D
            KeyEvent.KEYCODE_F4 -> 0x3E
            KeyEvent.KEYCODE_F5 -> 0x3F
            KeyEvent.KEYCODE_F6 -> 0x40
            KeyEvent.KEYCODE_F7 -> 0x41
            KeyEvent.KEYCODE_F8 -> 0x42
            KeyEvent.KEYCODE_F9 -> 0x43
            KeyEvent.KEYCODE_F10 -> 0x44
            KeyEvent.KEYCODE_F11 -> 0x57
            KeyEvent.KEYCODE_F12 -> 0x58

            KeyEvent.KEYCODE_0 -> 0x0B
            KeyEvent.KEYCODE_1 -> 0x02
            KeyEvent.KEYCODE_2 -> 0x03
            KeyEvent.KEYCODE_3 -> 0x04
            KeyEvent.KEYCODE_4 -> 0x05
            KeyEvent.KEYCODE_5 -> 0x06
            KeyEvent.KEYCODE_6 -> 0x07
            KeyEvent.KEYCODE_7 -> 0x08
            KeyEvent.KEYCODE_8 -> 0x09
            KeyEvent.KEYCODE_9 -> 0x0A

            KeyEvent.KEYCODE_SPACE -> 0x39
            KeyEvent.KEYCODE_ENTER -> 0x1C
            KeyEvent.KEYCODE_DEL -> 0x0E
            KeyEvent.KEYCODE_FORWARD_DEL -> 0x6F
            KeyEvent.KEYCODE_TAB -> 0x0F
            KeyEvent.KEYCODE_ESCAPE -> 0x01
            KeyEvent.KEYCODE_MINUS -> 0x0C
            KeyEvent.KEYCODE_EQUALS -> 0x0D
            KeyEvent.KEYCODE_LEFT_BRACKET -> 0x1A
            KeyEvent.KEYCODE_RIGHT_BRACKET -> 0x1B
            KeyEvent.KEYCODE_BACKSLASH -> 0x2B
            KeyEvent.KEYCODE_SEMICOLON -> 0x27
            KeyEvent.KEYCODE_APOSTROPHE -> 0x28
            KeyEvent.KEYCODE_GRAVE -> 0x29
            KeyEvent.KEYCODE_COMMA -> 0x33
            KeyEvent.KEYCODE_PERIOD -> 0x34
            KeyEvent.KEYCODE_SLASH -> 0x35

            KeyEvent.KEYCODE_CTRL_LEFT -> 0x1D
            KeyEvent.KEYCODE_ALT_LEFT -> 0x38
            KeyEvent.KEYCODE_SHIFT_LEFT -> 0x2A
            KeyEvent.KEYCODE_SHIFT_RIGHT -> 0x36
            KeyEvent.KEYCODE_MOVE_HOME -> 0x66
            KeyEvent.KEYCODE_MOVE_END -> 0x6B
            KeyEvent.KEYCODE_PAGE_UP -> 0x68
            KeyEvent.KEYCODE_PAGE_DOWN -> 0x6D

            KeyEvent.KEYCODE_DPAD_UP -> 0x67
            KeyEvent.KEYCODE_DPAD_DOWN -> 0x6C
            KeyEvent.KEYCODE_DPAD_LEFT -> 0x69
            KeyEvent.KEYCODE_DPAD_RIGHT -> 0x6A

            KeyEvent.KEYCODE_STAR -> 0x09
            KeyEvent.KEYCODE_POUND -> 0x04
            KeyEvent.KEYCODE_AT -> 0x03
            KeyEvent.KEYCODE_PLUS -> 0x0D
            else -> -1
        }
    }

    fun shouldSyntheticallyPressShift(event: KeyEvent): Boolean {
        val keysRequiringShiftOverride =
            setOf(
                KeyEvent.KEYCODE_AT,
                KeyEvent.KEYCODE_POUND,
                KeyEvent.KEYCODE_STAR,
                KeyEvent.KEYCODE_PLUS,
            )
        return event.keyCode in keysRequiringShiftOverride
    }

    inner class InputConnection : BaseInputConnection(this, false) {
        private val keyCharMap by lazy { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            val handle = lxcVm
            if (handle != null) {
                if (event.scanCode != 0) {
                    val res = handle.sendRawKeyEvent(event)
                    if (event.action == KeyEvent.ACTION_UP) post { onImeKeySent?.invoke() }
                    return res
                }
                val isDown = event.action != KeyEvent.ACTION_UP
                val needsShift = isDown && (event.isShiftPressed || shouldSyntheticallyPressShift(event))
                if (needsShift) handle.sendKeyEvent(HARDWARE_KEYCODE_SHIFT, true)
                val scanCode = convertAndroidKeyCodeToEvdevScanCode(event.keyCode)
                val result =
                    if (scanCode != (-1).toShort()) {
                        handle.sendKeyEvent(scanCode, isDown)
                    } else {
                        handle.sendRawKeyEvent(event)
                    }
                if (needsShift) handle.sendKeyEvent(HARDWARE_KEYCODE_SHIFT, false)
                if (!isDown) post { onImeKeySent?.invoke() }
                return result
            }

            if (event.scanCode != 0) {
                return super.sendKeyEvent(event)
            }
            val isDown = event.action != MotionEvent.ACTION_UP
            val needsShift = isDown && (event.isShiftPressed || shouldSyntheticallyPressShift(event))
            if (needsShift) {
                virtualMachine.sendKeyEvent(HARDWARE_KEYCODE_SHIFT, true)
            }
            val result =
                virtualMachine.sendKeyEvent(
                    convertAndroidKeyCodeToEvdevScanCode(event.keyCode),
                    isDown,
                )
            if (needsShift) {
                virtualMachine.sendKeyEvent(HARDWARE_KEYCODE_SHIFT, false)
            }
            return result
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val handle = lxcVm
            if (handle != null && !text.isNullOrEmpty()) {
                val events = keyCharMap.getEvents(text.toString().toCharArray())
                if (events != null) {
                    for (ev in events) {
                        handle.sendRawKeyEvent(ev)
                    }
                    post { onImeKeySent?.invoke() }
                    return true
                }
            }
            return super.commitText(text, newCursorPosition)
        }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!isSoftInputAllowed) return null
        outAttrs.inputType =
            InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions =
            outAttrs.imeOptions or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_FLAG_NO_FULLSCREEN
        return InputConnection()
    }
}

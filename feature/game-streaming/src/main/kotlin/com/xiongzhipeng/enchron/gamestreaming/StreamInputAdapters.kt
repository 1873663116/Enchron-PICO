package com.xiongzhipeng.enchron.gamestreaming

import android.content.Context
import android.os.VibrationEffect
import android.os.VibratorManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import kotlin.math.abs
import kotlin.math.roundToInt

object AndroidToWindowsVkMapper {
    const val MODIFIER_SHIFT: Byte = 0x01
    const val MODIFIER_CTRL: Byte = 0x02
    const val MODIFIER_ALT: Byte = 0x04
    const val MODIFIER_META: Byte = 0x08

    fun mapKeyCode(androidKeyCode: Int): Short? {
        return when (androidKeyCode) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> (0x41 + (androidKeyCode - KeyEvent.KEYCODE_A)).toShort()
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> (0x30 + (androidKeyCode - KeyEvent.KEYCODE_0)).toShort()
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> (0x70 + (androidKeyCode - KeyEvent.KEYCODE_F1)).toShort()
            KeyEvent.KEYCODE_ENTER -> 0x0D
            KeyEvent.KEYCODE_ESCAPE -> 0x1B
            KeyEvent.KEYCODE_DEL -> 0x08
            KeyEvent.KEYCODE_TAB -> 0x09
            KeyEvent.KEYCODE_SPACE -> 0x20
            KeyEvent.KEYCODE_DPAD_LEFT -> 0x25
            KeyEvent.KEYCODE_DPAD_UP -> 0x26
            KeyEvent.KEYCODE_DPAD_RIGHT -> 0x27
            KeyEvent.KEYCODE_DPAD_DOWN -> 0x28
            KeyEvent.KEYCODE_SHIFT_LEFT -> 0xA0
            KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xA1
            KeyEvent.KEYCODE_CTRL_LEFT -> 0xA2
            KeyEvent.KEYCODE_CTRL_RIGHT -> 0xA3
            KeyEvent.KEYCODE_ALT_LEFT -> 0xA4
            KeyEvent.KEYCODE_ALT_RIGHT -> 0xA5
            KeyEvent.KEYCODE_META_LEFT -> 0x5B
            KeyEvent.KEYCODE_META_RIGHT -> 0x5C
            KeyEvent.KEYCODE_MINUS -> 0xBD
            KeyEvent.KEYCODE_EQUALS -> 0xBB
            KeyEvent.KEYCODE_LEFT_BRACKET -> 0xDB
            KeyEvent.KEYCODE_RIGHT_BRACKET -> 0xDD
            KeyEvent.KEYCODE_BACKSLASH -> 0xDC
            KeyEvent.KEYCODE_SEMICOLON -> 0xBA
            KeyEvent.KEYCODE_APOSTROPHE -> 0xDE
            KeyEvent.KEYCODE_COMMA -> 0xBC
            KeyEvent.KEYCODE_PERIOD -> 0xBE
            KeyEvent.KEYCODE_SLASH -> 0xBF
            KeyEvent.KEYCODE_GRAVE -> 0xC0
            else -> null
        }?.toShort()
    }

    fun modifiersFromMetaState(metaState: Int): Byte {
        var mod = 0
        if ((metaState and KeyEvent.META_SHIFT_ON) != 0) mod = mod or MODIFIER_SHIFT.toInt()
        if ((metaState and KeyEvent.META_CTRL_ON) != 0) mod = mod or MODIFIER_CTRL.toInt()
        if ((metaState and KeyEvent.META_ALT_ON) != 0) mod = mod or MODIFIER_ALT.toInt()
        if ((metaState and KeyEvent.META_META_ON) != 0) mod = mod or MODIFIER_META.toInt()
        return mod.toByte()
    }

    fun isControlsSummonShortcut(androidKeyCode: Int, metaState: Int): Boolean {
        val hasChord = (metaState and KeyEvent.META_CTRL_ON) != 0 &&
            (metaState and KeyEvent.META_ALT_ON) != 0 &&
            (metaState and KeyEvent.META_SHIFT_ON) != 0
        return hasChord && (androidKeyCode == KeyEvent.KEYCODE_M || androidKeyCode == KeyEvent.KEYCODE_Q)
    }
}

object GamepadFlagMapper {
    const val A_FLAG: Int = 0x1000
    const val B_FLAG: Int = 0x2000
    const val X_FLAG: Int = 0x4000
    const val Y_FLAG: Int = 0x8000
    const val UP_FLAG: Int = 0x0001
    const val DOWN_FLAG: Int = 0x0002
    const val LEFT_FLAG: Int = 0x0004
    const val RIGHT_FLAG: Int = 0x0008
    const val PLAY_FLAG: Int = 0x0010
    const val BACK_FLAG: Int = 0x0020
    const val LS_CLK_FLAG: Int = 0x0040
    const val RS_CLK_FLAG: Int = 0x0080
    const val LB_FLAG: Int = 0x0100
    const val RB_FLAG: Int = 0x0200
    const val SPECIAL_FLAG: Int = 0x0400

    fun flagForKeyCode(keyCode: Int): Int {
        return when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> A_FLAG
            KeyEvent.KEYCODE_BUTTON_B -> B_FLAG
            KeyEvent.KEYCODE_BUTTON_X -> X_FLAG
            KeyEvent.KEYCODE_BUTTON_Y -> Y_FLAG
            KeyEvent.KEYCODE_BUTTON_L1 -> LB_FLAG
            KeyEvent.KEYCODE_BUTTON_R1 -> RB_FLAG
            KeyEvent.KEYCODE_BUTTON_START -> PLAY_FLAG
            KeyEvent.KEYCODE_BUTTON_SELECT -> BACK_FLAG
            KeyEvent.KEYCODE_BUTTON_THUMBL -> LS_CLK_FLAG
            KeyEvent.KEYCODE_BUTTON_THUMBR -> RS_CLK_FLAG
            KeyEvent.KEYCODE_BUTTON_MODE -> SPECIAL_FLAG
            KeyEvent.KEYCODE_DPAD_UP -> UP_FLAG
            KeyEvent.KEYCODE_DPAD_DOWN -> DOWN_FLAG
            KeyEvent.KEYCODE_DPAD_LEFT -> LEFT_FLAG
            KeyEvent.KEYCODE_DPAD_RIGHT -> RIGHT_FLAG
            else -> 0
        }
    }

    fun normalizeStick(axisValue: Float, deadzone: Float = 0.08f): Short {
        if (abs(axisValue) < deadzone) return 0
        return StreamGamepadMapping.axisValue(axisValue.coerceIn(-1f, 1f))
    }

    fun normalizeTrigger(axisValue: Float): Byte {
        return StreamGamepadMapping.triggerByte(axisValue.coerceIn(0f, 1f)).toByte()
    }
}

class StreamInputController(
    private val context: Context? = null,
    private val onPointerCaptureChanged: (Boolean) -> Unit = {},
    private val onSummonControlsDuringCapture: () -> Unit = {}
) {
    private var buttonFlags: Int = 0
    private var leftTrigger: Byte = 0
    private var rightTrigger: Byte = 0
    private var leftStickX: Short = 0
    private var leftStickY: Short = 0
    private var rightStickX: Short = 0
    private var rightStickY: Short = 0
    private var pointerCaptured: Boolean = false

    fun requestPointerCapture(view: View) {
        runCatching {
            view.requestFocus()
            view.requestPointerCapture()
            pointerCaptured = true
            onPointerCaptureChanged(true)
        }
    }

    fun releasePointerCapture(view: View) {
        runCatching {
            view.releasePointerCapture()
        }
        pointerCaptured = false
        onPointerCaptureChanged(false)
    }

    fun handleKeyEvent(event: KeyEvent, hostView: View? = null): Boolean {
        val isDown = event.action == KeyEvent.ACTION_DOWN
        if (isDown && AndroidToWindowsVkMapper.isControlsSummonShortcut(event.keyCode, event.metaState)) {
            hostView?.let { releasePointerCapture(it) }
            onSummonControlsDuringCapture()
            return true
        }
        val gpFlag = GamepadFlagMapper.flagForKeyCode(event.keyCode)
        val isGamepad = (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (isGamepad && gpFlag != 0) {
            buttonFlags = if (isDown) buttonFlags or gpFlag else buttonFlags and gpFlag.inv()
            flushGamepadState()
            return true
        }
        val vk = AndroidToWindowsVkMapper.mapKeyCode(event.keyCode) ?: return false
        val action = if (isDown) NativeMoonlightClient.KEY_ACTION_DOWN else NativeMoonlightClient.KEY_ACTION_UP
        val mods = AndroidToWindowsVkMapper.modifiersFromMetaState(event.metaState)
        NativeMoonlightClient.sendKeyboardEvent(vk, action, mods)
        return true
    }

    fun handleCapturedPointerEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x.roundToInt().coerceIn(-32767, 32767).toShort()
                val dy = event.y.roundToInt().coerceIn(-32767, 32767).toShort()
                if (dx.toInt() != 0 || dy.toInt() != 0) {
                    NativeMoonlightClient.sendMouseMove(dx, dy)
                }
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                val btn = mapMouseButton(event.actionButton)
                if (btn != 0) NativeMoonlightClient.sendMouseButton(NativeMoonlightClient.BUTTON_ACTION_PRESS, btn)
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                val btn = mapMouseButton(event.actionButton)
                if (btn != 0) NativeMoonlightClient.sendMouseButton(NativeMoonlightClient.BUTTON_ACTION_RELEASE, btn)
            }
            MotionEvent.ACTION_SCROLL -> {
                val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL).roundToInt().coerceIn(-127, 127).toByte()
                if (vScroll.toInt() != 0) NativeMoonlightClient.sendScroll(vScroll)
            }
        }
        return true
    }

    fun handleJoystickMotionEvent(event: MotionEvent): Boolean {
        leftStickX = GamepadFlagMapper.normalizeStick(event.getAxisValue(MotionEvent.AXIS_X))
        leftStickY = GamepadFlagMapper.normalizeStick(-event.getAxisValue(MotionEvent.AXIS_Y))
        rightStickX = GamepadFlagMapper.normalizeStick(event.getAxisValue(MotionEvent.AXIS_Z))
        rightStickY = GamepadFlagMapper.normalizeStick(-event.getAxisValue(MotionEvent.AXIS_RZ))
        leftTrigger = GamepadFlagMapper.normalizeTrigger(event.getAxisValue(MotionEvent.AXIS_LTRIGGER))
        rightTrigger = GamepadFlagMapper.normalizeTrigger(event.getAxisValue(MotionEvent.AXIS_RTRIGGER))
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        buttonFlags = buttonFlags and (GamepadFlagMapper.LEFT_FLAG or GamepadFlagMapper.RIGHT_FLAG or GamepadFlagMapper.UP_FLAG or GamepadFlagMapper.DOWN_FLAG).inv()
        if (hatX < -0.5f) buttonFlags = buttonFlags or GamepadFlagMapper.LEFT_FLAG
        if (hatX > 0.5f) buttonFlags = buttonFlags or GamepadFlagMapper.RIGHT_FLAG
        if (hatY < -0.5f) buttonFlags = buttonFlags or GamepadFlagMapper.UP_FLAG
        if (hatY > 0.5f) buttonFlags = buttonFlags or GamepadFlagMapper.DOWN_FLAG
        flushGamepadState()
        return true
    }

    fun applyRumble(lowFreqMotor: Int, highFreqMotor: Int) {
        val ctx = context ?: return
        runCatching {
            val vm = ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager ?: return
            val amp = ((lowFreqMotor + highFreqMotor) / 512).coerceIn(0, 255)
            if (amp == 0) {
                vm.defaultVibrator.cancel()
            } else {
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(80L, amp))
            }
        }
    }

    private fun flushGamepadState() {
        NativeMoonlightClient.sendMultiControllerEvent(
            controllerNumber = 0,
            activeGamepadMask = 1,
            buttonFlags = buttonFlags,
            leftTrigger = leftTrigger,
            rightTrigger = rightTrigger,
            leftStickX = leftStickX,
            leftStickY = leftStickY,
            rightStickX = rightStickX,
            rightStickY = rightStickY
        )
    }

    private fun mapMouseButton(actionButton: Int): Int {
        return when (actionButton) {
            MotionEvent.BUTTON_PRIMARY -> NativeMoonlightClient.BUTTON_LEFT
            MotionEvent.BUTTON_SECONDARY -> NativeMoonlightClient.BUTTON_RIGHT
            MotionEvent.BUTTON_TERTIARY -> NativeMoonlightClient.BUTTON_MIDDLE
            else -> 0
        }
    }
}

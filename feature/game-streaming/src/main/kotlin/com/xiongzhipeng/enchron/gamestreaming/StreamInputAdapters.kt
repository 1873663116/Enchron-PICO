package com.xiongzhipeng.enchron.gamestreaming

import android.content.Context
import android.hardware.Sensor
import android.hardware.input.InputManager
import android.os.CombinedVibration
import android.os.VibrationEffect
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import java.lang.ref.WeakReference
import kotlin.math.abs

interface MoonlightInputSender {
    fun sendKeyboardEvent(keyCode: Short, action: Byte, modifiers: Byte): Int
    fun sendMouseMove(dx: Short, dy: Short): Int
    fun sendMousePosition(x: Short, y: Short, refWidth: Short, refHeight: Short): Int
    fun sendMouseButton(action: Byte, button: Int): Int
    fun sendScroll(clicks: Byte): Int
    fun sendHighResScroll(scrollAmount: Short): Int
    fun sendHighResHScroll(scrollAmount: Short): Int
    fun sendMultiControllerEvent(
        controllerNumber: Short,
        activeGamepadMask: Short,
        buttonFlags: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short
    ): Int

    fun sendControllerArrival(
        controllerNumber: Byte,
        activeGamepadMask: Short,
        type: Byte,
        supportedButtonFlags: Int,
        capabilities: Short
    ): Int
}

object RealMoonlightInputSender : MoonlightInputSender {
    private const val LI_ERR_UNSUPPORTED: Int = -5501

    override fun sendKeyboardEvent(keyCode: Short, action: Byte, modifiers: Byte): Int =
        runCatching { NativeMoonlightClient.sendKeyboardEvent(keyCode, action, modifiers) }.getOrDefault(-1)

    override fun sendMouseMove(dx: Short, dy: Short): Int =
        runCatching { NativeMoonlightClient.sendMouseMove(dx, dy) }.getOrDefault(-1)

    override fun sendMousePosition(x: Short, y: Short, refWidth: Short, refHeight: Short): Int =
        runCatching { NativeMoonlightClient.sendMousePosition(x, y, refWidth, refHeight) }.getOrDefault(-1)

    override fun sendMouseButton(action: Byte, button: Int): Int =
        runCatching { NativeMoonlightClient.sendMouseButton(action, button) }.getOrDefault(-1)

    override fun sendScroll(clicks: Byte): Int =
        runCatching { NativeMoonlightClient.sendScroll(clicks) }.getOrDefault(-1)

    override fun sendHighResScroll(scrollAmount: Short): Int =
        runCatching { NativeMoonlightClient.sendHighResScroll(scrollAmount) }.getOrDefault(-1)

    override fun sendHighResHScroll(scrollAmount: Short): Int =
        runCatching { NativeMoonlightClient.sendHighResHScroll(scrollAmount) }.getOrDefault(-1)

    override fun sendMultiControllerEvent(
        controllerNumber: Short,
        activeGamepadMask: Short,
        buttonFlags: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short
    ): Int = runCatching {
        NativeMoonlightClient.sendMultiControllerEvent(
            controllerNumber = controllerNumber,
            activeGamepadMask = activeGamepadMask,
            buttonFlags = buttonFlags,
            leftTrigger = leftTrigger,
            rightTrigger = rightTrigger,
            leftStickX = leftStickX,
            leftStickY = leftStickY,
            rightStickX = rightStickX,
            rightStickY = rightStickY
        )
    }.getOrDefault(-1)

    override fun sendControllerArrival(
        controllerNumber: Byte,
        activeGamepadMask: Short,
        type: Byte,
        supportedButtonFlags: Int,
        capabilities: Short
    ): Int = runCatching {
        val rc = NativeMoonlightClient.sendControllerArrival(
            controllerNumber = controllerNumber,
            activeGamepadMask = activeGamepadMask,
            type = type,
            supportedButtonFlags = supportedButtonFlags,
            capabilities = capabilities
        )
        if (rc == LI_ERR_UNSUPPORTED) {
            NativeMoonlightClient.sendMultiControllerEvent(
                controllerNumber = controllerNumber.toShort(),
                activeGamepadMask = activeGamepadMask,
                buttonFlags = 0,
                leftTrigger = 0,
                rightTrigger = 0,
                leftStickX = 0,
                leftStickY = 0,
                rightStickX = 0,
                rightStickY = 0
            )
        } else {
            rc
        }
    }.getOrDefault(-1)
}

internal interface GamepadHapticsSink {
    fun applyMotors(
        deviceId: Int,
        lowFreqAmplitude: Int,
        highFreqAmplitude: Int,
        leftTriggerAmplitude: Int,
        rightTriggerAmplitude: Int
    )

    fun cancel(deviceId: Int)
}

internal object AndroidGamepadHapticsSink : GamepadHapticsSink {
    private const val RUMBLE_DURATION_MS: Long = 1000L

    override fun applyMotors(
        deviceId: Int,
        lowFreqAmplitude: Int,
        highFreqAmplitude: Int,
        leftTriggerAmplitude: Int,
        rightTriggerAmplitude: Int
    ) {
        runCatching {
            val device = InputDevice.getDevice(deviceId) ?: return
            val vibratorManager = device.vibratorManager
            val vibratorIds = vibratorManager.vibratorIds
            if (vibratorIds.isEmpty()) return

            val low = lowFreqAmplitude.coerceIn(0, 255)
            val high = highFreqAmplitude.coerceIn(0, 255)
            val leftTrigger = leftTriggerAmplitude.coerceIn(0, 255)
            val rightTrigger = rightTriggerAmplitude.coerceIn(0, 255)

            if (vibratorIds.size == 1) {
                val combined = maxOf(low, high)
                if (combined == 0) {
                    vibratorManager.cancel()
                } else {
                    val vibration = CombinedVibration.startParallel()
                        .addVibrator(vibratorIds[0], VibrationEffect.createOneShot(RUMBLE_DURATION_MS, combined))
                        .combine()
                    vibratorManager.vibrate(vibration)
                }
                return
            }

            val hasTriggerMotors = vibratorIds.size >= 4
            val activeLeftTrigger = if (hasTriggerMotors) leftTrigger else 0
            val activeRightTrigger = if (hasTriggerMotors) rightTrigger else 0
            if (low == 0 && high == 0 && activeLeftTrigger == 0 && activeRightTrigger == 0) {
                vibratorManager.cancel()
                return
            }

            val builder = CombinedVibration.startParallel()
            if (low > 0) {
                builder.addVibrator(vibratorIds[0], VibrationEffect.createOneShot(RUMBLE_DURATION_MS, low))
            }
            if (high > 0) {
                builder.addVibrator(vibratorIds[1], VibrationEffect.createOneShot(RUMBLE_DURATION_MS, high))
            }
            if (activeLeftTrigger > 0) {
                builder.addVibrator(vibratorIds[2], VibrationEffect.createOneShot(RUMBLE_DURATION_MS, activeLeftTrigger))
            }
            if (activeRightTrigger > 0) {
                builder.addVibrator(vibratorIds[3], VibrationEffect.createOneShot(RUMBLE_DURATION_MS, activeRightTrigger))
            }
            vibratorManager.vibrate(builder.combine())
        }
    }

    override fun cancel(deviceId: Int) {
        runCatching {
            val device = InputDevice.getDevice(deviceId) ?: return
            val vibratorManager = device.vibratorManager
            if (vibratorManager.vibratorIds.isNotEmpty()) {
                vibratorManager.cancel()
            }
        }
    }
}

internal data class GamepadDescriptor(
    val deviceId: Int,
    val kind: StreamControllerKind = StreamControllerKind.UNKNOWN,
    val supportedButtons: Int = StreamGamepadMapping.BASE_BUTTON_FLAGS,
    val capabilities: StreamControllerCapabilities = StreamControllerCapabilities.ANALOG_TRIGGERS,
    val hasPhysicalOptions: Boolean = true,
    val hasPhysicalHome: Boolean = true
)

object AndroidToWindowsVkMapper {
    const val MODIFIER_SHIFT: Byte = NativeMoonlightClient.MODIFIER_SHIFT
    const val MODIFIER_CTRL: Byte = NativeMoonlightClient.MODIFIER_CTRL
    const val MODIFIER_ALT: Byte = NativeMoonlightClient.MODIFIER_ALT
    const val MODIFIER_META: Byte = NativeMoonlightClient.MODIFIER_META
    const val MODIFIER_EXTENDED: Byte = NativeMoonlightClient.MODIFIER_EXTENDED
    const val EXTENDED_KEY_BIT: Int = 0x8000

    private const val LINUX_SCAN_F13: Int = 183
    private const val LINUX_SCAN_F24: Int = 194

    fun mapKeyCode(androidKeyCode: Int, scanCode: Int = 0): Short? {
        val mapped = when (androidKeyCode) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 0x41 + (androidKeyCode - KeyEvent.KEYCODE_A)
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> 0x30 + (androidKeyCode - KeyEvent.KEYCODE_0)
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 0x70 + (androidKeyCode - KeyEvent.KEYCODE_F1)
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> 0x60 + (androidKeyCode - KeyEvent.KEYCODE_NUMPAD_0)
            KeyEvent.KEYCODE_ENTER -> 0x0D
            KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x0D
            KeyEvent.KEYCODE_ESCAPE -> 0x1B
            KeyEvent.KEYCODE_DEL -> 0x08
            KeyEvent.KEYCODE_FORWARD_DEL -> 0x2E
            KeyEvent.KEYCODE_TAB -> 0x09
            KeyEvent.KEYCODE_SPACE -> 0x20
            KeyEvent.KEYCODE_INSERT -> 0x2D
            KeyEvent.KEYCODE_MOVE_HOME -> 0x24
            KeyEvent.KEYCODE_MOVE_END -> 0x23
            KeyEvent.KEYCODE_PAGE_UP -> 0x21
            KeyEvent.KEYCODE_PAGE_DOWN -> 0x22
            KeyEvent.KEYCODE_DPAD_LEFT -> 0x25
            KeyEvent.KEYCODE_DPAD_UP -> 0x26
            KeyEvent.KEYCODE_DPAD_RIGHT -> 0x27
            KeyEvent.KEYCODE_DPAD_DOWN -> 0x28
            KeyEvent.KEYCODE_NUM_LOCK -> 0x90
            KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 0x6F
            KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 0x6A
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 0x6D
            KeyEvent.KEYCODE_NUMPAD_ADD -> 0x6B
            KeyEvent.KEYCODE_NUMPAD_DOT -> 0x6E
            KeyEvent.KEYCODE_NUMPAD_COMMA -> 0x6C
            KeyEvent.KEYCODE_NUMPAD_EQUALS -> 0xBB
            KeyEvent.KEYCODE_CAPS_LOCK -> 0x14
            KeyEvent.KEYCODE_SCROLL_LOCK -> 0x91
            KeyEvent.KEYCODE_SYSRQ -> 0x2A
            KeyEvent.KEYCODE_BREAK -> 0x13
            KeyEvent.KEYCODE_CLEAR -> 0x0C
            KeyEvent.KEYCODE_SHIFT_LEFT -> 0xA0
            KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xA1
            KeyEvent.KEYCODE_CTRL_LEFT -> 0xA2
            KeyEvent.KEYCODE_CTRL_RIGHT -> 0xA3
            KeyEvent.KEYCODE_ALT_LEFT -> 0xA4
            KeyEvent.KEYCODE_ALT_RIGHT -> 0xA5
            KeyEvent.KEYCODE_META_LEFT -> 0x5B
            KeyEvent.KEYCODE_META_RIGHT -> 0x5C
            KeyEvent.KEYCODE_MENU -> 0x5D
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
            else -> if (scanCode in LINUX_SCAN_F13..LINUX_SCAN_F24) {
                0x7C + (scanCode - LINUX_SCAN_F13)
            } else {
                null
            }
        }
        return mapped?.toShort()
    }

    fun isExtendedKey(androidKeyCode: Int): Boolean {
        return when (androidKeyCode) {
            KeyEvent.KEYCODE_INSERT,
            KeyEvent.KEYCODE_FORWARD_DEL,
            KeyEvent.KEYCODE_MOVE_HOME,
            KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_NUMPAD_DIVIDE,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_META_LEFT,
            KeyEvent.KEYCODE_META_RIGHT,
            KeyEvent.KEYCODE_SYSRQ,
            KeyEvent.KEYCODE_MENU -> true
            else -> false
        }
    }

    fun wireKeyCode(vk: Short): Short = (EXTENDED_KEY_BIT or (vk.toInt() and 0xFFFF)).toShort()

    fun modifiersFromMetaState(metaState: Int): Byte {
        var mod = 0
        if ((metaState and KeyEvent.META_SHIFT_ON) != 0) mod = mod or MODIFIER_SHIFT.toInt()
        if ((metaState and KeyEvent.META_CTRL_ON) != 0) mod = mod or MODIFIER_CTRL.toInt()
        if ((metaState and KeyEvent.META_ALT_ON) != 0) mod = mod or MODIFIER_ALT.toInt()
        if ((metaState and KeyEvent.META_META_ON) != 0) mod = mod or MODIFIER_META.toInt()
        return mod.toByte()
    }

    fun modifiersForEvent(androidKeyCode: Int, metaState: Int): Byte {
        var mod = modifiersFromMetaState(metaState).toInt()
        if (isExtendedKey(androidKeyCode)) {
            mod = mod or MODIFIER_EXTENDED.toInt()
        }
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
    const val A_FLAG: Int = StreamGamepadMapping.A_FLAG
    const val B_FLAG: Int = StreamGamepadMapping.B_FLAG
    const val X_FLAG: Int = StreamGamepadMapping.X_FLAG
    const val Y_FLAG: Int = StreamGamepadMapping.Y_FLAG
    const val UP_FLAG: Int = StreamGamepadMapping.DPAD_UP_FLAG
    const val DOWN_FLAG: Int = StreamGamepadMapping.DPAD_DOWN_FLAG
    const val LEFT_FLAG: Int = StreamGamepadMapping.DPAD_LEFT_FLAG
    const val RIGHT_FLAG: Int = StreamGamepadMapping.DPAD_RIGHT_FLAG
    const val PLAY_FLAG: Int = StreamGamepadMapping.MENU_FLAG
    const val BACK_FLAG: Int = StreamGamepadMapping.OPTIONS_FLAG
    const val LS_CLK_FLAG: Int = StreamGamepadMapping.LEFT_THUMBSTICK_BUTTON_FLAG
    const val RS_CLK_FLAG: Int = StreamGamepadMapping.RIGHT_THUMBSTICK_BUTTON_FLAG
    const val LB_FLAG: Int = StreamGamepadMapping.LEFT_SHOULDER_FLAG
    const val RB_FLAG: Int = StreamGamepadMapping.RIGHT_SHOULDER_FLAG
    const val SPECIAL_FLAG: Int = StreamGamepadMapping.SPECIAL_FLAG
    const val PADDLE_1_FLAG: Int = StreamGamepadMapping.PADDLE_1_FLAG
    const val PADDLE_2_FLAG: Int = StreamGamepadMapping.PADDLE_2_FLAG
    const val PADDLE_3_FLAG: Int = StreamGamepadMapping.PADDLE_3_FLAG
    const val PADDLE_4_FLAG: Int = StreamGamepadMapping.PADDLE_4_FLAG
    const val TOUCHPAD_FLAG: Int = StreamGamepadMapping.TOUCHPAD_FLAG
    const val MISC_FLAG: Int = StreamGamepadMapping.MISC_FLAG

    fun buttonForKeyCode(keyCode: Int): StreamGamepadButton? {
        return when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> StreamGamepadButton.A
            KeyEvent.KEYCODE_BUTTON_B -> StreamGamepadButton.B
            KeyEvent.KEYCODE_BUTTON_X -> StreamGamepadButton.X
            KeyEvent.KEYCODE_BUTTON_Y -> StreamGamepadButton.Y
            KeyEvent.KEYCODE_DPAD_UP -> StreamGamepadButton.DPAD_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> StreamGamepadButton.DPAD_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> StreamGamepadButton.DPAD_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> StreamGamepadButton.DPAD_RIGHT
            KeyEvent.KEYCODE_BUTTON_L1 -> StreamGamepadButton.LEFT_SHOULDER
            KeyEvent.KEYCODE_BUTTON_R1 -> StreamGamepadButton.RIGHT_SHOULDER
            KeyEvent.KEYCODE_BUTTON_THUMBL -> StreamGamepadButton.LEFT_THUMBSTICK_BUTTON
            KeyEvent.KEYCODE_BUTTON_THUMBR -> StreamGamepadButton.RIGHT_THUMBSTICK_BUTTON
            KeyEvent.KEYCODE_BUTTON_START -> StreamGamepadButton.MENU
            KeyEvent.KEYCODE_BUTTON_SELECT -> StreamGamepadButton.OPTIONS
            KeyEvent.KEYCODE_BUTTON_MODE -> StreamGamepadButton.SPECIAL
            KeyEvent.KEYCODE_BUTTON_13 -> StreamGamepadButton.PADDLE_1
            KeyEvent.KEYCODE_BUTTON_14 -> StreamGamepadButton.PADDLE_2
            KeyEvent.KEYCODE_BUTTON_15 -> StreamGamepadButton.PADDLE_3
            KeyEvent.KEYCODE_BUTTON_16 -> StreamGamepadButton.PADDLE_4
            KeyEvent.KEYCODE_MEDIA_RECORD, KeyEvent.KEYCODE_BUTTON_C -> StreamGamepadButton.SHARE
            KeyEvent.KEYCODE_BUTTON_1, KeyEvent.KEYCODE_BUTTON_Z -> StreamGamepadButton.TOUCHPAD
            else -> null
        }
    }

    fun flagForKeyCode(keyCode: Int, swapFaceButtons: Boolean = false): Int {
        val button = buttonForKeyCode(keyCode) ?: return 0
        return StreamGamepadMapping.buttonFlags(setOf(button), swapABXYButtons = swapFaceButtons)
    }

    fun normalizeStick(axisValue: Float, deadzone: Float = 0f): Short {
        if (deadzone > 0f && abs(axisValue) < deadzone) return 0
        return StreamGamepadMapping.axisValue(axisValue.coerceIn(-1f, 1f))
    }

    fun normalizeTrigger(axisValue: Float): Byte {
        return StreamGamepadMapping.triggerByte(axisValue.coerceIn(0f, 1f)).toByte()
    }
}

class StreamInputController internal constructor(
    private val context: Context?,
    private val onPointerCaptureChanged: (Boolean) -> Unit,
    private val onSummonControlsDuringCapture: () -> Unit,
    private val sender: MoonlightInputSender,
    private val hapticsSink: GamepadHapticsSink
) {
    constructor(
        context: Context? = null,
        onPointerCaptureChanged: (Boolean) -> Unit = {},
        onSummonControlsDuringCapture: () -> Unit = {}
    ) : this(
        context = context,
        onPointerCaptureChanged = onPointerCaptureChanged,
        onSummonControlsDuringCapture = onSummonControlsDuringCapture,
        sender = RealMoonlightInputSender,
        hapticsSink = AndroidGamepadHapticsSink
    )

    private data class GamepadSlotState(
        val slotIndex: Int,
        val deviceId: Int,
        var kind: StreamControllerKind,
        var supportedButtons: Int,
        var capabilities: StreamControllerCapabilities,
        var hasPhysicalOptions: Boolean,
        var hasPhysicalHome: Boolean,
        val pressedButtons: MutableSet<StreamGamepadButton> = LinkedHashSet(),
        val hatButtons: MutableSet<StreamGamepadButton> = LinkedHashSet(),
        var analogLeftTrigger: Float = 0f,
        var analogRightTrigger: Float = 0f,
        var digitalLeftTriggerPressed: Boolean = false,
        var digitalRightTriggerPressed: Boolean = false,
        var leftStickX: Short = 0,
        var leftStickY: Short = 0,
        var rightStickX: Short = 0,
        var rightStickY: Short = 0,
        var arrivalSent: Boolean = false,
        var lowMotorAmp: Int = 0,
        var highMotorAmp: Int = 0,
        var leftTriggerMotorAmp: Int = 0,
        var rightTriggerMotorAmp: Int = 0
    )

    private data class GamepadWireSnapshot(
        val slotIndex: Short,
        val activeMask: Short,
        val buttonFlags: Int,
        val leftTrigger: Byte,
        val rightTrigger: Byte,
        val leftStickX: Short,
        val leftStickY: Short,
        val rightStickX: Short,
        val rightStickY: Short
    )

    private data class ArrivalWireSnapshot(
        val slotIndex: Byte,
        val activeMask: Short,
        val kind: Byte,
        val supportedButtons: Int,
        val capabilities: Short
    )

    private val stateLock = Any()
    private val pressedKeys = LinkedHashSet<Pair<Short, Byte>>()
    private val pressedMouseButtons = LinkedHashSet<Int>()
    private val mouseMotion = StreamMouseMotion()
    private val absoluteCursor = StreamAbsoluteCursor()
    private val verticalScroll = StreamHighResScrollAccumulator()
    private val horizontalScroll = StreamHighResScrollAccumulator()
    private val deviceIdToSlot = HashMap<Int, Int>()
    private val slots = arrayOfNulls<GamepadSlotState>(MAX_GAMEPADS)

    @Volatile
    private var absoluteMouseMode: Boolean = false

    @Volatile
    private var swapFaceButtons: Boolean = false

    @Volatile
    private var streamReferenceWidth: Int = DEFAULT_REFERENCE_WIDTH

    @Volatile
    private var streamReferenceHeight: Int = DEFAULT_REFERENCE_HEIGHT

    @Volatile
    private var pointerCaptured: Boolean = false

    private var capturedViewRef: WeakReference<View>? = null
    private var lastPointerX: Float? = null
    private var lastPointerY: Float? = null
    private var lastMouseButtonsState: Int = 0

    fun updateInputOptions(absoluteMouseMode: Boolean, swapFaceButtons: Boolean) {
        val snapshotsToFlush = ArrayList<GamepadWireSnapshot>()
        val viewToReleaseCapture: View?
        synchronized(stateLock) {
            val modeChanged = this.absoluteMouseMode != absoluteMouseMode
            val swapChanged = this.swapFaceButtons != swapFaceButtons
            this.absoluteMouseMode = absoluteMouseMode
            this.swapFaceButtons = swapFaceButtons
            viewToReleaseCapture = if (modeChanged && absoluteMouseMode && pointerCaptured) {
                capturedViewRef?.get()
            } else {
                null
            }
            if (modeChanged) {
                mouseMotion.reset()
                absoluteCursor.reset()
                lastPointerX = null
                lastPointerY = null
            }
            if (swapChanged) {
                val mask = computeActiveMaskLocked()
                for (slot in slots) {
                    if (slot != null && (slot.pressedButtons.isNotEmpty() || slot.hatButtons.isNotEmpty())) {
                        snapshotsToFlush.add(buildWireSnapshotLocked(slot, mask))
                    }
                }
            }
        }
        viewToReleaseCapture?.let { releasePointerCapture(it) }
        for (snapshot in snapshotsToFlush) {
            sendGamepadSnapshot(snapshot)
        }
    }

    fun updateStreamReferenceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(stateLock) {
            streamReferenceWidth = width
            streamReferenceHeight = height
        }
    }

    fun activeGamepadMask(): Int = synchronized(stateLock) { computeActiveMaskLocked() }

    fun requestPointerCapture(view: View) {
        runCatching {
            view.requestFocus()
            view.requestPointerCapture()
            synchronized(stateLock) {
                capturedViewRef = WeakReference(view)
                lastPointerX = null
                lastPointerY = null
            }
            pointerCaptured = true
            onPointerCaptureChanged(true)
        }
    }

    fun releasePointerCapture(view: View) {
        runCatching {
            view.releasePointerCapture()
        }
        synchronized(stateLock) {
            if (capturedViewRef?.get() === view) {
                capturedViewRef = null
            }
            lastPointerX = null
            lastPointerY = null
        }
        if (pointerCaptured) {
            pointerCaptured = false
            onPointerCaptureChanged(false)
        }
    }

    internal fun onPointerCaptureStateChanged(hasCapture: Boolean) {
        synchronized(stateLock) {
            lastPointerX = null
            lastPointerY = null
            if (!hasCapture) {
                capturedViewRef = null
            }
        }
        if (pointerCaptured != hasCapture) {
            pointerCaptured = hasCapture
            onPointerCaptureChanged(hasCapture)
        }
    }

    internal fun hasPressedInputsOrCapture(): Boolean = synchronized(stateLock) {
        if (pointerCaptured || pressedKeys.isNotEmpty() || pressedMouseButtons.isNotEmpty()) {
            return@synchronized true
        }
        slots.any { slot ->
            slot != null && (
                slot.pressedButtons.isNotEmpty() ||
                    slot.hatButtons.isNotEmpty() ||
                    slot.analogLeftTrigger > 0f ||
                    slot.analogRightTrigger > 0f ||
                    slot.digitalLeftTriggerPressed ||
                    slot.digitalRightTriggerPressed ||
                    slot.leftStickX.toInt() != 0 ||
                    slot.leftStickY.toInt() != 0 ||
                    slot.rightStickX.toInt() != 0 ||
                    slot.rightStickY.toInt() != 0
                )
        }
    }

    fun releaseAllPressedInputs() {
        val keysToRelease: List<Pair<Short, Byte>>
        val buttonsToRelease: List<Int>
        val gamepadsToZero: List<Pair<Int, GamepadWireSnapshot>>
        synchronized(stateLock) {
            keysToRelease = pressedKeys.toList()
            pressedKeys.clear()
            buttonsToRelease = pressedMouseButtons.toList()
            pressedMouseButtons.clear()
            lastMouseButtonsState = 0
            lastPointerX = null
            lastPointerY = null
            mouseMotion.reset()
            verticalScroll.reset()
            horizontalScroll.reset()

            val mask = computeActiveMaskLocked()
            val list = ArrayList<Pair<Int, GamepadWireSnapshot>>()
            for (slot in slots) {
                if (slot != null) {
                    slot.pressedButtons.clear()
                    slot.hatButtons.clear()
                    slot.analogLeftTrigger = 0f
                    slot.analogRightTrigger = 0f
                    slot.digitalLeftTriggerPressed = false
                    slot.digitalRightTriggerPressed = false
                    slot.leftStickX = 0
                    slot.leftStickY = 0
                    slot.rightStickX = 0
                    slot.rightStickY = 0
                    slot.lowMotorAmp = 0
                    slot.highMotorAmp = 0
                    slot.leftTriggerMotorAmp = 0
                    slot.rightTriggerMotorAmp = 0
                    list.add(
                        slot.deviceId to GamepadWireSnapshot(
                            slotIndex = slot.slotIndex.toShort(),
                            activeMask = mask.toShort(),
                            buttonFlags = 0,
                            leftTrigger = 0,
                            rightTrigger = 0,
                            leftStickX = 0,
                            leftStickY = 0,
                            rightStickX = 0,
                            rightStickY = 0
                        )
                    )
                }
            }
            gamepadsToZero = list
        }

        for ((wireKeyCode, modifiers) in keysToRelease) {
            sender.sendKeyboardEvent(wireKeyCode, NativeMoonlightClient.KEY_ACTION_UP, modifiers)
        }
        for (button in buttonsToRelease) {
            sender.sendMouseButton(NativeMoonlightClient.BUTTON_ACTION_RELEASE, button)
        }
        for ((deviceId, snapshot) in gamepadsToZero) {
            hapticsSink.cancel(deviceId)
            sendGamepadSnapshot(snapshot)
        }
    }

    fun handleKeyEvent(event: KeyEvent, hostView: View? = null): Boolean {
        return dispatchKeyInput(
            action = event.action,
            keyCode = event.keyCode,
            scanCode = event.scanCode,
            metaState = event.metaState,
            repeatCount = event.repeatCount,
            source = event.source,
            deviceId = event.deviceId,
            onReleasePointerCapture = { hostView?.let { releasePointerCapture(it) } }
        )
    }

    internal fun dispatchKeyInput(
        action: Int,
        keyCode: Int,
        scanCode: Int = 0,
        metaState: Int = 0,
        repeatCount: Int = 0,
        source: Int = InputDevice.SOURCE_KEYBOARD,
        deviceId: Int = 0,
        onReleasePointerCapture: () -> Unit = {}
    ): Boolean {
        if (action == KeyEvent.ACTION_MULTIPLE) return false
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false
        val isDown = action == KeyEvent.ACTION_DOWN

        val isGamepad = (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (isGamepad) {
            if (isDown && repeatCount > 0) return true
            if (keyCode == KeyEvent.KEYCODE_BUTTON_L2 || keyCode == KeyEvent.KEYCODE_BUTTON_R2) {
                return handleGamepadDigitalTrigger(deviceId, isLeft = keyCode == KeyEvent.KEYCODE_BUTTON_L2, pressed = isDown)
            }
            val gpButton = GamepadFlagMapper.buttonForKeyCode(keyCode)
            if (gpButton != null) {
                return handleGamepadButton(deviceId, gpButton, isDown)
            }
        }

        if (AndroidToWindowsVkMapper.isControlsSummonShortcut(keyCode, metaState)) {
            if (isDown && repeatCount == 0) {
                onReleasePointerCapture()
                releaseAllPressedInputs()
                onSummonControlsDuringCapture()
            }
            return true
        }

        val vk = AndroidToWindowsVkMapper.mapKeyCode(keyCode, scanCode) ?: return false
        val wireKeyCode = AndroidToWindowsVkMapper.wireKeyCode(vk)
        val mods = AndroidToWindowsVkMapper.modifiersForEvent(keyCode, metaState)

        synchronized(stateLock) {
            if (isDown) {
                if (repeatCount > 0 && pressedKeys.any { it.first == wireKeyCode }) {
                    return true
                }
                pressedKeys.removeAll { it.first == wireKeyCode }
                pressedKeys.add(wireKeyCode to mods)
            } else {
                pressedKeys.removeAll { it.first == wireKeyCode }
            }
        }

        val keyAction = if (isDown) NativeMoonlightClient.KEY_ACTION_DOWN else NativeMoonlightClient.KEY_ACTION_UP
        sender.sendKeyboardEvent(wireKeyCode, keyAction, mods)
        return true
    }

    fun handleCapturedPointerEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                var dx = event.x
                var dy = event.y
                if (dx == 0f && dy == 0f) {
                    dx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                    dy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                }
                dispatchRelativePointerMove(dx, dy)
                syncMouseButtonState(event.buttonState)
            }
            MotionEvent.ACTION_DOWN -> {
                syncMouseButtonState(event.buttonState)
            }
            MotionEvent.ACTION_UP -> {
                syncMouseButtonState(event.buttonState)
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                dispatchMouseButton(event.actionButton, pressed = true)
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                dispatchMouseButton(event.actionButton, pressed = false)
            }
            MotionEvent.ACTION_SCROLL -> {
                dispatchHighResScroll(
                    verticalAxis = event.getAxisValue(MotionEvent.AXIS_VSCROLL),
                    horizontalAxis = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                )
            }
        }
        return true
    }

    fun handleGenericMotionEvent(event: MotionEvent, hostView: View? = null): Boolean {
        val isJoystick = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        if (isJoystick && event.actionMasked == MotionEvent.ACTION_MOVE) {
            return handleJoystickMotionEvent(event)
        }

        val isPointer = (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (event.source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE ||
            (event.source and InputDevice.SOURCE_CLASS_POINTER) == InputDevice.SOURCE_CLASS_POINTER
        if (!isPointer) return false

        return when (event.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                dispatchHighResScroll(
                    verticalAxis = event.getAxisValue(MotionEvent.AXIS_VSCROLL),
                    horizontalAxis = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                )
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (absoluteMouseMode) {
                    dispatchAbsolutePointerPosition(
                        viewX = event.x,
                        viewY = event.y,
                        viewWidth = hostView?.width ?: 0,
                        viewHeight = hostView?.height ?: 0
                    )
                } else {
                    val relX = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                    val relY = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                    if (relX != 0f || relY != 0f) {
                        synchronized(stateLock) {
                            lastPointerX = event.x
                            lastPointerY = event.y
                        }
                        dispatchRelativePointerMove(relX, relY)
                    } else {
                        dispatchPointerDelta(event.x, event.y)
                    }
                }
                true
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                dispatchMouseButton(event.actionButton, pressed = true)
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                dispatchMouseButton(event.actionButton, pressed = false)
            }
            else -> false
        }
    }

    fun handleTouchEvent(event: MotionEvent, hostView: View? = null): Boolean {
        val isMouse = (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (event.pointerCount > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)

        if (!isMouse) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!absoluteMouseMode && !pointerCaptured && hostView != null) {
                        requestPointerCapture(hostView)
                    } else if (absoluteMouseMode) {
                        dispatchAbsolutePointerPosition(
                            viewX = event.x,
                            viewY = event.y,
                            viewWidth = hostView?.width ?: 0,
                            viewHeight = hostView?.height ?: 0
                        )
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (absoluteMouseMode) {
                        dispatchAbsolutePointerPosition(
                            viewX = event.x,
                            viewY = event.y,
                            viewWidth = hostView?.width ?: 0,
                            viewHeight = hostView?.height ?: 0
                        )
                    }
                }
            }
            return false
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!absoluteMouseMode && !pointerCaptured && hostView != null) {
                    requestPointerCapture(hostView)
                }
                if (absoluteMouseMode) {
                    dispatchAbsolutePointerPosition(
                        viewX = event.x,
                        viewY = event.y,
                        viewWidth = hostView?.width ?: 0,
                        viewHeight = hostView?.height ?: 0
                    )
                } else {
                    synchronized(stateLock) {
                        lastPointerX = event.x
                        lastPointerY = event.y
                    }
                }
                syncMouseButtonState(event.buttonState)
            }
            MotionEvent.ACTION_MOVE -> {
                if (absoluteMouseMode) {
                    dispatchAbsolutePointerPosition(
                        viewX = event.x,
                        viewY = event.y,
                        viewWidth = hostView?.width ?: 0,
                        viewHeight = hostView?.height ?: 0
                    )
                } else if (!pointerCaptured) {
                    dispatchPointerDelta(event.x, event.y)
                }
                syncMouseButtonState(event.buttonState)
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                if (!absoluteMouseMode && !pointerCaptured && hostView != null) {
                    requestPointerCapture(hostView)
                }
                if (absoluteMouseMode) {
                    dispatchAbsolutePointerPosition(
                        viewX = event.x,
                        viewY = event.y,
                        viewWidth = hostView?.width ?: 0,
                        viewHeight = hostView?.height ?: 0
                    )
                }
                dispatchMouseButton(event.actionButton, pressed = true)
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                dispatchMouseButton(event.actionButton, pressed = false)
            }
            MotionEvent.ACTION_UP -> {
                syncMouseButtonState(event.buttonState)
            }
            MotionEvent.ACTION_CANCEL -> {
                synchronized(stateLock) {
                    lastPointerX = null
                    lastPointerY = null
                }
                syncMouseButtonState(0)
            }
        }
        return true
    }

    internal fun dispatchRelativePointerMove(dx: Float, dy: Float) {
        if (absoluteMouseMode) {
            val posAndRef = synchronized(stateLock) {
                val refW = streamReferenceWidth
                val refH = streamReferenceHeight
                val pos = absoluteCursor.position(dx, dy, refW, refH)
                if (pos != null) Triple(pos, refW, refH) else null
            }
            if (posAndRef != null) {
                sendNormalizedMousePosition(posAndRef.first, posAndRef.second, posAndRef.third)
            }
            return
        }

        val delta = synchronized(stateLock) {
            mouseMotion.screenDelta(rawX = dx, rawY = -dy)
        }
        if (delta.x != 0 || delta.y != 0) {
            sender.sendMouseMove(
                delta.x.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                delta.y.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            )
        }
    }

    internal fun dispatchAbsolutePointerPosition(
        viewX: Float,
        viewY: Float,
        viewWidth: Int,
        viewHeight: Int
    ): Boolean {
        val posAndRef = synchronized(stateLock) {
            val pos = absoluteCursor.positionFromView(viewX, viewY, viewWidth, viewHeight) ?: return@synchronized null
            Triple(pos, streamReferenceWidth, streamReferenceHeight)
        } ?: return false
        sendNormalizedMousePosition(posAndRef.first, posAndRef.second, posAndRef.third)
        return true
    }

    internal fun dispatchMouseButton(actionButton: Int, pressed: Boolean): Boolean {
        val button = mapMouseButton(actionButton)
        if (button == 0) return false
        val shouldSend = synchronized(stateLock) {
            if (pressed) {
                lastMouseButtonsState = lastMouseButtonsState or actionButton
                pressedMouseButtons.add(button)
            } else {
                lastMouseButtonsState = lastMouseButtonsState and actionButton.inv()
                pressedMouseButtons.remove(button)
            }
        }
        if (shouldSend) {
            val action = if (pressed) {
                NativeMoonlightClient.BUTTON_ACTION_PRESS
            } else {
                NativeMoonlightClient.BUTTON_ACTION_RELEASE
            }
            sender.sendMouseButton(action, button)
        }
        return true
    }

    internal fun dispatchHighResScroll(verticalAxis: Float, horizontalAxis: Float) {
        val vUnits: Int
        val hUnits: Int
        synchronized(stateLock) {
            vUnits = if (verticalAxis != 0f) verticalScroll.units(verticalAxis) else 0
            hUnits = if (horizontalAxis != 0f) horizontalScroll.units(horizontalAxis) else 0
        }
        if (vUnits != 0) {
            sender.sendHighResScroll(vUnits.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        if (hUnits != 0) {
            sender.sendHighResHScroll(hUnits.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
    }

    fun handleJoystickMotionEvent(event: MotionEvent): Boolean {
        dispatchGamepadMotion(
            deviceId = event.deviceId,
            leftX = event.getAxisValue(MotionEvent.AXIS_X),
            leftY = event.getAxisValue(MotionEvent.AXIS_Y),
            rightX = event.getAxisValue(MotionEvent.AXIS_Z),
            rightY = event.getAxisValue(MotionEvent.AXIS_RZ),
            leftTrigger = event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            brake = event.getAxisValue(MotionEvent.AXIS_BRAKE),
            rightTrigger = event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            gas = event.getAxisValue(MotionEvent.AXIS_GAS),
            hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X),
            hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        )
        return true
    }

    internal fun dispatchGamepadMotion(
        deviceId: Int,
        leftX: Float,
        leftY: Float,
        rightX: Float,
        rightY: Float,
        leftTrigger: Float,
        brake: Float,
        rightTrigger: Float,
        gas: Float,
        hatX: Float,
        hatY: Float
    ) {
        val (arrival, snapshot) = synchronized(stateLock) {
            val slot = ensureSlotLocked(deviceId) ?: return
            slot.leftStickX = GamepadFlagMapper.normalizeStick(leftX)
            slot.leftStickY = GamepadFlagMapper.normalizeStick(-leftY)
            slot.rightStickX = GamepadFlagMapper.normalizeStick(rightX)
            slot.rightStickY = GamepadFlagMapper.normalizeStick(-rightY)
            slot.analogLeftTrigger = maxOf(leftTrigger, brake).coerceIn(0f, 1f)
            slot.analogRightTrigger = maxOf(rightTrigger, gas).coerceIn(0f, 1f)
            slot.hatButtons.clear()
            if (hatX < -HAT_THRESHOLD) slot.hatButtons.add(StreamGamepadButton.DPAD_LEFT)
            if (hatX > HAT_THRESHOLD) slot.hatButtons.add(StreamGamepadButton.DPAD_RIGHT)
            if (hatY < -HAT_THRESHOLD) slot.hatButtons.add(StreamGamepadButton.DPAD_UP)
            if (hatY > HAT_THRESHOLD) slot.hatButtons.add(StreamGamepadButton.DPAD_DOWN)
            val mask = computeActiveMaskLocked()
            val pendingArrival = if (!slot.arrivalSent) buildArrivalSnapshotLocked(slot, mask) else null
            pendingArrival to buildWireSnapshotLocked(slot, mask)
        }
        if (arrival != null) {
            sendArrivalAndMark(arrival, deviceId)
        }
        sendGamepadSnapshot(snapshot)
    }

    fun syncConnectedGamepads(inputManager: InputManager?) {
        val connectedIds = runCatching {
            inputManager?.inputDeviceIds ?: InputDevice.getDeviceIds()
        }.getOrDefault(IntArray(0))

        val connectedSet = HashSet<Int>(connectedIds.size)
        for (deviceId in connectedIds) {
            val device = runCatching {
                inputManager?.getInputDevice(deviceId) ?: InputDevice.getDevice(deviceId)
            }.getOrNull() ?: continue
            if (isPhysicalGamepad(device)) {
                connectedSet.add(deviceId)
                registerGamepad(inspectInputDevice(device))
            }
        }

        val staleIds = synchronized(stateLock) {
            deviceIdToSlot.keys.filter { it !in connectedSet }
        }
        for (staleId in staleIds) {
            unregisterGamepad(staleId)
        }
    }

    fun onInputDeviceAdded(deviceId: Int, inputManager: InputManager?) {
        val device = runCatching {
            inputManager?.getInputDevice(deviceId) ?: InputDevice.getDevice(deviceId)
        }.getOrNull() ?: return
        if (isPhysicalGamepad(device)) {
            registerGamepad(inspectInputDevice(device))
        }
    }

    fun onInputDeviceRemoved(deviceId: Int) {
        unregisterGamepad(deviceId)
    }

    internal fun registerGamepad(descriptor: GamepadDescriptor): Int {
        val (slotIndex, arrival) = synchronized(stateLock) {
            val existingSlot = deviceIdToSlot[descriptor.deviceId]
            val slot = if (existingSlot != null) {
                slots[existingSlot]?.apply {
                    kind = descriptor.kind
                    supportedButtons = descriptor.supportedButtons
                    capabilities = descriptor.capabilities
                    hasPhysicalOptions = descriptor.hasPhysicalOptions
                    hasPhysicalHome = descriptor.hasPhysicalHome
                }
            } else {
                val freeSlot = slots.indexOfFirst { it == null }
                if (freeSlot < 0) {
                    null
                } else {
                    val created = GamepadSlotState(
                        slotIndex = freeSlot,
                        deviceId = descriptor.deviceId,
                        kind = descriptor.kind,
                        supportedButtons = descriptor.supportedButtons,
                        capabilities = descriptor.capabilities,
                        hasPhysicalOptions = descriptor.hasPhysicalOptions,
                        hasPhysicalHome = descriptor.hasPhysicalHome
                    )
                    slots[freeSlot] = created
                    deviceIdToSlot[descriptor.deviceId] = freeSlot
                    created
                }
            } ?: return -1

            val mask = computeActiveMaskLocked()
            val arrivalSnapshot = if (!slot.arrivalSent) buildArrivalSnapshotLocked(slot, mask) else null
            slot.slotIndex to arrivalSnapshot
        }

        if (arrival != null) {
            sendArrivalAndMark(arrival, descriptor.deviceId)
        }
        return slotIndex
    }

    internal fun unregisterGamepad(deviceId: Int) {
        val removalSnapshot = synchronized(stateLock) {
            val slotIndex = deviceIdToSlot.remove(deviceId) ?: return
            slots[slotIndex] = null
            val mask = computeActiveMaskLocked()
            GamepadWireSnapshot(
                slotIndex = slotIndex.toShort(),
                activeMask = mask.toShort(),
                buttonFlags = 0,
                leftTrigger = 0,
                rightTrigger = 0,
                leftStickX = 0,
                leftStickY = 0,
                rightStickX = 0,
                rightStickY = 0
            )
        }
        hapticsSink.cancel(deviceId)
        sendGamepadSnapshot(removalSnapshot)
    }

    fun applyRumble(lowFreqMotor: Int, highFreqMotor: Int) {
        applyRumble(controllerNumber = 0, lowFreqMotor = lowFreqMotor, highFreqMotor = highFreqMotor)
    }

    fun applyRumble(controllerNumber: Int, lowFreqMotor: Int, highFreqMotor: Int) {
        val target = synchronized(stateLock) {
            val slot = slots.getOrNull(controllerNumber) ?: return
            slot.lowMotorAmp = scaleRumbleAmplitude(lowFreqMotor)
            slot.highMotorAmp = scaleRumbleAmplitude(highFreqMotor)
            MotorCommand(
                deviceId = slot.deviceId,
                low = slot.lowMotorAmp,
                high = slot.highMotorAmp,
                leftTrigger = slot.leftTriggerMotorAmp,
                rightTrigger = slot.rightTriggerMotorAmp
            )
        }
        dispatchMotorCommand(target)
    }

    fun applyTriggerRumble(controllerNumber: Int, leftTriggerMotor: Int, rightTriggerMotor: Int) {
        val target = synchronized(stateLock) {
            val slot = slots.getOrNull(controllerNumber) ?: return
            slot.leftTriggerMotorAmp = scaleRumbleAmplitude(leftTriggerMotor)
            slot.rightTriggerMotorAmp = scaleRumbleAmplitude(rightTriggerMotor)
            MotorCommand(
                deviceId = slot.deviceId,
                low = slot.lowMotorAmp,
                high = slot.highMotorAmp,
                leftTrigger = slot.leftTriggerMotorAmp,
                rightTrigger = slot.rightTriggerMotorAmp
            )
        }
        dispatchMotorCommand(target)
    }

    private data class MotorCommand(
        val deviceId: Int,
        val low: Int,
        val high: Int,
        val leftTrigger: Int,
        val rightTrigger: Int
    )

    private fun dispatchMotorCommand(command: MotorCommand) {
        if (command.low == 0 && command.high == 0 && command.leftTrigger == 0 && command.rightTrigger == 0) {
            hapticsSink.cancel(command.deviceId)
        } else {
            hapticsSink.applyMotors(
                deviceId = command.deviceId,
                lowFreqAmplitude = command.low,
                highFreqAmplitude = command.high,
                leftTriggerAmplitude = command.leftTrigger,
                rightTriggerAmplitude = command.rightTrigger
            )
        }
    }

    private fun handleGamepadButton(deviceId: Int, button: StreamGamepadButton, pressed: Boolean): Boolean {
        val (arrival, snapshot) = synchronized(stateLock) {
            val slot = ensureSlotLocked(deviceId) ?: return false
            if (pressed) {
                slot.pressedButtons.add(button)
            } else {
                slot.pressedButtons.remove(button)
            }
            val mask = computeActiveMaskLocked()
            val pendingArrival = if (!slot.arrivalSent) buildArrivalSnapshotLocked(slot, mask) else null
            pendingArrival to buildWireSnapshotLocked(slot, mask)
        }
        if (arrival != null) {
            sendArrivalAndMark(arrival, deviceId)
        }
        sendGamepadSnapshot(snapshot)
        return true
    }

    private fun handleGamepadDigitalTrigger(deviceId: Int, isLeft: Boolean, pressed: Boolean): Boolean {
        val (arrival, snapshot) = synchronized(stateLock) {
            val slot = ensureSlotLocked(deviceId) ?: return false
            if (isLeft) {
                slot.digitalLeftTriggerPressed = pressed
            } else {
                slot.digitalRightTriggerPressed = pressed
            }
            val mask = computeActiveMaskLocked()
            val pendingArrival = if (!slot.arrivalSent) buildArrivalSnapshotLocked(slot, mask) else null
            pendingArrival to buildWireSnapshotLocked(slot, mask)
        }
        if (arrival != null) {
            sendArrivalAndMark(arrival, deviceId)
        }
        sendGamepadSnapshot(snapshot)
        return true
    }

    private fun ensureSlotLocked(deviceId: Int): GamepadSlotState? {
        val existingIndex = deviceIdToSlot[deviceId]
        if (existingIndex != null) {
            return slots[existingIndex]
        }
        val freeSlot = slots.indexOfFirst { it == null }
        if (freeSlot < 0) return null
        val created = GamepadSlotState(
            slotIndex = freeSlot,
            deviceId = deviceId,
            kind = StreamControllerKind.UNKNOWN,
            supportedButtons = StreamGamepadMapping.BASE_BUTTON_FLAGS,
            capabilities = StreamControllerCapabilities.ANALOG_TRIGGERS,
            hasPhysicalOptions = true,
            hasPhysicalHome = true
        )
        slots[freeSlot] = created
        deviceIdToSlot[deviceId] = freeSlot
        return created
    }

    private fun computeActiveMaskLocked(): Int {
        var mask = 0
        for (index in slots.indices) {
            if (slots[index] != null) {
                mask = mask or (1 shl index)
            }
        }
        return mask
    }

    private fun buildArrivalSnapshotLocked(slot: GamepadSlotState, activeMask: Int): ArrivalWireSnapshot {
        return ArrivalWireSnapshot(
            slotIndex = slot.slotIndex.toByte(),
            activeMask = activeMask.toShort(),
            kind = slot.kind.rawValue.toByte(),
            supportedButtons = slot.supportedButtons,
            capabilities = slot.capabilities.rawValue.toShort()
        )
    }

    private fun buildWireSnapshotLocked(slot: GamepadSlotState, activeMask: Int): GamepadWireSnapshot {
        val combinedInput = HashSet<StreamGamepadButton>(slot.pressedButtons.size + slot.hatButtons.size)
        combinedInput.addAll(slot.pressedButtons)
        combinedInput.addAll(slot.hatButtons)
        val effectiveButtons = StreamGamepadMapping.combinedButtons(
            buttons = combinedInput,
            hasPhysicalOptions = slot.hasPhysicalOptions,
            hasPhysicalHome = slot.hasPhysicalHome
        )
        val flags = StreamGamepadMapping.buttonFlags(
            buttons = effectiveButtons,
            swapABXYButtons = swapFaceButtons
        )
        val leftTriggerFloat = if (slot.digitalLeftTriggerPressed) {
            maxOf(slot.analogLeftTrigger, 1f)
        } else {
            slot.analogLeftTrigger
        }
        val rightTriggerFloat = if (slot.digitalRightTriggerPressed) {
            maxOf(slot.analogRightTrigger, 1f)
        } else {
            slot.analogRightTrigger
        }
        return GamepadWireSnapshot(
            slotIndex = slot.slotIndex.toShort(),
            activeMask = activeMask.toShort(),
            buttonFlags = flags,
            leftTrigger = GamepadFlagMapper.normalizeTrigger(leftTriggerFloat),
            rightTrigger = GamepadFlagMapper.normalizeTrigger(rightTriggerFloat),
            leftStickX = slot.leftStickX,
            leftStickY = slot.leftStickY,
            rightStickX = slot.rightStickX,
            rightStickY = slot.rightStickY
        )
    }

    private fun sendArrivalAndMark(arrival: ArrivalWireSnapshot, deviceId: Int) {
        val rc = sender.sendControllerArrival(
            controllerNumber = arrival.slotIndex,
            activeGamepadMask = arrival.activeMask,
            type = arrival.kind,
            supportedButtonFlags = arrival.supportedButtons,
            capabilities = arrival.capabilities
        )
        if (rc >= 0) {
            synchronized(stateLock) {
                val idx = deviceIdToSlot[deviceId]
                if (idx != null) {
                    slots[idx]?.arrivalSent = true
                }
            }
        }
    }

    private fun sendGamepadSnapshot(snapshot: GamepadWireSnapshot) {
        sender.sendMultiControllerEvent(
            controllerNumber = snapshot.slotIndex,
            activeGamepadMask = snapshot.activeMask,
            buttonFlags = snapshot.buttonFlags,
            leftTrigger = snapshot.leftTrigger,
            rightTrigger = snapshot.rightTrigger,
            leftStickX = snapshot.leftStickX,
            leftStickY = snapshot.leftStickY,
            rightStickX = snapshot.rightStickX,
            rightStickY = snapshot.rightStickY
        )
    }

    private fun dispatchPointerDelta(x: Float, y: Float) {
        val delta = synchronized(stateLock) {
            val prevX = lastPointerX
            val prevY = lastPointerY
            lastPointerX = x
            lastPointerY = y
            if (prevX == null || prevY == null) {
                null
            } else {
                mouseMotion.screenDelta(rawX = x - prevX, rawY = -(y - prevY))
            }
        }
        if (delta != null && (delta.x != 0 || delta.y != 0)) {
            sender.sendMouseMove(
                delta.x.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                delta.y.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            )
        }
    }

    private fun sendNormalizedMousePosition(position: StreamFloatPosition, refWidth: Int, refHeight: Int) {
        val clampedWidth = refWidth.coerceIn(1, Short.MAX_VALUE.toInt())
        val clampedHeight = refHeight.coerceIn(1, Short.MAX_VALUE.toInt())
        val x = (position.x * clampedWidth.toFloat()).toInt().coerceIn(0, clampedWidth).toShort()
        val y = (position.y * clampedHeight.toFloat()).toInt().coerceIn(0, clampedHeight).toShort()
        sender.sendMousePosition(x, y, clampedWidth.toShort(), clampedHeight.toShort())
    }

    private fun syncMouseButtonState(buttonState: Int) {
        val actions = ArrayList<Pair<Byte, Int>>()
        synchronized(stateLock) {
            lastMouseButtonsState = buttonState
            for ((androidBit, moonlightButton) in MOUSE_BUTTON_MAP) {
                val isDown = (buttonState and androidBit) != 0
                if (isDown) {
                    if (pressedMouseButtons.add(moonlightButton)) {
                        actions.add(NativeMoonlightClient.BUTTON_ACTION_PRESS to moonlightButton)
                    }
                } else {
                    if (pressedMouseButtons.remove(moonlightButton)) {
                        actions.add(NativeMoonlightClient.BUTTON_ACTION_RELEASE to moonlightButton)
                    }
                }
            }
        }
        for ((action, button) in actions) {
            sender.sendMouseButton(action, button)
        }
    }

    private fun mapMouseButton(actionButton: Int): Int {
        return when (actionButton) {
            MotionEvent.BUTTON_PRIMARY -> NativeMoonlightClient.BUTTON_LEFT
            MotionEvent.BUTTON_TERTIARY -> NativeMoonlightClient.BUTTON_MIDDLE
            MotionEvent.BUTTON_SECONDARY -> NativeMoonlightClient.BUTTON_RIGHT
            MotionEvent.BUTTON_BACK -> NativeMoonlightClient.BUTTON_X1
            MotionEvent.BUTTON_FORWARD -> NativeMoonlightClient.BUTTON_X2
            else -> 0
        }
    }

    private fun isPhysicalGamepad(device: InputDevice): Boolean {
        if (device.id <= 0 || device.isVirtual) return false
        val sources = device.sources
        val hasGamepad = (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        val hasJoystick = (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (!hasGamepad && !hasJoystick) return false
        if (hasGamepad) return true
        return device.getMotionRange(MotionEvent.AXIS_X) != null &&
            device.getMotionRange(MotionEvent.AXIS_Y) != null
    }

    private fun inspectInputDevice(device: InputDevice): GamepadDescriptor {
        val kind = detectControllerKind(device.vendorId, device.name.orEmpty())
        val keyProbe = runCatching {
            device.hasKeys(
                KeyEvent.KEYCODE_BUTTON_SELECT,
                KeyEvent.KEYCODE_BUTTON_MODE,
                KeyEvent.KEYCODE_BUTTON_13,
                KeyEvent.KEYCODE_BUTTON_14,
                KeyEvent.KEYCODE_BUTTON_15,
                KeyEvent.KEYCODE_BUTTON_16,
                KeyEvent.KEYCODE_MEDIA_RECORD,
                KeyEvent.KEYCODE_BUTTON_1
            )
        }.getOrDefault(BooleanArray(8) { it < 2 })

        val hasPhysicalOptions = keyProbe.getOrElse(0) { true }
        val hasPhysicalHome = keyProbe.getOrElse(1) { true }
        var supportedButtons = StreamGamepadMapping.BASE_BUTTON_FLAGS
        if (hasPhysicalHome) supportedButtons = supportedButtons or StreamGamepadMapping.SPECIAL_FLAG
        if (keyProbe.getOrElse(2) { false }) supportedButtons = supportedButtons or StreamGamepadMapping.PADDLE_1_FLAG
        if (keyProbe.getOrElse(3) { false }) supportedButtons = supportedButtons or StreamGamepadMapping.PADDLE_2_FLAG
        if (keyProbe.getOrElse(4) { false }) supportedButtons = supportedButtons or StreamGamepadMapping.PADDLE_3_FLAG
        if (keyProbe.getOrElse(5) { false }) supportedButtons = supportedButtons or StreamGamepadMapping.PADDLE_4_FLAG
        if (keyProbe.getOrElse(6) { false }) supportedButtons = supportedButtons or StreamGamepadMapping.MISC_FLAG
        if (keyProbe.getOrElse(7) { false }) supportedButtons = supportedButtons or StreamGamepadMapping.TOUCHPAD_FLAG

        var capabilities = StreamControllerCapabilities.ANALOG_TRIGGERS
        val vibratorCount = runCatching { device.vibratorManager.vibratorIds.size }.getOrDefault(0)
        if (vibratorCount > 0) {
            capabilities = capabilities + StreamControllerCapabilities.RUMBLE
        }
        if (vibratorCount >= 4) {
            capabilities = capabilities + StreamControllerCapabilities.TRIGGER_RUMBLE
        }
        if (runCatching { device.batteryState.isPresent }.getOrDefault(false)) {
            capabilities = capabilities + StreamControllerCapabilities.BATTERY
        }
        runCatching {
            val sm = device.sensorManager
            if (sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null) {
                capabilities = capabilities + StreamControllerCapabilities.ACCELEROMETER
            }
            if (sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) {
                capabilities = capabilities + StreamControllerCapabilities.GYROSCOPE
            }
        }
        if ((device.sources and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD) {
            capabilities = capabilities + StreamControllerCapabilities.TOUCHPAD
        }

        return GamepadDescriptor(
            deviceId = device.id,
            kind = kind,
            supportedButtons = supportedButtons,
            capabilities = capabilities,
            hasPhysicalOptions = hasPhysicalOptions,
            hasPhysicalHome = hasPhysicalHome
        )
    }

    private fun detectControllerKind(vendorId: Int, name: String): StreamControllerKind {
        return when (vendorId) {
            VENDOR_SONY -> StreamControllerKind.PLAYSTATION
            VENDOR_NINTENDO -> StreamControllerKind.NINTENDO
            VENDOR_VALVE -> StreamControllerKind.STEAM
            VENDOR_MICROSOFT -> StreamControllerKind.XBOX
            else -> {
                val lower = name.lowercase()
                when {
                    lower.contains("dualsense") || lower.contains("dualshock") || lower.contains("playstation") ->
                        StreamControllerKind.PLAYSTATION
                    lower.contains("nintendo") || lower.contains("joy-con") || lower.contains("switch") ->
                        StreamControllerKind.NINTENDO
                    lower.contains("steam") -> StreamControllerKind.STEAM
                    lower.contains("xbox") || lower.contains("x-box") -> StreamControllerKind.XBOX
                    else -> StreamControllerKind.UNKNOWN
                }
            }
        }
    }

    companion object {
        private const val MAX_GAMEPADS: Int = 4
        private const val DEFAULT_REFERENCE_WIDTH: Int = 1920
        private const val DEFAULT_REFERENCE_HEIGHT: Int = 1080
        private const val HAT_THRESHOLD: Float = 0.5f
        private const val VENDOR_MICROSOFT: Int = 0x045E
        private const val VENDOR_SONY: Int = 0x054C
        private const val VENDOR_NINTENDO: Int = 0x057E
        private const val VENDOR_VALVE: Int = 0x28DE

        private val MOUSE_BUTTON_MAP: List<Pair<Int, Int>> = listOf(
            MotionEvent.BUTTON_PRIMARY to NativeMoonlightClient.BUTTON_LEFT,
            MotionEvent.BUTTON_TERTIARY to NativeMoonlightClient.BUTTON_MIDDLE,
            MotionEvent.BUTTON_SECONDARY to NativeMoonlightClient.BUTTON_RIGHT,
            MotionEvent.BUTTON_BACK to NativeMoonlightClient.BUTTON_X1,
            MotionEvent.BUTTON_FORWARD to NativeMoonlightClient.BUTTON_X2
        )

        internal fun scaleRumbleAmplitude(motorValue: Int): Int {
            val clamped = motorValue.coerceIn(0, 65_535)
            if (clamped == 0) return 0
            return ((clamped * 255 + 32_767) / 65_535).coerceIn(1, 255)
        }
    }
}

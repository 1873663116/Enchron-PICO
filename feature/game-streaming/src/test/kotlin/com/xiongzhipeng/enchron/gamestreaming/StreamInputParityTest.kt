package com.xiongzhipeng.enchron.gamestreaming

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamInputParityTest {

    private data class RecordedKey(val keyCode: Short, val action: Byte, val modifiers: Byte)
    private data class RecordedMouseMove(val dx: Short, val dy: Short)
    private data class RecordedMousePos(val x: Short, val y: Short, val refW: Short, val refH: Short)
    private data class RecordedMouseButton(val action: Byte, val button: Int)
    private data class RecordedControllerEvent(
        val controllerNumber: Short,
        val activeGamepadMask: Short,
        val buttonFlags: Int,
        val leftTrigger: Byte,
        val rightTrigger: Byte,
        val leftStickX: Short,
        val leftStickY: Short,
        val rightStickX: Short,
        val rightStickY: Short
    )

    private data class RecordedArrival(
        val controllerNumber: Byte,
        val activeGamepadMask: Short,
        val type: Byte,
        val supportedButtonFlags: Int,
        val capabilities: Short
    )

    private data class RecordedHaptics(
        val deviceId: Int,
        val low: Int,
        val high: Int,
        val leftTrigger: Int,
        val rightTrigger: Int,
        val cancelled: Boolean
    )

    private class FakeMoonlightInputSender : MoonlightInputSender {
        val keys = ArrayList<RecordedKey>()
        val mouseMoves = ArrayList<RecordedMouseMove>()
        val mousePositions = ArrayList<RecordedMousePos>()
        val mouseButtons = ArrayList<RecordedMouseButton>()
        val scrolls = ArrayList<Byte>()
        val highResVScrolls = ArrayList<Short>()
        val highResHScrolls = ArrayList<Short>()
        val controllerEvents = ArrayList<RecordedControllerEvent>()
        val controllerArrivals = ArrayList<RecordedArrival>()

        override fun sendKeyboardEvent(keyCode: Short, action: Byte, modifiers: Byte): Int {
            keys.add(RecordedKey(keyCode, action, modifiers))
            return 0
        }

        override fun sendMouseMove(dx: Short, dy: Short): Int {
            mouseMoves.add(RecordedMouseMove(dx, dy))
            return 0
        }

        override fun sendMousePosition(x: Short, y: Short, refWidth: Short, refHeight: Short): Int {
            mousePositions.add(RecordedMousePos(x, y, refWidth, refHeight))
            return 0
        }

        override fun sendMouseButton(action: Byte, button: Int): Int {
            mouseButtons.add(RecordedMouseButton(action, button))
            return 0
        }

        override fun sendScroll(clicks: Byte): Int {
            scrolls.add(clicks)
            return 0
        }

        override fun sendHighResScroll(scrollAmount: Short): Int {
            highResVScrolls.add(scrollAmount)
            return 0
        }

        override fun sendHighResHScroll(scrollAmount: Short): Int {
            highResHScrolls.add(scrollAmount)
            return 0
        }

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
        ): Int {
            controllerEvents.add(
                RecordedControllerEvent(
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
            )
            return 0
        }

        override fun sendControllerArrival(
            controllerNumber: Byte,
            activeGamepadMask: Short,
            type: Byte,
            supportedButtonFlags: Int,
            capabilities: Short
        ): Int {
            controllerArrivals.add(
                RecordedArrival(
                    controllerNumber = controllerNumber,
                    activeGamepadMask = activeGamepadMask,
                    type = type,
                    supportedButtonFlags = supportedButtonFlags,
                    capabilities = capabilities
                )
            )
            return 0
        }
    }

    private class FakeGamepadHapticsSink : GamepadHapticsSink {
        val events = ArrayList<RecordedHaptics>()

        override fun applyMotors(
            deviceId: Int,
            lowFreqAmplitude: Int,
            highFreqAmplitude: Int,
            leftTriggerAmplitude: Int,
            rightTriggerAmplitude: Int
        ) {
            events.add(
                RecordedHaptics(
                    deviceId = deviceId,
                    low = lowFreqAmplitude,
                    high = highFreqAmplitude,
                    leftTrigger = leftTriggerAmplitude,
                    rightTrigger = rightTriggerAmplitude,
                    cancelled = false
                )
            )
        }

        override fun cancel(deviceId: Int) {
            events.add(
                RecordedHaptics(
                    deviceId = deviceId,
                    low = 0,
                    high = 0,
                    leftTrigger = 0,
                    rightTrigger = 0,
                    cancelled = true
                )
            )
        }
    }

    private fun newController(
        sender: FakeMoonlightInputSender = FakeMoonlightInputSender(),
        haptics: FakeGamepadHapticsSink = FakeGamepadHapticsSink(),
        onSummon: () -> Unit = {}
    ): Triple<StreamInputController, FakeMoonlightInputSender, FakeGamepadHapticsSink> {
        val controller = StreamInputController(
            context = null,
            onPointerCaptureChanged = {},
            onSummonControlsDuringCapture = onSummon,
            sender = sender,
            hapticsSink = haptics
        )
        return Triple(controller, sender, haptics)
    }

    @Test
    fun keyboardMapsFullWindowsVkSetIncludingExtendedKeysAndF13ToF24() {
        assertEquals(0x2E.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_FORWARD_DEL))
        assertEquals(0x2D.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_INSERT))
        assertEquals(0x24.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_MOVE_HOME))
        assertEquals(0x23.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_MOVE_END))
        assertEquals(0x21.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_PAGE_UP))
        assertEquals(0x22.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_PAGE_DOWN))
        assertEquals(0x60.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_NUMPAD_0))
        assertEquals(0x69.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_NUMPAD_9))
        assertEquals(0x90.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_NUM_LOCK))
        assertEquals(0x6F.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_NUMPAD_DIVIDE))
        assertEquals(0x6A.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_NUMPAD_MULTIPLY))
        assertEquals(0x6D.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_NUMPAD_SUBTRACT))
        assertEquals(0x6B.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_NUMPAD_ADD))
        assertEquals(0x0D.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertEquals(0x6E.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_NUMPAD_DOT))
        assertEquals(0x14.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_CAPS_LOCK))
        assertEquals(0x91.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_SCROLL_LOCK))
        assertEquals(0x2A.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_SYSRQ))
        assertEquals(0x13.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_BREAK))
        assertEquals(0x5D.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_MENU))
        assertEquals(0x70.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_F1))
        assertEquals(0x7B.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_F12))
        assertEquals(0x7C.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_UNKNOWN, scanCode = 183))
        assertEquals(0x87.toShort(), AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_UNKNOWN, scanCode = 194))
        assertNull(AndroidToWindowsVkMapper.mapKeyCode(KeyEvent.KEYCODE_UNKNOWN, scanCode = 0))

        val extendedKeys = listOf(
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
            KeyEvent.KEYCODE_SYSRQ
        )
        for (key in extendedKeys) {
            assertTrue("Expected extended flag for key=$key", AndroidToWindowsVkMapper.isExtendedKey(key))
        }
        assertFalse(AndroidToWindowsVkMapper.isExtendedKey(KeyEvent.KEYCODE_A))
        assertFalse(AndroidToWindowsVkMapper.isExtendedKey(KeyEvent.KEYCODE_ENTER))
        assertFalse(AndroidToWindowsVkMapper.isExtendedKey(KeyEvent.KEYCODE_CTRL_LEFT))
    }

    @Test
    fun keyboardApplies0x8000BitExtendedModifierRepeatSuppressionAndReleaseAll() {
        var summonCount = 0
        var releaseCaptureCount = 0
        val (controller, sender, _) = newController(onSummon = { summonCount++ })

        assertTrue(controller.dispatchKeyInput(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, metaState = KeyEvent.META_SHIFT_ON))
        assertTrue(controller.dispatchKeyInput(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, metaState = KeyEvent.META_SHIFT_ON, repeatCount = 1))
        assertFalse(controller.dispatchKeyInput(KeyEvent.ACTION_MULTIPLE, KeyEvent.KEYCODE_A))
        assertTrue(controller.dispatchKeyInput(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_FORWARD_DEL))

        assertEquals(2, sender.keys.size)
        assertEquals(
            RecordedKey((0x8000 or 0x41).toShort(), NativeMoonlightClient.KEY_ACTION_DOWN, NativeMoonlightClient.MODIFIER_SHIFT),
            sender.keys[0]
        )
        assertEquals(
            RecordedKey((0x8000 or 0x2E).toShort(), NativeMoonlightClient.KEY_ACTION_DOWN, NativeMoonlightClient.MODIFIER_EXTENDED),
            sender.keys[1]
        )

        controller.releaseAllPressedInputs()
        assertEquals(4, sender.keys.size)
        assertEquals(
            RecordedKey((0x8000 or 0x41).toShort(), NativeMoonlightClient.KEY_ACTION_UP, NativeMoonlightClient.MODIFIER_SHIFT),
            sender.keys[2]
        )
        assertEquals(
            RecordedKey((0x8000 or 0x2E).toShort(), NativeMoonlightClient.KEY_ACTION_UP, NativeMoonlightClient.MODIFIER_EXTENDED),
            sender.keys[3]
        )

        sender.keys.clear()
        controller.dispatchKeyInput(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, metaState = KeyEvent.META_CTRL_ON)
        val chordMeta = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON
        assertTrue(
            controller.dispatchKeyInput(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_M,
                metaState = chordMeta,
                onReleasePointerCapture = { releaseCaptureCount++ }
            )
        )
        assertTrue(controller.dispatchKeyInput(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_M, metaState = chordMeta, repeatCount = 1))
        assertEquals(1, summonCount)
        assertEquals(1, releaseCaptureCount)
        assertEquals(2, sender.keys.size)
        assertEquals(NativeMoonlightClient.KEY_ACTION_UP, sender.keys[1].action)
        assertEquals((0x8000 or 0xA2).toShort(), sender.keys[1].keyCode)
    }

    @Test
    fun relativeMouseSubpixelAccumulationAbsoluteMappingFiveButtonsAndHighResScroll() {
        val (controller, sender, _) = newController()
        controller.updateStreamReferenceSize(2560, 1440)

        controller.dispatchRelativePointerMove(0.5f, 0f)
        controller.dispatchRelativePointerMove(0.5f, 0f)
        controller.dispatchRelativePointerMove(0.5f, 12.5f)
        assertEquals(listOf(RecordedMouseMove(1, 10)), sender.mouseMoves)

        assertTrue(controller.dispatchMouseButton(MotionEvent.BUTTON_PRIMARY, pressed = true))
        assertTrue(controller.dispatchMouseButton(MotionEvent.BUTTON_TERTIARY, pressed = true))
        assertTrue(controller.dispatchMouseButton(MotionEvent.BUTTON_SECONDARY, pressed = true))
        assertTrue(controller.dispatchMouseButton(MotionEvent.BUTTON_BACK, pressed = true))
        assertTrue(controller.dispatchMouseButton(MotionEvent.BUTTON_FORWARD, pressed = true))
        assertEquals(
            listOf(
                RecordedMouseButton(NativeMoonlightClient.BUTTON_ACTION_PRESS, NativeMoonlightClient.BUTTON_LEFT),
                RecordedMouseButton(NativeMoonlightClient.BUTTON_ACTION_PRESS, NativeMoonlightClient.BUTTON_MIDDLE),
                RecordedMouseButton(NativeMoonlightClient.BUTTON_ACTION_PRESS, NativeMoonlightClient.BUTTON_RIGHT),
                RecordedMouseButton(NativeMoonlightClient.BUTTON_ACTION_PRESS, NativeMoonlightClient.BUTTON_X1),
                RecordedMouseButton(NativeMoonlightClient.BUTTON_ACTION_PRESS, NativeMoonlightClient.BUTTON_X2)
            ),
            sender.mouseButtons
        )

        controller.releaseAllPressedInputs()
        assertEquals(10, sender.mouseButtons.size)
        assertEquals(
            listOf(
                NativeMoonlightClient.BUTTON_LEFT,
                NativeMoonlightClient.BUTTON_MIDDLE,
                NativeMoonlightClient.BUTTON_RIGHT,
                NativeMoonlightClient.BUTTON_X1,
                NativeMoonlightClient.BUTTON_X2
            ),
            sender.mouseButtons.subList(5, 10).map { it.button }
        )
        assertTrue(sender.mouseButtons.subList(5, 10).all { it.action == NativeMoonlightClient.BUTTON_ACTION_RELEASE })

        controller.dispatchHighResScroll(verticalAxis = 0.5f, horizontalAxis = -0.5f)
        assertTrue(sender.highResVScrolls.isEmpty())
        assertTrue(sender.highResHScrolls.isEmpty())
        controller.dispatchHighResScroll(verticalAxis = 0.5f, horizontalAxis = -0.5f)
        assertEquals(listOf(20.toShort()), sender.highResVScrolls)
        assertEquals(listOf((-20).toShort()), sender.highResHScrolls)

        controller.updateInputOptions(absoluteMouseMode = true, swapFaceButtons = false)
        assertTrue(controller.dispatchAbsolutePointerPosition(viewX = 500f, viewY = 250f, viewWidth = 1000, viewHeight = 500))
        assertEquals(
            listOf(RecordedMousePos(1280, 720, 2560, 1440)),
            sender.mousePositions
        )
    }

    @Test
    fun gamepadSupportsAbxySwapZeroDeadzoneBrakeGasTriggersCombosArrivalRemovalAndReleaseAll() {
        val (controller, sender, haptics) = newController()

        val slot0 = controller.registerGamepad(
            GamepadDescriptor(
                deviceId = 101,
                kind = StreamControllerKind.PLAYSTATION,
                supportedButtons = StreamGamepadMapping.BASE_BUTTON_FLAGS or StreamGamepadMapping.TOUCHPAD_FLAG,
                capabilities = StreamControllerCapabilities.ANALOG_TRIGGERS + StreamControllerCapabilities.RUMBLE,
                hasPhysicalOptions = false,
                hasPhysicalHome = false
            )
        )
        val slot1 = controller.registerGamepad(
            GamepadDescriptor(
                deviceId = 202,
                kind = StreamControllerKind.XBOX,
                supportedButtons = StreamGamepadMapping.BASE_BUTTON_FLAGS or StreamGamepadMapping.SPECIAL_FLAG,
                capabilities = StreamControllerCapabilities.ANALOG_TRIGGERS + StreamControllerCapabilities.RUMBLE + StreamControllerCapabilities.TRIGGER_RUMBLE,
                hasPhysicalOptions = true,
                hasPhysicalHome = true
            )
        )
        assertEquals(0, slot0)
        assertEquals(1, slot1)
        assertEquals(0b11, controller.activeGamepadMask())
        assertEquals(2, sender.controllerArrivals.size)
        assertEquals(StreamControllerKind.PLAYSTATION.rawValue.toByte(), sender.controllerArrivals[0].type)
        assertEquals(0b01.toShort(), sender.controllerArrivals[0].activeGamepadMask)
        assertEquals(0b11.toShort(), sender.controllerArrivals[1].activeGamepadMask)

        assertEquals(StreamGamepadMapping.axisValue(0.02f), GamepadFlagMapper.normalizeStick(0.02f))
        assertTrue(GamepadFlagMapper.normalizeStick(0.02f) > 0)

        controller.dispatchGamepadMotion(
            deviceId = 101,
            leftX = 0.02f,
            leftY = -0.5f,
            rightX = -1f,
            rightY = 1f,
            leftTrigger = 0f,
            brake = 0.5f,
            rightTrigger = 0.25f,
            gas = 1f,
            hatX = 1f,
            hatY = -1f
        )
        val motionEvent = sender.controllerEvents.last()
        assertEquals(0.toShort(), motionEvent.controllerNumber)
        assertEquals(0b11.toShort(), motionEvent.activeGamepadMask)
        assertEquals(StreamGamepadMapping.axisValue(0.02f), motionEvent.leftStickX)
        assertEquals(StreamGamepadMapping.axisValue(0.5f), motionEvent.leftStickY)
        assertEquals(StreamGamepadMapping.axisValue(-1f), motionEvent.rightStickX)
        assertEquals(StreamGamepadMapping.axisValue(-1f), motionEvent.rightStickY)
        assertEquals(StreamGamepadMapping.triggerByte(0.5f).toByte(), motionEvent.leftTrigger)
        assertEquals(StreamGamepadMapping.triggerByte(1f).toByte(), motionEvent.rightTrigger)
        assertEquals(StreamGamepadMapping.DPAD_RIGHT_FLAG or StreamGamepadMapping.DPAD_UP_FLAG, motionEvent.buttonFlags)

        controller.dispatchKeyInput(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_BUTTON_L2,
            source = InputDevice.SOURCE_GAMEPAD,
            deviceId = 202
        )
        assertEquals(255.toByte(), sender.controllerEvents.last().leftTrigger)
        assertEquals(1.toShort(), sender.controllerEvents.last().controllerNumber)

        controller.updateInputOptions(absoluteMouseMode = false, swapFaceButtons = true)
        controller.dispatchKeyInput(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_BUTTON_A,
            source = InputDevice.SOURCE_GAMEPAD,
            deviceId = 202
        )
        assertEquals(StreamGamepadMapping.B_FLAG, sender.controllerEvents.last().buttonFlags)

        controller.dispatchKeyInput(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_BUTTON_START,
            source = InputDevice.SOURCE_GAMEPAD,
            deviceId = 101
        )
        controller.dispatchKeyInput(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_BUTTON_L1,
            source = InputDevice.SOURCE_GAMEPAD,
            deviceId = 101
        )
        val comboFlags = sender.controllerEvents.last().buttonFlags
        assertTrue((comboFlags and StreamGamepadMapping.OPTIONS_FLAG) != 0)
        assertTrue((comboFlags and StreamGamepadMapping.MENU_FLAG) == 0)
        assertTrue((comboFlags and StreamGamepadMapping.LEFT_SHOULDER_FLAG) == 0)

        controller.releaseAllPressedInputs()
        val zeroedEvents = sender.controllerEvents.takeLast(2)
        assertEquals(setOf(0.toShort(), 1.toShort()), zeroedEvents.map { it.controllerNumber }.toSet())
        assertTrue(zeroedEvents.all {
            it.buttonFlags == 0 &&
                it.leftTrigger == 0.toByte() &&
                it.rightTrigger == 0.toByte() &&
                it.leftStickX == 0.toShort() &&
                it.leftStickY == 0.toShort() &&
                it.rightStickX == 0.toShort() &&
                it.rightStickY == 0.toShort()
        })
        assertEquals(2, haptics.events.count { it.cancelled })

        controller.unregisterGamepad(101)
        assertEquals(0b10, controller.activeGamepadMask())
        val removal = sender.controllerEvents.last()
        assertEquals(0.toShort(), removal.controllerNumber)
        assertEquals(0b10.toShort(), removal.activeGamepadMask)
        assertEquals(0, removal.buttonFlags)
    }

    @Test
    fun gamepadRumbleRoutesToBoundControllerDeviceAndNeverVibratesUnboundSlots() {
        val (controller, _, haptics) = newController()

        controller.applyRumble(controllerNumber = 0, lowFreqMotor = 65_535, highFreqMotor = 32_768)
        assertTrue(haptics.events.isEmpty())

        controller.registerGamepad(GamepadDescriptor(deviceId = 42))
        controller.applyRumble(lowFreqMotor = 65_535, highFreqMotor = 32_768)
        assertEquals(
            RecordedHaptics(deviceId = 42, low = 255, high = 128, leftTrigger = 0, rightTrigger = 0, cancelled = false),
            haptics.events.last()
        )

        controller.applyTriggerRumble(controllerNumber = 0, leftTriggerMotor = 65_535, rightTriggerMotor = 1)
        assertEquals(
            RecordedHaptics(deviceId = 42, low = 255, high = 128, leftTrigger = 255, rightTrigger = 1, cancelled = false),
            haptics.events.last()
        )

        controller.applyRumble(controllerNumber = 0, lowFreqMotor = 0, highFreqMotor = 0)
        assertEquals(
            RecordedHaptics(deviceId = 42, low = 0, high = 0, leftTrigger = 255, rightTrigger = 1, cancelled = false),
            haptics.events.last()
        )

        controller.applyTriggerRumble(controllerNumber = 0, leftTriggerMotor = 0, rightTriggerMotor = 0)
        assertTrue(haptics.events.last().cancelled)
        assertEquals(42, haptics.events.last().deviceId)
    }
}

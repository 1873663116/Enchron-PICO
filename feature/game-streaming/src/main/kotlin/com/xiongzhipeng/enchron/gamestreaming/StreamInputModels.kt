package com.xiongzhipeng.enchron.gamestreaming

import kotlin.math.truncate

data class StreamIntDelta(val x: Int, val y: Int)

data class StreamFloatPosition(val x: Float, val y: Float)

class StreamMouseMotion {
    private var pendingX: Float = 0f
    private var pendingY: Float = 0f

    fun reset() {
        pendingX = 0f
        pendingY = 0f
    }

    fun screenDelta(rawX: Float, rawY: Float): StreamIntDelta {
        pendingX += rawX / SPEED_DIVISOR
        pendingY += -rawY / SPEED_DIVISOR
        val x = truncate(pendingX)
        val y = truncate(pendingY)
        if (x == 0f && y == 0f) return StreamIntDelta(0, 0)
        pendingX -= x
        pendingY -= y
        return StreamIntDelta(x.toInt(), y.toInt())
    }

    companion object {
        private const val SPEED_DIVISOR: Float = 1.25f
    }
}

class StreamHighResScrollAccumulator {
    private var pending: Float = 0f

    fun reset() {
        pending = 0f
    }

    fun units(axisValue: Float): Int {
        pending += axisValue
        val whole = truncate(pending)
        if (whole == 0f) return 0
        pending -= whole
        return whole.toInt() * 20
    }
}

class StreamScrollAccumulator {
    private var pending: Float = 0f

    fun reset() {
        pending = 0f
    }

    fun clicks(axisValue: Float): Int {
        pending += axisValue
        val whole = truncate(pending)
        if (whole == 0f) return 0
        pending -= whole
        return whole.toInt()
    }
}

class StreamAbsoluteCursor {
    private var pendingX: Float = 0f
    private var pendingY: Float = 0f
    private var x: Float = 0.5f
    private var y: Float = 0.5f

    fun reset() {
        pendingX = 0f
        pendingY = 0f
        x = 0.5f
        y = 0.5f
    }

    fun position(rawDeltaX: Float, rawDeltaY: Float, width: Int, height: Int): StreamFloatPosition? {
        if (width <= 0 || height <= 0) return null
        pendingX += rawDeltaX / SPEED_DIVISOR
        pendingY += rawDeltaY / SPEED_DIVISOR
        val wholeX = truncate(pendingX)
        val wholeY = truncate(pendingY)
        if (wholeX == 0f && wholeY == 0f) return null
        pendingX -= wholeX
        pendingY -= wholeY
        x = (x + wholeX / width.toFloat()).coerceIn(0f, 1f)
        y = (y + wholeY / height.toFloat()).coerceIn(0f, 1f)
        return StreamFloatPosition(x, y)
    }

    fun positionFromView(viewX: Float, viewY: Float, viewWidth: Int, viewHeight: Int): StreamFloatPosition? {
        if (viewWidth <= 0 || viewHeight <= 0) return null
        pendingX = 0f
        pendingY = 0f
        x = (viewX / viewWidth.toFloat()).coerceIn(0f, 1f)
        y = (viewY / viewHeight.toFloat()).coerceIn(0f, 1f)
        return StreamFloatPosition(x, y)
    }

    companion object {
        private const val SPEED_DIVISOR: Float = 1.25f
    }
}

enum class StreamGamepadButton(val wireName: String) {
    A("a"),
    B("b"),
    X("x"),
    Y("y"),
    DPAD_UP("dpadUp"),
    DPAD_DOWN("dpadDown"),
    DPAD_LEFT("dpadLeft"),
    DPAD_RIGHT("dpadRight"),
    LEFT_SHOULDER("leftShoulder"),
    RIGHT_SHOULDER("rightShoulder"),
    LEFT_THUMBSTICK_BUTTON("leftThumbstickButton"),
    RIGHT_THUMBSTICK_BUTTON("rightThumbstickButton"),
    MENU("menu"),
    OPTIONS("options"),
    SPECIAL("special"),
    PADDLE_1("paddle1"),
    PADDLE_2("paddle2"),
    PADDLE_3("paddle3"),
    PADDLE_4("paddle4"),
    SHARE("share"),
    TOUCHPAD("touchpad");

    companion object {
        fun fromWireName(name: String): StreamGamepadButton? =
            entries.firstOrNull { it.wireName == name }
    }
}

object StreamGamepadMapping {
    const val A_FLAG: Int = 0x1000
    const val B_FLAG: Int = 0x2000
    const val X_FLAG: Int = 0x4000
    const val Y_FLAG: Int = 0x8000
    const val DPAD_UP_FLAG: Int = 0x0001
    const val DPAD_DOWN_FLAG: Int = 0x0002
    const val DPAD_LEFT_FLAG: Int = 0x0004
    const val DPAD_RIGHT_FLAG: Int = 0x0008
    const val LEFT_SHOULDER_FLAG: Int = 0x0100
    const val RIGHT_SHOULDER_FLAG: Int = 0x0200
    const val MENU_FLAG: Int = 0x0010
    const val OPTIONS_FLAG: Int = 0x0020
    const val LEFT_THUMBSTICK_BUTTON_FLAG: Int = 0x0040
    const val RIGHT_THUMBSTICK_BUTTON_FLAG: Int = 0x0080
    const val SPECIAL_FLAG: Int = 0x0400
    const val PADDLE_1_FLAG: Int = 0x010000
    const val PADDLE_2_FLAG: Int = 0x020000
    const val PADDLE_3_FLAG: Int = 0x040000
    const val PADDLE_4_FLAG: Int = 0x080000
    const val TOUCHPAD_FLAG: Int = 0x100000
    const val MISC_FLAG: Int = 0x200000

    const val BASE_BUTTON_FLAGS: Int =
        A_FLAG or B_FLAG or X_FLAG or Y_FLAG or
            DPAD_UP_FLAG or DPAD_DOWN_FLAG or DPAD_LEFT_FLAG or DPAD_RIGHT_FLAG or
            LEFT_SHOULDER_FLAG or RIGHT_SHOULDER_FLAG or
            LEFT_THUMBSTICK_BUTTON_FLAG or RIGHT_THUMBSTICK_BUTTON_FLAG or
            MENU_FLAG or OPTIONS_FLAG

    fun combinedButtons(
        buttons: Set<StreamGamepadButton>,
        hasPhysicalOptions: Boolean,
        hasPhysicalHome: Boolean
    ): Set<StreamGamepadButton> {
        if (StreamGamepadButton.MENU !in buttons) return buttons
        val combined = buttons.toMutableSet()
        if (!hasPhysicalOptions && StreamGamepadButton.LEFT_SHOULDER in combined) {
            combined.add(StreamGamepadButton.OPTIONS)
            combined.remove(StreamGamepadButton.MENU)
            combined.remove(StreamGamepadButton.LEFT_SHOULDER)
            return combined
        }
        if (hasPhysicalHome) return combined
        if (!hasPhysicalOptions && StreamGamepadButton.RIGHT_SHOULDER in combined) {
            combined.add(StreamGamepadButton.SPECIAL)
            combined.remove(StreamGamepadButton.MENU)
            combined.remove(StreamGamepadButton.RIGHT_SHOULDER)
        } else if (hasPhysicalOptions && StreamGamepadButton.OPTIONS in combined) {
            combined.add(StreamGamepadButton.SPECIAL)
            combined.remove(StreamGamepadButton.MENU)
            combined.remove(StreamGamepadButton.OPTIONS)
        }
        return combined
    }

    fun triggerByte(value: Float): Int = (value * 255f).toInt().coerceIn(0, 255)

    fun axisValue(value: Float): Short =
        (value * 32_766f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    fun buttonFlags(buttons: Set<StreamGamepadButton>, swapABXYButtons: Boolean): Int {
        var flags = 0
        for (button in buttons) {
            flags = flags or flagFor(button, swapABXYButtons)
        }
        return flags
    }

    private fun flagFor(button: StreamGamepadButton, swapABXYButtons: Boolean): Int {
        return when (button) {
            StreamGamepadButton.A -> if (swapABXYButtons) B_FLAG else A_FLAG
            StreamGamepadButton.B -> if (swapABXYButtons) A_FLAG else B_FLAG
            StreamGamepadButton.X -> if (swapABXYButtons) Y_FLAG else X_FLAG
            StreamGamepadButton.Y -> if (swapABXYButtons) X_FLAG else Y_FLAG
            StreamGamepadButton.DPAD_UP -> DPAD_UP_FLAG
            StreamGamepadButton.DPAD_DOWN -> DPAD_DOWN_FLAG
            StreamGamepadButton.DPAD_LEFT -> DPAD_LEFT_FLAG
            StreamGamepadButton.DPAD_RIGHT -> DPAD_RIGHT_FLAG
            StreamGamepadButton.LEFT_SHOULDER -> LEFT_SHOULDER_FLAG
            StreamGamepadButton.RIGHT_SHOULDER -> RIGHT_SHOULDER_FLAG
            StreamGamepadButton.LEFT_THUMBSTICK_BUTTON -> LEFT_THUMBSTICK_BUTTON_FLAG
            StreamGamepadButton.RIGHT_THUMBSTICK_BUTTON -> RIGHT_THUMBSTICK_BUTTON_FLAG
            StreamGamepadButton.MENU -> MENU_FLAG
            StreamGamepadButton.OPTIONS -> OPTIONS_FLAG
            StreamGamepadButton.SPECIAL -> SPECIAL_FLAG
            StreamGamepadButton.PADDLE_1 -> PADDLE_1_FLAG
            StreamGamepadButton.PADDLE_2 -> PADDLE_2_FLAG
            StreamGamepadButton.PADDLE_3 -> PADDLE_3_FLAG
            StreamGamepadButton.PADDLE_4 -> PADDLE_4_FLAG
            StreamGamepadButton.SHARE -> MISC_FLAG
            StreamGamepadButton.TOUCHPAD -> TOUCHPAD_FLAG
        }
    }
}

enum class StreamAudioChannelLayoutTag {
    STEREO,
    WAVE_5_1_B,
    WAVE_7_1,
    DISCRETE_IN_ORDER
}

object StreamAudioChannelLayout {
    fun channelLayoutTag(channelCount: Int): StreamAudioChannelLayoutTag {
        return when (channelCount) {
            2 -> StreamAudioChannelLayoutTag.STEREO
            6 -> StreamAudioChannelLayoutTag.WAVE_5_1_B
            8 -> StreamAudioChannelLayoutTag.WAVE_7_1
            else -> StreamAudioChannelLayoutTag.DISCRETE_IN_ORDER
        }
    }

    fun downmixToStereo(interleavedInput: FloatArray, channelCount: Int): FloatArray {
        require(channelCount >= 2) { "channelCount must be >= 2" }
        val frameCount = interleavedInput.size / channelCount
        val out = FloatArray(frameCount * 2)
        val centerGain = 0.70710677f
        val surroundGain = 0.70710677f
        val backGain = 0.5f
        for (f in 0 until frameCount) {
            val base = f * channelCount
            var left = interleavedInput[base]
            var right = interleavedInput[base + 1]
            if (channelCount >= 6) {
                val center = interleavedInput[base + 2]
                val sl = interleavedInput[base + 4]
                val sr = interleavedInput[base + 5]
                left += center * centerGain + sl * surroundGain
                right += center * centerGain + sr * surroundGain
            }
            if (channelCount >= 8) {
                val bl = interleavedInput[base + 6]
                val br = interleavedInput[base + 7]
                left += bl * backGain
                right += br * backGain
            }
            out[f * 2] = left.coerceIn(-1f, 1f)
            out[f * 2 + 1] = right.coerceIn(-1f, 1f)
        }
        return out
    }
}

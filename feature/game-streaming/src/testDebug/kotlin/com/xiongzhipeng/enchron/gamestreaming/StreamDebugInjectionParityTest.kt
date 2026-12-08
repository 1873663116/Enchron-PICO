package com.xiongzhipeng.enchron.gamestreaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamDebugInjectionParityTest {
    @Test
    fun testDebugInjectionParsing() {
        assertEquals(StreamControllerKind.XBOX, StreamDebugInjection.controllerKind("xbox"))
        assertEquals(StreamControllerKind.PLAYSTATION, StreamDebugInjection.controllerKind("DualSense"))
        assertEquals(StreamControllerKind.NINTENDO, StreamDebugInjection.controllerKind("nintendo"))
        assertEquals(StreamControllerKind.STEAM, StreamDebugInjection.controllerKind("steam"))
        assertEquals(StreamControllerKind.UNKNOWN, StreamDebugInjection.controllerKind(""))

        assertEquals(
            StreamControllerCapabilities.of(
                StreamControllerCapabilities.RUMBLE,
                StreamControllerCapabilities.TOUCHPAD,
                StreamControllerCapabilities.GYROSCOPE
            ),
            StreamDebugInjection.capabilities("rumble,touchpad,gyroscope")
        )
        assertEquals(StreamControllerCapabilities.ALL, StreamDebugInjection.capabilities("all"))
        assertEquals(
            StreamControllerCapabilities.of(
                StreamControllerCapabilities.RUMBLE,
                StreamControllerCapabilities.BATTERY
            ),
            StreamDebugInjection.capabilities("0x42")
        )
        assertEquals(StreamControllerCapabilities.NONE, StreamDebugInjection.capabilities("nonsense"))

        assertEquals(
            StreamGamepadMapping.buttonFlags(setOf(StreamGamepadButton.A, StreamGamepadButton.B), swapABXYButtons = false),
            StreamDebugInjection.buttons("a,b")
        )
        assertEquals(
            StreamGamepadMapping.buttonFlags(
                setOf(
                    StreamGamepadButton.SPECIAL,
                    StreamGamepadButton.PADDLE_1,
                    StreamGamepadButton.SHARE,
                    StreamGamepadButton.TOUCHPAD
                ),
                swapABXYButtons = false
            ),
            StreamDebugInjection.buttons("special,paddle1,share,touchpad")
        )
        assertEquals(0x20, StreamDebugInjection.buttons("0x20"))
        assertEquals(0, StreamDebugInjection.buttons("not-a-button"))

        assertEquals(
            StreamControllerFeedback.Rumble(0, 100, 200),
            StreamDebugInjection.feedback("rumble", mapOf("low" to "100", "high" to "200"))
        )
        assertEquals(
            StreamControllerFeedback.TriggerRumble(0, 10, 20),
            StreamDebugInjection.feedback("trigger", mapOf("left" to "10", "right" to "20"))
        )
        assertEquals(
            StreamControllerFeedback.MotionRequest(0, 1, 60),
            StreamDebugInjection.feedback("motion", mapOf("type" to "1", "rate" to "60"))
        )
        assertEquals(
            StreamControllerFeedback.IndicatorLight(0, 255, 128, 0),
            StreamDebugInjection.feedback("light", mapOf("r" to "255", "g" to "128", "b" to "0"))
        )
        assertNull(StreamDebugInjection.feedback("rumble", mapOf("low" to "100")))
        assertNull(StreamDebugInjection.feedback("light", mapOf("r" to "1", "g" to "2")))
        assertNull(StreamDebugInjection.feedback("shrug", emptyMap()))

        val arrival = StreamDebugInjection.arrival(
            controllerNumber = 1,
            activeGamepadMask = 2,
            kind = "playstation",
            capabilities = "rumble,gyroscope",
            buttons = "a,special"
        )
        assertEquals(1, arrival.controllerNumber)
        assertEquals(2, arrival.activeGamepadMask)
        assertEquals(StreamControllerKind.PLAYSTATION, arrival.kind)
        assertEquals(
            StreamControllerCapabilities.of(StreamControllerCapabilities.RUMBLE, StreamControllerCapabilities.GYROSCOPE),
            arrival.capabilities
        )
        assertEquals(
            StreamGamepadMapping.buttonFlags(setOf(StreamGamepadButton.A, StreamGamepadButton.SPECIAL), swapABXYButtons = false),
            arrival.supportedButtons
        )
    }
}

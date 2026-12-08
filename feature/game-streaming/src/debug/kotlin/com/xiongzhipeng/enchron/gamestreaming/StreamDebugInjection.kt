package com.xiongzhipeng.enchron.gamestreaming

object StreamDebugInjection {
    fun controllerKind(raw: String): StreamControllerKind {
        return when (raw.trim().lowercase()) {
            "xbox" -> StreamControllerKind.XBOX
            "playstation", "ps", "dualsense", "dualshock" -> StreamControllerKind.PLAYSTATION
            "nintendo" -> StreamControllerKind.NINTENDO
            "steam" -> StreamControllerKind.STEAM
            else -> StreamControllerKind.UNKNOWN
        }
    }

    fun capabilities(raw: String): StreamControllerCapabilities {
        val trimmed = raw.trim()
        if (trimmed.lowercase().startsWith("0x")) {
            val parsed = trimmed.drop(2).toIntOrNull(16)
            if (parsed != null && parsed in 0..0xFFFF) {
                return StreamControllerCapabilities(parsed)
            }
        }
        var mask = 0
        for (token in trimmed.split(",")) {
            when (token.trim().lowercase()) {
                "analogtriggers", "analog" -> mask = mask or StreamControllerCapabilities.ANALOG_TRIGGERS.rawValue
                "rumble" -> mask = mask or StreamControllerCapabilities.RUMBLE.rawValue
                "triggerrumble" -> mask = mask or StreamControllerCapabilities.TRIGGER_RUMBLE.rawValue
                "touchpad" -> mask = mask or StreamControllerCapabilities.TOUCHPAD.rawValue
                "accelerometer", "acceleration" -> mask = mask or StreamControllerCapabilities.ACCELEROMETER.rawValue
                "gyroscope", "rotation" -> mask = mask or StreamControllerCapabilities.GYROSCOPE.rawValue
                "battery" -> mask = mask or StreamControllerCapabilities.BATTERY.rawValue
                "indicatorlight", "light", "led" -> mask = mask or StreamControllerCapabilities.INDICATOR_LIGHT.rawValue
                "all" -> mask = StreamControllerCapabilities.ALL.rawValue
            }
        }
        return StreamControllerCapabilities(mask)
    }

    fun buttons(raw: String): Int {
        val trimmed = raw.trim()
        if (trimmed.lowercase().startsWith("0x")) {
            val parsed = trimmed.drop(2).toIntOrNull(16)
            if (parsed != null) return parsed
        }
        var mask = 0
        for (token in trimmed.split(",")) {
            val button = StreamGamepadButton.fromWireName(token.trim()) ?: continue
            mask = mask or StreamGamepadMapping.buttonFlags(setOf(button), swapABXYButtons = false)
        }
        return mask
    }

    fun arrival(
        controllerNumber: Int = 0,
        activeGamepadMask: Int = 1,
        kind: String,
        capabilities: String,
        buttons: String
    ): StreamControllerArrival {
        return StreamControllerArrival(
            controllerNumber = controllerNumber,
            activeGamepadMask = activeGamepadMask,
            kind = controllerKind(kind),
            supportedButtons = buttons(buttons),
            capabilities = capabilities(capabilities)
        )
    }

    fun feedback(type: String, args: Map<String, String>): StreamControllerFeedback? {
        fun number(key: String): Int? = args[key]?.trim()?.toIntOrNull()
        return when (type.trim().lowercase()) {
            "rumble" -> {
                val low = number("low") ?: return null
                val high = number("high") ?: return null
                StreamControllerFeedback.Rumble(
                    controllerNumber = 0,
                    lowFrequency = low.coerceIn(0, 0xFFFF),
                    highFrequency = high.coerceIn(0, 0xFFFF)
                )
            }
            "trigger", "triggerrumble" -> {
                val left = number("left") ?: return null
                val right = number("right") ?: return null
                StreamControllerFeedback.TriggerRumble(
                    controllerNumber = 0,
                    leftTrigger = left.coerceIn(0, 0xFFFF),
                    rightTrigger = right.coerceIn(0, 0xFFFF)
                )
            }
            "motion", "motionrequest" -> {
                val motionType = number("motionType") ?: number("type") ?: return null
                val rate = number("rate") ?: return null
                StreamControllerFeedback.MotionRequest(
                    controllerNumber = 0,
                    motionType = motionType.coerceIn(0, 0xFF),
                    reportRateHz = rate.coerceIn(0, 0xFFFF)
                )
            }
            "light", "indicatorlight" -> {
                val r = number("r") ?: return null
                val g = number("g") ?: return null
                val b = number("b") ?: return null
                StreamControllerFeedback.IndicatorLight(
                    controllerNumber = 0,
                    red = r.coerceIn(0, 0xFF),
                    green = g.coerceIn(0, 0xFF),
                    blue = b.coerceIn(0, 0xFF)
                )
            }
            else -> null
        }
    }
}

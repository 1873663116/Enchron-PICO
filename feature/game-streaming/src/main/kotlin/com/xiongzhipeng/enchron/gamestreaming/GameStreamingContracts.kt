package com.xiongzhipeng.enchron.gamestreaming

enum class StreamingInputModality {
    BLUETOOTH_GAMEPAD,
    BLUETOOTH_KEYBOARD_MOUSE,
    HAND_POINTER
}

data class StreamingHostSummary(
    val id: String,
    val displayName: String,
    val paired: Boolean
)

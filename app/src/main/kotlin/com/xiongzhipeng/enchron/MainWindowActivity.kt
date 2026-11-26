package com.xiongzhipeng.enchron

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import com.xiongzhipeng.enchron.gamestreaming.MoonlightSessionState

class MainWindowActivity : SpatialLaunchActivity() {
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val graph = EnchronAppGraph.get(applicationContext)
        if (graph.moonlightCoordinator.state.value.session.state == MoonlightSessionState.STREAMING) {
            if (graph.moonlightCoordinator.inputController.handleKeyEvent(event, window?.decorView)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val graph = EnchronAppGraph.get(applicationContext)
        if (graph.moonlightCoordinator.state.value.session.state == MoonlightSessionState.STREAMING) {
            val isJoystick = (ev.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
                (ev.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            if (isJoystick && graph.moonlightCoordinator.inputController.handleJoystickMotionEvent(ev)) {
                return true
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }
}

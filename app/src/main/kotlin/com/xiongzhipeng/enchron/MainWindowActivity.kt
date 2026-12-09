package com.xiongzhipeng.enchron

import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import com.xiongzhipeng.enchron.gamestreaming.MoonlightSessionState
import com.xiongzhipeng.enchron.medialibrary.DocumentPicker

class MainWindowActivity : SpatialLaunchActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setFormat(PixelFormat.TRANSLUCENT)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window?.decorView?.setBackgroundColor(Color.TRANSPARENT)
    }

    override fun onStop() {
        super.onStop()
        EnchronAppGraph.get(applicationContext).playbackRuntime.flushViewingProgress(isBackground = true)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val graph = EnchronAppGraph.get(applicationContext)
        if (graph.moonlightCoordinator.state.value.session.state == MoonlightSessionState.STREAMING) {
            if (graph.moonlightCoordinator.inputController.handleKeyEvent(event, window?.decorView)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (DocumentPicker.deliver(requestCode, resultCode, data)) return
        super.onActivityResult(requestCode, resultCode, data)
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

package com.xiongzhipeng.enchron

import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import com.xiongzhipeng.enchron.gamestreaming.StreamSpatialInputBridge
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
        if (!StreamSpatialInputBridge.isInstalled()) {
            val graph = EnchronAppGraph.get(applicationContext)
            if (graph.isMoonlightStreamingActive) {
                if (graph.moonlightCoordinator.inputController.handleKeyEvent(event, window?.decorView)) {
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (DocumentPicker.deliver(requestCode, resultCode, data)) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (!StreamSpatialInputBridge.isInstalled()) {
            val graph = EnchronAppGraph.get(applicationContext)
            if (graph.isMoonlightStreamingActive) {
                if (graph.moonlightCoordinator.inputController.handleGenericMotionEvent(ev, window?.decorView)) {
                    return true
                }
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && !StreamSpatialInputBridge.isInstalled()) {
            val graph = EnchronAppGraph.get(applicationContext)
            if (graph.isMoonlightStreamingActive) {
                window?.decorView?.let { graph.moonlightCoordinator.inputController.releasePointerCapture(it) }
                graph.moonlightCoordinator.inputController.releaseAllPressedInputs()
            }
        }
    }
}

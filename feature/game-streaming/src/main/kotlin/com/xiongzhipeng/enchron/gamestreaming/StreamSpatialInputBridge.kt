package com.xiongzhipeng.enchron.gamestreaming

import android.app.Activity
import android.app.Application
import android.content.Context
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.Window
import java.lang.ref.WeakReference

object StreamSpatialInputBridge {
    private val installLock = Any()

    @Volatile
    private var installed: Boolean = false

    @Volatile
    private var activeController: StreamInputController? = null

    @Volatile
    private var streamingActiveProvider: () -> Boolean = { false }

    @Volatile
    private var inputManagerRef: InputManager? = null

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            activeController?.onInputDeviceAdded(deviceId, inputManagerRef)
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            activeController?.onInputDeviceRemoved(deviceId)
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            activeController?.syncConnectedGamepads(inputManagerRef)
        }
    }

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            attachWindowHook(activity)
        }

        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityResumed(activity: Activity) {
            attachWindowHook(activity)
        }

        override fun onActivityPaused(activity: Activity) {
            val controller = activeController ?: return
            val decorView = activity.window?.decorView
            if (decorView != null && runCatching { decorView.hasPointerCapture() }.getOrDefault(false)) {
                controller.releasePointerCapture(decorView)
            }
        }

        override fun onActivityStopped(activity: Activity) {
            val controller = activeController ?: return
            val decorView = activity.window?.decorView
            if (decorView != null && runCatching { decorView.hasPointerCapture() }.getOrDefault(false)) {
                controller.releasePointerCapture(decorView)
            }
            if (streamingActiveProvider() || controller.hasPressedInputsOrCapture()) {
                controller.releaseAllPressedInputs()
            }
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    fun install(
        application: Application,
        inputController: StreamInputController,
        isStreamingActive: () -> Boolean
    ) {
        val managerToSync: InputManager?
        synchronized(installLock) {
            activeController = inputController
            streamingActiveProvider = isStreamingActive
            val inputManager = runCatching {
                application.getSystemService(Context.INPUT_SERVICE) as? InputManager
            }.getOrNull()
            inputManagerRef = inputManager
            managerToSync = inputManager

            if (!installed) {
                application.registerActivityLifecycleCallbacks(lifecycleCallbacks)
                if (inputManager != null) {
                    runCatching {
                        val mainHandler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
                        inputManager.registerInputDeviceListener(inputDeviceListener, mainHandler)
                    }
                }
                installed = true
            }
        }
        inputController.syncConnectedGamepads(managerToSync)
    }

    fun isInstalled(): Boolean = installed

    internal fun attachWindowHook(activity: Activity) {
        val window = activity.window ?: return
        val currentCallback = window.callback
        if (currentCallback != null && currentCallback !is SpatialInputWindowCallback) {
            window.callback = SpatialInputWindowCallback(
                delegate = currentCallback,
                activityRef = WeakReference(activity)
            )
        }
        attachCapturedPointerListener(window)
    }

    private fun attachCapturedPointerListener(window: Window) {
        runCatching {
            val decorView = window.decorView
            decorView.isFocusable = true
            decorView.isFocusableInTouchMode = true
            decorView.setOnCapturedPointerListener { _, event ->
                val controller = activeController
                if (controller != null && event != null && streamingActiveProvider()) {
                    controller.handleCapturedPointerEvent(event)
                } else {
                    false
                }
            }
        }
    }

    internal class SpatialInputWindowCallback(
        private val delegate: Window.Callback,
        private val activityRef: WeakReference<Activity>
    ) : Window.Callback by delegate {

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            val controller = activeController
            if (controller != null && streamingActiveProvider()) {
                val decorView = activityRef.get()?.window?.decorView
                if (controller.handleKeyEvent(event, decorView)) {
                    return true
                }
            }
            return delegate.dispatchKeyEvent(event)
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            val controller = activeController
            if (controller != null && streamingActiveProvider()) {
                val decorView = activityRef.get()?.window?.decorView
                if (controller.handleGenericMotionEvent(event, decorView)) {
                    return true
                }
            }
            return delegate.dispatchGenericMotionEvent(event)
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val controller = activeController
            if (controller != null && streamingActiveProvider()) {
                val decorView = activityRef.get()?.window?.decorView
                if (controller.handleTouchEvent(event, decorView)) {
                    return true
                }
            }
            return delegate.dispatchTouchEvent(event)
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            delegate.onWindowFocusChanged(hasFocus)
            val controller = activeController ?: return
            if (!hasFocus) {
                if (streamingActiveProvider() || controller.hasPressedInputsOrCapture()) {
                    val decorView = activityRef.get()?.window?.decorView
                    if (decorView != null) {
                        controller.releasePointerCapture(decorView)
                    }
                    controller.releaseAllPressedInputs()
                }
            } else {
                activityRef.get()?.window?.let { attachCapturedPointerListener(it) }
            }
        }

        override fun onPointerCaptureChanged(hasCapture: Boolean) {
            activeController?.onPointerCaptureStateChanged(hasCapture)
            delegate.onPointerCaptureChanged(hasCapture)
        }

        override fun onProvideKeyboardShortcuts(
            data: MutableList<KeyboardShortcutGroup>?,
            menu: Menu?,
            deviceId: Int
        ) {
            delegate.onProvideKeyboardShortcuts(data, menu, deviceId)
        }
    }
}

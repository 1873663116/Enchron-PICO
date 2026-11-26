package com.xiongzhipeng.enchron.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class DebugCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val verb = intent.getStringExtra("verb") ?: "ping"
        val payload = intent.getStringExtra("payload")
        val snapshot = DebugProbeServer.handleCommand(verb, payload)
        Log.i("EnchronDebugProbe", "CMD_RESULT=$snapshot")
    }
}

package com.xiongzhipeng.enchron.debug

import com.xiongzhipeng.enchron.playback.PresentationTransitionObserver
import org.json.JSONArray
import org.json.JSONObject

object DebugTransitionTraceRing : PresentationTransitionObserver {
    private const val CAPACITY = 2048
    private val lock = Any()
    private val entries = ArrayDeque<JSONObject>(CAPACITY)
    private var armed: Boolean = false
    private var sequence: Long = 0L

    fun arm(): JSONObject = synchronized(lock) {
        entries.clear()
        sequence = 0L
        armed = true
        JSONObject().put("armed", true).put("capacity", CAPACITY)
    }

    fun disarm(): JSONObject = synchronized(lock) {
        armed = false
        snapshotLocked()
    }

    override fun onTransition(fromPresentation: String, toPresentation: String, stage: String, detail: String) {
        synchronized(lock) {
            if (!armed) return
            if (entries.size >= CAPACITY) {
                entries.removeFirst()
            }
            sequence++
            entries.addLast(
                JSONObject()
                    .put("seq", sequence)
                    .put("timestampMs", System.currentTimeMillis())
                    .put("fromPresentation", fromPresentation)
                    .put("toPresentation", toPresentation)
                    .put("stage", stage)
                    .put("detail", detail)
            )
        }
    }

    fun snapshot(): JSONObject = synchronized(lock) {
        snapshotLocked()
    }

    private fun snapshotLocked(): JSONObject {
        val arr = JSONArray()
        for (item in entries) {
            arr.put(item)
        }
        return JSONObject()
            .put("armed", armed)
            .put("count", entries.size)
            .put("sequence", sequence)
            .put("events", arr)
    }
}

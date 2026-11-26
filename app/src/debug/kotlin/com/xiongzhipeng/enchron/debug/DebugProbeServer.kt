package com.xiongzhipeng.enchron.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.util.Log
import com.xiongzhipeng.enchron.BuildConfig
import com.xiongzhipeng.enchron.nativemedia.NativeMediaRuntime
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

object DebugProbeServer {
    private const val TAG = "EnchronDebugProbe"
    const val PORT: Int = 18765

    @Volatile
    private var started: Boolean = false
    private val resetCounter = AtomicInteger(0)
    private val lastCommand = AtomicReference("none")
    private val containerState = AtomicReference("browse_window")

    fun startIfNeeded(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            val appContext = context.applicationContext
            thread(isDaemon = true, name = "EnchronDebugProbeServer") {
                runServerLoop(appContext)
            }
        }
    }

    fun handleCommand(verb: String, payload: String?): JSONObject {
        lastCommand.set(verb)
        when (verb) {
            "resetState" -> {
                resetCounter.incrementAndGet()
                containerState.set("browse_window")
            }
            "setContainerState" -> {
                if (!payload.isNullOrBlank()) {
                    containerState.set(payload)
                }
            }
        }
        return buildSnapshot()
    }

    fun buildSnapshot(): JSONObject {
        val root = JSONObject()
        root.put("applicationId", BuildConfig.APPLICATION_ID)
        root.put("buildType", BuildConfig.BUILD_TYPE)
        root.put("versionName", BuildConfig.VERSION_NAME)
        root.put("containerState", containerState.get())
        root.put("resetCount", resetCounter.get())
        root.put("lastCommand", lastCommand.get())

        val nativeObj = JSONObject()
        try {
            val versions = NativeMediaRuntime.probeVersions()
            nativeObj.put("loaded", true)
            nativeObj.put("ffmpeg", versions.ffmpeg)
            nativeObj.put("libass", versions.libass)
            nativeObj.put("freetype", versions.freetype)
            nativeObj.put("harfbuzz", versions.harfbuzz)
            nativeObj.put("libbluray", versions.libbluray)
            nativeObj.put("libsmb2Ready", versions.libsmb2Ready)
            nativeObj.put("openssl", versions.openssl)
            nativeObj.put("opus", versions.opus)
            nativeObj.put("moonlightCoreReady", versions.moonlightCoreReady)
        } catch (t: Throwable) {
            nativeObj.put("loaded", false)
            nativeObj.put("error", t.message ?: t.javaClass.name)
        }
        root.put("nativeLibraries", nativeObj)
        return root
    }

    private fun runServerLoop(context: Context) {
        try {
            val server = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
            Log.i(TAG, "DebugProbeServer listening on 127.0.0.1:$PORT for ${context.packageName}")
            while (true) {
                val client = server.accept()
                thread(isDaemon = true) {
                    serveClient(client)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "DebugProbeServer stopped: ${t.message}", t)
            started = false
        }
    }

    private fun serveClient(socket: Socket) {
        socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(" ").getOrNull(1).orEmpty()
            val bodyJson = when {
                path.startsWith("/command") -> {
                    val query = path.substringAfter("?", "")
                    val params = query.split("&")
                        .mapNotNull { kv ->
                            val idx = kv.indexOf('=')
                            if (idx <= 0) null else kv.substring(0, idx) to kv.substring(idx + 1)
                        }
                        .toMap()
                    val verb = params["verb"] ?: "ping"
                    handleCommand(verb, params["payload"])
                }
                else -> buildSnapshot()
            }
            val bytes = bodyJson.toString(2).toByteArray(StandardCharsets.UTF_8)
            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = s.getOutputStream()
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.write(bytes)
            out.flush()
        }
    }
}

class DebugProbeInitProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.let { DebugProbeServer.startIfNeeded(it) }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

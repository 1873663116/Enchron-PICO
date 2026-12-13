package com.xiongzhipeng.enchron.nativemedia

data class NativeLibraryVersions(
    val ffmpeg: String,
    val libass: String,
    val freetype: String,
    val harfbuzz: String,
    val libbluray: String,
    val libsmb2Ready: Boolean,
    val openssl: String,
    val opus: String,
    val moonlightCoreReady: Boolean
)

object NativeMediaRuntime {
    @Volatile
    private var loaded: Boolean = false

    fun isLoaded(): Boolean = loaded

    fun ensureLoaded() {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary("enchron_native")
                    loaded = true
                }
            }
        }
    }

    fun probeVersions(): NativeLibraryVersions {
        ensureLoaded()
        val raw = nativeProbeVersions()
        val map = raw.lines()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1)
            }
            .toMap()
        return NativeLibraryVersions(
            ffmpeg = map["ffmpeg"].orEmpty(),
            libass = map["libass"].orEmpty(),
            freetype = map["freetype"].orEmpty(),
            harfbuzz = map["harfbuzz"].orEmpty(),
            libbluray = map["libbluray"].orEmpty(),
            libsmb2Ready = map["libsmb2"] == "ready",
            openssl = map["openssl"].orEmpty(),
            opus = map["opus"].orEmpty(),
            moonlightCoreReady = map["moonlight"] == "ready"
        )
    }

    private external fun nativeProbeVersions(): String
}

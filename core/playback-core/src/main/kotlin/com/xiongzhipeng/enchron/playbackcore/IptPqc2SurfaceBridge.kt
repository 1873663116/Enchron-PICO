package com.xiongzhipeng.enchron.playbackcore

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.media.Image
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow

enum class BridgeShaderColorMode(internal val shaderId: Int) {
    IPT_PQ_C2(0),
    HDR10_PQ(1),
    HLG(2),
    SDR_BT709(3)
}

object IptPqc2ColorMath {
    const val KR_BT709: Float = 0.2126f
    const val KB_BT709: Float = 0.0722f
    const val KR_BT2020: Float = 0.2627f
    const val KB_BT2020: Float = 0.0593f
    const val KR_BT601: Float = 0.2990f
    const val KB_BT601: Float = 0.1140f

    private const val PQ_M1: Double = 2610.0 / 16384.0
    private const val PQ_M2: Double = 2523.0 / 32.0
    private const val PQ_C1: Double = 3424.0 / 4096.0
    private const val PQ_C2: Double = 2413.0 / 128.0
    private const val PQ_C3: Double = 2392.0 / 128.0

    val IPT_C2_TO_LMS_PQ_COLUMN_MAJOR: FloatArray = floatArrayOf(
        1.0f, 1.0f, 1.0f,
        799.0f / 8192.0f, -933.0f / 8192.0f, 267.0f / 8192.0f,
        1681.0f / 8192.0f, 1091.0f / 8192.0f, -5545.0f / 8192.0f
    )

    val LMS_TO_BT709_LINEAR_COLUMN_MAJOR: FloatArray = floatArrayOf(
        6.17336274f, -1.32431150f, -0.01181690f,
        -5.32038057f, 2.56022642f, -0.26467203f,
        0.14701783f, -0.23591492f, 1.27648894f
    )

    val BT2020_TO_BT709_LINEAR_COLUMN_MAJOR: FloatArray = floatArrayOf(
        1.6604910f, -0.1245505f, -0.0181508f,
        -0.5876411f, 1.1328999f, -0.1005789f,
        -0.0728499f, -0.0083494f, 1.1187297f
    )

    fun lumaCoefficientsForColorStandard(colorStandard: Int): Pair<Float, Float> {
        return when (colorStandard) {
            MediaFormat.COLOR_STANDARD_BT709 -> KR_BT709 to KB_BT709
            MediaFormat.COLOR_STANDARD_BT2020 -> KR_BT2020 to KB_BT2020
            MediaFormat.COLOR_STANDARD_BT601_NTSC,
            MediaFormat.COLOR_STANDARD_BT601_PAL -> KR_BT601 to KB_BT601
            else -> KR_BT601 to KB_BT601
        }
    }

    fun isLimitedColorRange(colorRange: Int): Boolean {
        return when (colorRange) {
            MediaFormat.COLOR_RANGE_FULL -> false
            MediaFormat.COLOR_RANGE_LIMITED -> true
            else -> true
        }
    }

    fun rgbToYuvColumnMajor(kr: Float, kb: Float): FloatArray {
        val kg = 1.0f - kr - kb
        val uScale = 0.5f / (1.0f - kb)
        val vScale = 0.5f / (1.0f - kr)
        return floatArrayOf(
            kr, -kr * uScale, 0.5f,
            kg, -kg * uScale, -kg * vScale,
            kb, 0.5f, -kb * vScale
        )
    }

    fun yuvToRgbColumnMajor(kr: Float, kb: Float): FloatArray {
        val kg = 1.0f - kr - kb
        return floatArrayOf(
            1.0f, 1.0f, 1.0f,
            0.0f, -2.0f * kb * (1.0f - kb) / kg, 2.0f * (1.0f - kb),
            2.0f * (1.0f - kr), -2.0f * kr * (1.0f - kr) / kg, 0.0f
        )
    }

    fun mulMat3Vec3ColumnMajor(m: FloatArray, x: Float, y: Float, z: Float): FloatArray {
        return floatArrayOf(
            m[0] * x + m[3] * y + m[6] * z,
            m[1] * x + m[4] * y + m[7] * z,
            m[2] * x + m[5] * y + m[8] * z
        )
    }

    fun mulMat3Mat3ColumnMajor(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (col in 0 until 3) {
            val b0 = b[col * 3]
            val b1 = b[col * 3 + 1]
            val b2 = b[col * 3 + 2]
            out[col * 3] = a[0] * b0 + a[3] * b1 + a[6] * b2
            out[col * 3 + 1] = a[1] * b0 + a[4] * b1 + a[7] * b2
            out[col * 3 + 2] = a[2] * b0 + a[5] * b1 + a[8] * b2
        }
        return out
    }

    fun pqEotf(v: Float): Float {
        val clamped = v.coerceIn(0.0f, 1.0f).toDouble()
        if (clamped <= 0.0) return 0.0f
        val vp = clamped.pow(1.0 / PQ_M2)
        val num = max(vp - PQ_C1, 0.0)
        val den = max(PQ_C2 - PQ_C3 * vp, 1e-6)
        return (num / den).pow(1.0 / PQ_M1).toFloat()
    }

    fun rec709Oetf(x: Float): Float {
        val clamped = x.coerceIn(0.0f, 1.0f).toDouble()
        return if (clamped < 0.018) {
            (4.5 * clamped).toFloat()
        } else {
            (1.099 * clamped.pow(0.45) - 0.099).toFloat()
        }
    }

    fun decodeP010Sample(lowByte: Int, highByte: Int): Float {
        val lo = lowByte and 0xFF
        val hi = highByte and 0xFF
        return (hi * 256 + lo) / 65535.0f
    }

    fun hlgInvOetf(e: Float): Float {
        val clamped = e.coerceIn(0.0f, 1.0f).toDouble()
        return if (clamped <= 0.5) {
            ((clamped * clamped) / 3.0).toFloat()
        } else {
            ((exp((clamped - 0.55991073) / 0.17883277) + 0.28466892) / 12.0).toFloat()
        }
    }

    fun bt2020PqYuvToSdrRgb(
        yNorm: Float,
        uNorm: Float,
        vNorm: Float,
        limitedRange: Boolean = true
    ): FloatArray {
        val y = if (limitedRange) (yNorm * 255.0f - 16.0f) / 219.0f else yNorm
        val u = if (limitedRange) (uNorm * 255.0f - 128.0f) / 224.0f else uNorm - 0.5f
        val v = if (limitedRange) (vNorm * 255.0f - 128.0f) / 224.0f else vNorm - 0.5f
        val rPrime = (y + 1.4746f * v).coerceIn(0.0f, 1.0f)
        val gPrime = (y - 0.16455313f * u - 0.57135314f * v).coerceIn(0.0f, 1.0f)
        val bPrime = (y + 1.8814f * u).coerceIn(0.0f, 1.0f)
        val scale = 10000.0f / 203.0f
        val r2020 = pqEotf(rPrime) * scale
        val g2020 = pqEotf(gPrime) * scale
        val b2020 = pqEotf(bPrime) * scale
        val rgb709 = mulMat3Vec3ColumnMajor(BT2020_TO_BT709_LINEAR_COLUMN_MAJOR, r2020, g2020, b2020)
        return toneMapAndEncodeBt709(rgb709[0], rgb709[1], rgb709[2])
    }

    fun bt2020HlgYuvToSdrRgb(
        yNorm: Float,
        uNorm: Float,
        vNorm: Float,
        limitedRange: Boolean = true
    ): FloatArray {
        val y = if (limitedRange) (yNorm * 255.0f - 16.0f) / 219.0f else yNorm
        val u = if (limitedRange) (uNorm * 255.0f - 128.0f) / 224.0f else uNorm - 0.5f
        val v = if (limitedRange) (vNorm * 255.0f - 128.0f) / 224.0f else vNorm - 0.5f
        val rPrime = (y + 1.4746f * v).coerceIn(0.0f, 1.0f)
        val gPrime = (y - 0.16455313f * u - 0.57135314f * v).coerceIn(0.0f, 1.0f)
        val bPrime = (y + 1.8814f * u).coerceIn(0.0f, 1.0f)
        val rHlg = hlgInvOetf(rPrime)
        val gHlg = hlgInvOetf(gPrime)
        val bHlg = hlgInvOetf(bPrime)
        val ys = max(KR_BT2020 * rHlg + 0.6780f * gHlg + KB_BT2020 * bHlg, 1e-6f)
        val ootfGain = ys.toDouble().pow(0.2).toFloat() * 3.0f
        val rgb709 = mulMat3Vec3ColumnMajor(
            BT2020_TO_BT709_LINEAR_COLUMN_MAJOR,
            rHlg * ootfGain,
            gHlg * ootfGain,
            bHlg * ootfGain
        )
        return toneMapAndEncodeBt709(rgb709[0], rgb709[1], rgb709[2])
    }

    fun bt709SdrYuvToRgb(
        yNorm: Float,
        uNorm: Float,
        vNorm: Float,
        limitedRange: Boolean = true
    ): FloatArray {
        val y = if (limitedRange) (yNorm * 255.0f - 16.0f) / 219.0f else yNorm
        val u = if (limitedRange) (uNorm * 255.0f - 128.0f) / 224.0f else uNorm - 0.5f
        val v = if (limitedRange) (vNorm * 255.0f - 128.0f) / 224.0f else vNorm - 0.5f
        return floatArrayOf(
            (y + 1.5748f * v).coerceIn(0.0f, 1.0f),
            (y - 0.18732427f * u - 0.46812427f * v).coerceIn(0.0f, 1.0f),
            (y + 1.8556f * u).coerceIn(0.0f, 1.0f)
        )
    }

    private fun toneMapAndEncodeBt709(rLin: Float, gLin: Float, bLin: Float): FloatArray {
        val rPos = max(rLin, 0.0f)
        val gPos = max(gLin, 0.0f)
        val bPos = max(bLin, 0.0f)
        val lum = max(0.2126f * rPos + 0.7152f * gPos + 0.0722f * bPos, 1e-6f)
        val mappedLum = lum * (1.0f + lum / 16.0f) / (1.0f + lum)
        val gain = mappedLum / lum
        return floatArrayOf(
            rec709Oetf((rPos * gain).coerceIn(0.0f, 1.0f)),
            rec709Oetf((gPos * gain).coerceIn(0.0f, 1.0f)),
            rec709Oetf((bPos * gain).coerceIn(0.0f, 1.0f))
        )
    }

    fun iptPqc2ToSdrRgb(
        iRaw: Float,
        pRaw: Float,
        tRaw: Float,
        reshapeC0: Float = 0.0f,
        reshapeC1: Float = 1.0f
    ): FloatArray {
        return iptCenteredToSdrRgb(
            iValue = iRaw,
            pCentered = pRaw - 0.5f,
            tCentered = tRaw - 0.5f,
            reshapeC0 = reshapeC0,
            reshapeC1 = reshapeC1
        )
    }

    fun sampledExternalRgbToSdrRgb(
        r: Float,
        g: Float,
        b: Float,
        kr: Float = KR_BT601,
        kb: Float = KB_BT601,
        limitedRange: Boolean = true,
        reshapeC0: Float = 0.0f,
        reshapeC1: Float = 1.0f
    ): FloatArray {
        val rgbToYuv = rgbToYuvColumnMajor(kr, kb)
        val yuv = mulMat3Vec3ColumnMajor(rgbToYuv, r, g, b)
        val iVal = if (limitedRange) (yuv[0] * 219.0f + 16.0f) / 255.0f else yuv[0]
        val pVal = if (limitedRange) yuv[1] * (224.0f / 255.0f) else yuv[1]
        val tVal = if (limitedRange) yuv[2] * (224.0f / 255.0f) else yuv[2]
        return iptCenteredToSdrRgb(
            iValue = iVal,
            pCentered = pVal,
            tCentered = tVal,
            reshapeC0 = reshapeC0,
            reshapeC1 = reshapeC1
        )
    }

    private fun iptCenteredToSdrRgb(
        iValue: Float,
        pCentered: Float,
        tCentered: Float,
        reshapeC0: Float,
        reshapeC1: Float
    ): FloatArray {
        val reshapedI = (reshapeC0 + reshapeC1 * iValue).coerceIn(0.0f, 1.0f)
        val lmsPq = mulMat3Vec3ColumnMajor(IPT_C2_TO_LMS_PQ_COLUMN_MAJOR, reshapedI, pCentered, tCentered)
        val lmsLin0 = pqEotf(lmsPq[0])
        val lmsLin1 = pqEotf(lmsPq[1])
        val lmsLin2 = pqEotf(lmsPq[2])
        val rgbLinRaw = mulMat3Vec3ColumnMajor(LMS_TO_BT709_LINEAR_COLUMN_MAJOR, lmsLin0, lmsLin1, lmsLin2)
        val scale = 10000.0f / 203.0f
        return toneMapAndEncodeBt709(
            rgbLinRaw[0] * scale,
            rgbLinRaw[1] * scale,
            rgbLinRaw[2] * scale
        )
    }
}

class IptPqc2SurfaceBridge(
    initialOutputSurface: Surface,
    width: Int,
    height: Int
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val glThread = HandlerThread("EnchronIptPqc2Gl").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglConfig: EGLConfig? = null

    private var oesTextureId: Int = 0
    private var programId: Int = 0
    private var aPositionLoc: Int = -1
    private var aTexCoordLoc: Int = -1
    private var uTexMatrixLoc: Int = -1
    private var uTextureLoc: Int = -1
    private var uRgbToYuvLoc: Int = -1
    private var uIptToLmsLoc: Int = -1
    private var uLmsToBt709Loc: Int = -1
    private var uLimitedRangeLoc: Int = -1
    private var uReshapeC0Loc: Int = -1
    private var uReshapeC1Loc: Int = -1

    private val yuvTextureIds = IntArray(3)
    private var yuvProgramId: Int = 0
    private var yuvAPositionLoc: Int = -1
    private var yuvATexCoordLoc: Int = -1
    private var yuvUTexYLoc: Int = -1
    private var yuvUTexULoc: Int = -1
    private var yuvUTexVLoc: Int = -1
    private var yuvUIsP010Loc: Int = -1
    private var yuvUColorModeLoc: Int = -1
    private var yuvULimitedRangeLoc: Int = -1
    private var yuvUReshapeC0Loc: Int = -1
    private var yuvUReshapeC1Loc: Int = -1
    private var yuvUIptToLmsLoc: Int = -1
    private var yuvULmsToBt709Loc: Int = -1
    private var yuvUBt2020ToBt709Loc: Int = -1

    private var texYWidth: Int = 0
    private var texYHeight: Int = 0
    private var texYFormat: Int = 0
    private var texUWidth: Int = 0
    private var texUHeight: Int = 0
    private var texUFormat: Int = 0
    private var texVWidth: Int = 0
    private var texVHeight: Int = 0
    private var texVFormat: Int = 0

    private val imageUploadLock = Any()
    private val firstImageLogged = AtomicBoolean(false)
    private var yUploadBuf: ByteBuffer? = null
    private var uvUploadBuf: ByteBuffer? = null
    private var uUploadBuf: ByteBuffer? = null
    private var vUploadBuf: ByteBuffer? = null
    private var scratchRowBytes: ByteArray = ByteArray(0)

    private var surfaceTexture: SurfaceTexture? = null
    private var createdInputSurface: Surface? = null

    private var surfaceWidth: Int = width.coerceAtLeast(1)
    private var surfaceHeight: Int = height.coerceAtLeast(1)
    private var rgbToYuvMatrix: FloatArray = IptPqc2ColorMath.rgbToYuvColumnMajor(
        IptPqc2ColorMath.KR_BT601,
        IptPqc2ColorMath.KB_BT601
    )
    private var limitedRange: Boolean = true
    private var reshapeC0: Float = 0.0f
    private var reshapeC1: Float = 1.0f
    private var colorUniformsDirty: Boolean = true

    private val stMatrix = FloatArray(16)
    private val surfaceDimQuery = IntArray(1)
    private val quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_VERTICES)
            position(0)
        }

    val inputSurface: Surface

    init {
        val initLatch = CountDownLatch(1)
        val initError = AtomicReference<Throwable?>(null)
        val posted = glHandler.post {
            try {
                initializeGl(initialOutputSurface)
            } catch (t: Throwable) {
                initError.set(t)
                releaseGlResources()
            } finally {
                initLatch.countDown()
            }
        }
        if (!posted) {
            closed.set(true)
            glThread.quitSafely()
            throw IllegalStateException("Failed to schedule GL initialization for IptPqc2SurfaceBridge")
        }
        val completed = runCatching {
            initLatch.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        val failure = initError.get()
        if (!completed || failure != null || createdInputSurface == null) {
            closed.set(true)
            glHandler.post { releaseGlResources() }
            glThread.quitSafely()
            val message = if (!completed) {
                "Timed out initializing IptPqc2SurfaceBridge EGL context"
            } else {
                "Failed to initialize IptPqc2SurfaceBridge"
            }
            throw IllegalStateException(message, failure)
        }
        inputSurface = createdInputSurface!!
    }

    fun updateVideoSize(width: Int, height: Int) {
        if (closed.get()) return
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        glHandler.post {
            if (closed.get()) return@post
            surfaceWidth = safeW
            surfaceHeight = safeH
            surfaceTexture?.setDefaultBufferSize(safeW, safeH)
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
                val vw = querySurfaceDim(EGL14.EGL_WIDTH, safeW)
                val vh = querySurfaceDim(EGL14.EGL_HEIGHT, safeH)
                GLES20.glViewport(0, 0, vw, vh)
            }
        }
    }

    fun updateInputColorFormat(colorStandard: Int, colorRange: Int) {
        if (closed.get()) return
        val (kr, kb) = IptPqc2ColorMath.lumaCoefficientsForColorStandard(colorStandard)
        val matrix = IptPqc2ColorMath.rgbToYuvColumnMajor(kr, kb)
        val limited = IptPqc2ColorMath.isLimitedColorRange(colorRange)
        glHandler.post {
            if (closed.get()) return@post
            rgbToYuvMatrix = matrix
            limitedRange = limited
            colorUniformsDirty = true
        }
    }

    fun updateReshapeLinear(c0: Float, c1: Float) {
        if (closed.get()) return
        glHandler.post {
            if (closed.get()) return@post
            reshapeC0 = c0
            reshapeC1 = c1
            colorUniformsDirty = true
        }
    }

    fun setOutputSurface(newOutputSurface: Surface): Boolean {
        if (closed.get() || !newOutputSurface.isValid) return false
        if (Thread.currentThread() === glThread) {
            return swapOutputSurfaceOnGlThread(newOutputSurface)
        }
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val posted = glHandler.post {
            try {
                result.set(swapOutputSurfaceOnGlThread(newOutputSurface))
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return false
        return runCatching {
            latch.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS) && result.get()
        }.getOrDefault(false)
    }

    fun renderOutputImage(
        image: Image,
        colorMode: BridgeShaderColorMode,
        isFullRange: Boolean,
        presentationTimeNs: Long
    ): Boolean {
        if (closed.get()) return false
        synchronized(imageUploadLock) {
            if (closed.get()) return false
            val format = image.format
            val isP010 = format == ImageFormat.YCBCR_P010
            val isYuv420 = format == ImageFormat.YUV_420_888
            if (!isP010 && !isYuv420) return false
            val planes = image.planes
            if (planes.size < 3) return false
            val p0 = planes[0]
            val p1 = planes[1]
            val p2 = planes[2]
            if (firstImageLogged.compareAndSet(false, true)) {
                runCatching {
                    Log.i(
                        "EnchronVideoDecoder",
                        "P010/YUV bridge frame format=$format ${image.width}x${image.height} p0Stride=${p0.pixelStride}/${p0.rowStride} p1Stride=${p1.pixelStride}/${p1.rowStride} mode=$colorMode fullRange=$isFullRange"
                    )
                }
            }
            val crop = runCatching { image.cropRect }.getOrNull()
            val cropLeft = (crop?.left ?: 0).coerceAtLeast(0) and 1.inv()
            val cropTop = (crop?.top ?: 0).coerceAtLeast(0) and 1.inv()
            val activeWidth = (crop?.width()?.takeIf { it > 0 } ?: image.width)
                .coerceAtMost(image.width - cropLeft)
                .coerceAtLeast(1)
            val activeHeight = (crop?.height()?.takeIf { it > 0 } ?: image.height)
                .coerceAtMost(image.height - cropTop)
                .coerceAtLeast(1)
            val chromaWidth = ((activeWidth + 1) / 2).coerceAtLeast(1)
            val chromaHeight = ((activeHeight + 1) / 2).coerceAtLeast(1)

            val yBuffer: ByteBuffer
            val uvOrUBuffer: ByteBuffer
            val vBuffer: ByteBuffer?
            if (isP010) {
                yBuffer = ensureDirectBuffer(yUploadBuf, activeWidth * activeHeight * 2).also { yUploadBuf = it }
                uvOrUBuffer = ensureDirectBuffer(uvUploadBuf, chromaWidth * chromaHeight * 4).also { uvUploadBuf = it }
                vBuffer = null
                copyP010YPlane(p0, cropLeft, cropTop, activeWidth, activeHeight, yBuffer)
                copyP010UvPlanes(p1, p2, cropLeft / 2, cropTop / 2, chromaWidth, chromaHeight, uvOrUBuffer)
            } else {
                yBuffer = ensureDirectBuffer(yUploadBuf, activeWidth * activeHeight).also { yUploadBuf = it }
                uvOrUBuffer = ensureDirectBuffer(uUploadBuf, chromaWidth * chromaHeight).also { uUploadBuf = it }
                vBuffer = ensureDirectBuffer(vUploadBuf, chromaWidth * chromaHeight).also { vUploadBuf = it }
                copyBytePlane(p0, cropLeft, cropTop, activeWidth, activeHeight, yBuffer)
                copyBytePlane(p1, cropLeft / 2, cropTop / 2, chromaWidth, chromaHeight, uvOrUBuffer)
                copyBytePlane(p2, cropLeft / 2, cropTop / 2, chromaWidth, chromaHeight, vBuffer)
            }

            if (Thread.currentThread() === glThread) {
                return renderYuvBuffersOnGlThread(
                    isP010 = isP010,
                    activeWidth = activeWidth,
                    activeHeight = activeHeight,
                    chromaWidth = chromaWidth,
                    chromaHeight = chromaHeight,
                    yBuffer = yBuffer,
                    uvOrUBuffer = uvOrUBuffer,
                    vBuffer = vBuffer,
                    colorMode = colorMode,
                    isFullRange = isFullRange,
                    presentationTimeNs = presentationTimeNs
                )
            }
            val latch = CountDownLatch(1)
            val result = AtomicBoolean(false)
            val posted = glHandler.post {
                try {
                    result.set(
                        renderYuvBuffersOnGlThread(
                            isP010 = isP010,
                            activeWidth = activeWidth,
                            activeHeight = activeHeight,
                            chromaWidth = chromaWidth,
                            chromaHeight = chromaHeight,
                            yBuffer = yBuffer,
                            uvOrUBuffer = uvOrUBuffer,
                            vBuffer = vBuffer,
                            colorMode = colorMode,
                            isFullRange = isFullRange,
                            presentationTimeNs = presentationTimeNs
                        )
                    )
                } finally {
                    latch.countDown()
                }
            }
            if (!posted) return false
            return runCatching {
                latch.await(FRAME_UPLOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS) && result.get()
            }.getOrDefault(false)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (Thread.currentThread() === glThread) {
            releaseGlResources()
            glThread.quitSafely()
            return
        }
        val latch = CountDownLatch(1)
        val posted = glHandler.post {
            try {
                releaseGlResources()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            runCatching { latch.await(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        }
        glThread.quitSafely()
        runCatching { glThread.join(1_000L) }
    }

    private fun initializeGl(initialOutputSurface: Surface) {
        require(initialOutputSurface.isValid) { "Initial output surface is not valid" }
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "EGL14.eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL14.eglInitialize failed" }
        eglDisplay = display

        val (config, context) = createEglConfigAndContext(display)
        eglConfig = config
        eglContext = context

        val windowSurface = EGL14.eglCreateWindowSurface(
            display,
            config,
            initialOutputSurface,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        check(windowSurface != EGL14.EGL_NO_SURFACE) { "EGL14.eglCreateWindowSurface failed" }
        eglSurface = windowSurface

        check(EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)) {
            "EGL14.eglMakeCurrent failed"
        }

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        check(oesTextureId != 0) { "GLES20.glGenTextures failed" }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )

        programId = buildProgram(VERTEX_SHADER_SOURCE, FRAGMENT_SHADER_SOURCE)
        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix")
        uTextureLoc = GLES20.glGetUniformLocation(programId, "uTexture")
        uRgbToYuvLoc = GLES20.glGetUniformLocation(programId, "uRgbToYuv")
        uIptToLmsLoc = GLES20.glGetUniformLocation(programId, "uIptToLms")
        uLmsToBt709Loc = GLES20.glGetUniformLocation(programId, "uLmsToBt709")
        uLimitedRangeLoc = GLES20.glGetUniformLocation(programId, "uLimitedRange")
        uReshapeC0Loc = GLES20.glGetUniformLocation(programId, "uReshapeC0")
        uReshapeC1Loc = GLES20.glGetUniformLocation(programId, "uReshapeC1")

        GLES20.glUseProgram(programId)
        GLES20.glUniform1i(uTextureLoc, 0)
        GLES20.glUniformMatrix3fv(
            uIptToLmsLoc,
            1,
            false,
            IptPqc2ColorMath.IPT_C2_TO_LMS_PQ_COLUMN_MAJOR,
            0
        )
        GLES20.glUniformMatrix3fv(
            uLmsToBt709Loc,
            1,
            false,
            IptPqc2ColorMath.LMS_TO_BT709_LINEAR_COLUMN_MAJOR,
            0
        )
        uploadMutableColorUniforms()

        GLES20.glGenTextures(3, yuvTextureIds, 0)
        for (texId in yuvTextureIds) {
            check(texId != 0) { "GLES20.glGenTextures failed for YUV bridge" }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        yuvProgramId = buildProgram(YUV_VERTEX_SHADER_SOURCE, YUV_FRAGMENT_SHADER_SOURCE)
        yuvAPositionLoc = GLES20.glGetAttribLocation(yuvProgramId, "aPosition")
        yuvATexCoordLoc = GLES20.glGetAttribLocation(yuvProgramId, "aTexCoord")
        yuvUTexYLoc = GLES20.glGetUniformLocation(yuvProgramId, "uTexY")
        yuvUTexULoc = GLES20.glGetUniformLocation(yuvProgramId, "uTexU")
        yuvUTexVLoc = GLES20.glGetUniformLocation(yuvProgramId, "uTexV")
        yuvUIsP010Loc = GLES20.glGetUniformLocation(yuvProgramId, "uIsP010")
        yuvUColorModeLoc = GLES20.glGetUniformLocation(yuvProgramId, "uColorMode")
        yuvULimitedRangeLoc = GLES20.glGetUniformLocation(yuvProgramId, "uLimitedRange")
        yuvUReshapeC0Loc = GLES20.glGetUniformLocation(yuvProgramId, "uReshapeC0")
        yuvUReshapeC1Loc = GLES20.glGetUniformLocation(yuvProgramId, "uReshapeC1")
        yuvUIptToLmsLoc = GLES20.glGetUniformLocation(yuvProgramId, "uIptToLms")
        yuvULmsToBt709Loc = GLES20.glGetUniformLocation(yuvProgramId, "uLmsToBt709")
        yuvUBt2020ToBt709Loc = GLES20.glGetUniformLocation(yuvProgramId, "uBt2020ToBt709")

        GLES20.glUseProgram(yuvProgramId)
        GLES20.glUniform1i(yuvUTexYLoc, 0)
        GLES20.glUniform1i(yuvUTexULoc, 1)
        GLES20.glUniform1i(yuvUTexVLoc, 2)
        GLES20.glUniformMatrix3fv(
            yuvUIptToLmsLoc,
            1,
            false,
            IptPqc2ColorMath.IPT_C2_TO_LMS_PQ_COLUMN_MAJOR,
            0
        )
        GLES20.glUniformMatrix3fv(
            yuvULmsToBt709Loc,
            1,
            false,
            IptPqc2ColorMath.LMS_TO_BT709_LINEAR_COLUMN_MAJOR,
            0
        )
        GLES20.glUniformMatrix3fv(
            yuvUBt2020ToBt709Loc,
            1,
            false,
            IptPqc2ColorMath.BT2020_TO_BT709_LINEAR_COLUMN_MAJOR,
            0
        )
        GLES20.glUseProgram(programId)

        val st = SurfaceTexture(oesTextureId)
        st.setDefaultBufferSize(surfaceWidth, surfaceHeight)
        st.setOnFrameAvailableListener({ renderAvailableFrame() }, glHandler)
        surfaceTexture = st
        createdInputSurface = Surface(st)
    }

    private fun createEglConfigAndContext(display: EGLDisplay): Pair<EGLConfig, EGLContext> {
        val gles3Attempt = tryCreateConfigAndContext(
            display = display,
            renderableType = EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            clientVersion = 3
        )
        if (gles3Attempt != null) return gles3Attempt
        val gles2Attempt = tryCreateConfigAndContext(
            display = display,
            renderableType = EGL14.EGL_OPENGL_ES2_BIT,
            clientVersion = 2
        )
        return checkNotNull(gles2Attempt) { "Unable to create EGL GLES 3 or GLES 2 context" }
    }

    private fun tryCreateConfigAndContext(
        display: EGLDisplay,
        renderableType: Int,
        clientVersion: Int
    ): Pair<EGLConfig, EGLContext>? {
        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, renderableType,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0)) {
            return null
        }
        val config = configs[0] ?: return null
        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, clientVersion,
            EGL14.EGL_NONE
        )
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) {
            return null
        }
        return config to context
    }

    private fun swapOutputSurfaceOnGlThread(newOutputSurface: Surface): Boolean {
        if (closed.get() || !newOutputSurface.isValid) return false
        val display = eglDisplay
        val context = eglContext
        val config = eglConfig
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT || config == null) {
            return false
        }
        EGL14.eglMakeCurrent(
            display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT
        )
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, eglSurface)
            eglSurface = EGL14.EGL_NO_SURFACE
        }
        val newEglSurface = runCatching {
            EGL14.eglCreateWindowSurface(
                display,
                config,
                newOutputSurface,
                intArrayOf(EGL14.EGL_NONE),
                0
            )
        }.getOrDefault(EGL14.EGL_NO_SURFACE)
        if (newEglSurface == EGL14.EGL_NO_SURFACE) {
            return false
        }
        if (!EGL14.eglMakeCurrent(display, newEglSurface, newEglSurface, context)) {
            EGL14.eglDestroySurface(display, newEglSurface)
            return false
        }
        eglSurface = newEglSurface
        colorUniformsDirty = true
        return true
    }

    private fun renderAvailableFrame() {
        if (closed.get()) return
        val st = surfaceTexture ?: return
        runCatching { st.updateTexImage() }.onFailure { return }
        if (eglDisplay == EGL14.EGL_NO_DISPLAY ||
            eglSurface == EGL14.EGL_NO_SURFACE ||
            eglContext == EGL14.EGL_NO_CONTEXT ||
            programId == 0
        ) {
            return
        }
        st.getTransformMatrix(stMatrix)
        val vw = querySurfaceDim(EGL14.EGL_WIDTH, surfaceWidth)
        val vh = querySurfaceDim(EGL14.EGL_HEIGHT, surfaceHeight)
        GLES20.glViewport(0, 0, vw, vh)
        GLES20.glUseProgram(programId)
        if (colorUniformsDirty) {
            uploadMutableColorUniforms()
        }
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, QUAD_STRIDE_BYTES, quadBuffer)

        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, QUAD_STRIDE_BYTES, quadBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        runCatching {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, st.timestamp)
        }
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun renderYuvBuffersOnGlThread(
        isP010: Boolean,
        activeWidth: Int,
        activeHeight: Int,
        chromaWidth: Int,
        chromaHeight: Int,
        yBuffer: ByteBuffer,
        uvOrUBuffer: ByteBuffer,
        vBuffer: ByteBuffer?,
        colorMode: BridgeShaderColorMode,
        isFullRange: Boolean,
        presentationTimeNs: Long
    ): Boolean {
        if (closed.get()) return false
        if (eglDisplay == EGL14.EGL_NO_DISPLAY ||
            eglSurface == EGL14.EGL_NO_SURFACE ||
            eglContext == EGL14.EGL_NO_CONTEXT ||
            yuvProgramId == 0
        ) {
            return false
        }
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        if (isP010) {
            uploadPlaneTexture(
                unit = GLES20.GL_TEXTURE0,
                texId = yuvTextureIds[0],
                glFormat = GLES20.GL_LUMINANCE_ALPHA,
                width = activeWidth,
                height = activeHeight,
                buffer = yBuffer,
                currentWidth = texYWidth,
                currentHeight = texYHeight,
                currentFormat = texYFormat
            )
            texYWidth = activeWidth
            texYHeight = activeHeight
            texYFormat = GLES20.GL_LUMINANCE_ALPHA

            uploadPlaneTexture(
                unit = GLES20.GL_TEXTURE1,
                texId = yuvTextureIds[1],
                glFormat = GLES20.GL_RGBA,
                width = chromaWidth,
                height = chromaHeight,
                buffer = uvOrUBuffer,
                currentWidth = texUWidth,
                currentHeight = texUHeight,
                currentFormat = texUFormat
            )
            texUWidth = chromaWidth
            texUHeight = chromaHeight
            texUFormat = GLES20.GL_RGBA
        } else {
            uploadPlaneTexture(
                unit = GLES20.GL_TEXTURE0,
                texId = yuvTextureIds[0],
                glFormat = GLES20.GL_LUMINANCE,
                width = activeWidth,
                height = activeHeight,
                buffer = yBuffer,
                currentWidth = texYWidth,
                currentHeight = texYHeight,
                currentFormat = texYFormat
            )
            texYWidth = activeWidth
            texYHeight = activeHeight
            texYFormat = GLES20.GL_LUMINANCE

            uploadPlaneTexture(
                unit = GLES20.GL_TEXTURE1,
                texId = yuvTextureIds[1],
                glFormat = GLES20.GL_LUMINANCE,
                width = chromaWidth,
                height = chromaHeight,
                buffer = uvOrUBuffer,
                currentWidth = texUWidth,
                currentHeight = texUHeight,
                currentFormat = texUFormat
            )
            texUWidth = chromaWidth
            texUHeight = chromaHeight
            texUFormat = GLES20.GL_LUMINANCE

            if (vBuffer != null) {
                uploadPlaneTexture(
                    unit = GLES20.GL_TEXTURE2,
                    texId = yuvTextureIds[2],
                    glFormat = GLES20.GL_LUMINANCE,
                    width = chromaWidth,
                    height = chromaHeight,
                    buffer = vBuffer,
                    currentWidth = texVWidth,
                    currentHeight = texVHeight,
                    currentFormat = texVFormat
                )
                texVWidth = chromaWidth
                texVHeight = chromaHeight
                texVFormat = GLES20.GL_LUMINANCE
            }
        }

        val vw = querySurfaceDim(EGL14.EGL_WIDTH, activeWidth)
        val vh = querySurfaceDim(EGL14.EGL_HEIGHT, activeHeight)
        GLES20.glViewport(0, 0, vw, vh)
        GLES20.glUseProgram(yuvProgramId)
        GLES20.glUniform1i(yuvUIsP010Loc, if (isP010) 1 else 0)
        GLES20.glUniform1i(yuvUColorModeLoc, colorMode.shaderId)
        GLES20.glUniform1f(yuvULimitedRangeLoc, if (isFullRange) 0.0f else 1.0f)
        GLES20.glUniform1f(yuvUReshapeC0Loc, reshapeC0)
        GLES20.glUniform1f(yuvUReshapeC1Loc, reshapeC1)

        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(yuvAPositionLoc)
        GLES20.glVertexAttribPointer(yuvAPositionLoc, 2, GLES20.GL_FLOAT, false, QUAD_STRIDE_BYTES, quadBuffer)

        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(yuvATexCoordLoc)
        GLES20.glVertexAttribPointer(yuvATexCoordLoc, 2, GLES20.GL_FLOAT, false, QUAD_STRIDE_BYTES, quadBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(yuvAPositionLoc)
        GLES20.glDisableVertexAttribArray(yuvATexCoordLoc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        runCatching {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs)
        }
        return EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun uploadPlaneTexture(
        unit: Int,
        texId: Int,
        glFormat: Int,
        width: Int,
        height: Int,
        buffer: ByteBuffer,
        currentWidth: Int,
        currentHeight: Int,
        currentFormat: Int
    ) {
        GLES20.glActiveTexture(unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        buffer.position(0)
        if (currentWidth == width && currentHeight == height && currentFormat == glFormat) {
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                0,
                0,
                width,
                height,
                glFormat,
                GLES20.GL_UNSIGNED_BYTE,
                buffer
            )
        } else {
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                glFormat,
                width,
                height,
                0,
                glFormat,
                GLES20.GL_UNSIGNED_BYTE,
                buffer
            )
        }
    }

    private fun ensureDirectBuffer(existing: ByteBuffer?, requiredBytes: Int): ByteBuffer {
        if (existing != null && existing.capacity() >= requiredBytes) {
            existing.clear()
            existing.limit(requiredBytes)
            return existing
        }
        return ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())
    }

    private fun ensureScratchRow(requiredBytes: Int): ByteArray {
        if (scratchRowBytes.size < requiredBytes) {
            scratchRowBytes = ByteArray(requiredBytes)
        }
        return scratchRowBytes
    }

    private fun copyP010YPlane(
        plane: Image.Plane,
        cropLeft: Int,
        cropTop: Int,
        width: Int,
        height: Int,
        dst: ByteBuffer
    ) {
        val src = plane.buffer.duplicate()
        val srcLimit = src.limit()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowBytes = width * 2
        dst.clear()
        if (pixelStride == 2) {
            val startOffset = cropTop * rowStride + cropLeft * 2
            if (cropLeft == 0 && rowStride == rowBytes && startOffset + height * rowBytes <= srcLimit) {
                src.limit(startOffset + height * rowBytes)
                src.position(startOffset)
                dst.put(src)
            } else {
                for (row in 0 until height) {
                    val rowOffset = (cropTop + row) * rowStride + cropLeft * 2
                    val avail = (srcLimit - rowOffset).coerceIn(0, rowBytes)
                    if (avail > 0) {
                        src.limit(rowOffset + avail)
                        src.position(rowOffset)
                        dst.put(src)
                    }
                    for (pad in avail until rowBytes) {
                        dst.put(0)
                    }
                }
            }
        } else {
            val rowArr = ensureScratchRow(rowBytes)
            for (row in 0 until height) {
                val baseOffset = (cropTop + row) * rowStride + cropLeft * pixelStride
                for (col in 0 until width) {
                    val off = baseOffset + col * pixelStride
                    if (off + 1 < srcLimit) {
                        rowArr[col * 2] = src.get(off)
                        rowArr[col * 2 + 1] = src.get(off + 1)
                    } else {
                        rowArr[col * 2] = 0
                        rowArr[col * 2 + 1] = 0
                    }
                }
                dst.put(rowArr, 0, rowBytes)
            }
        }
        dst.position(0)
        dst.limit(height * rowBytes)
    }

    private fun copyP010UvPlanes(
        uPlane: Image.Plane,
        vPlane: Image.Plane,
        cropChromaLeft: Int,
        cropChromaTop: Int,
        chromaWidth: Int,
        chromaHeight: Int,
        dst: ByteBuffer
    ) {
        val uSrc = uPlane.buffer.duplicate()
        val vSrc = vPlane.buffer.duplicate()
        val uLimit = uSrc.limit()
        val vLimit = vSrc.limit()
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val rowBytes = chromaWidth * 4
        dst.clear()
        if (uPixelStride == 4 && vPixelStride == 4 && uRowStride == vRowStride) {
            for (row in 0 until chromaHeight) {
                val srcRow = cropChromaTop + row
                val uOffset = srcRow * uRowStride + cropChromaLeft * 4
                if (uOffset + rowBytes <= uLimit) {
                    uSrc.limit(uOffset + rowBytes)
                    uSrc.position(uOffset)
                    dst.put(uSrc)
                } else {
                    val uTake = (rowBytes - 2).coerceAtLeast(0)
                    val uAvail = (uLimit - uOffset).coerceIn(0, uTake)
                    if (uAvail > 0) {
                        uSrc.limit(uOffset + uAvail)
                        uSrc.position(uOffset)
                        dst.put(uSrc)
                    }
                    for (pad in uAvail until uTake) {
                        dst.put(0)
                    }
                    val vLastOffset = srcRow * vRowStride + (cropChromaLeft + chromaWidth - 1) * 4
                    if (vLastOffset + 1 < vLimit) {
                        dst.put(vSrc.get(vLastOffset))
                        dst.put(vSrc.get(vLastOffset + 1))
                    } else {
                        dst.put(0)
                        dst.put(0x80.toByte())
                    }
                }
            }
        } else {
            val rowArr = ensureScratchRow(rowBytes)
            for (row in 0 until chromaHeight) {
                val srcRow = cropChromaTop + row
                val uBase = srcRow * uRowStride + cropChromaLeft * uPixelStride
                val vBase = srcRow * vRowStride + cropChromaLeft * vPixelStride
                for (col in 0 until chromaWidth) {
                    val uOff = uBase + col * uPixelStride
                    val vOff = vBase + col * vPixelStride
                    val dstIdx = col * 4
                    if (uOff + 1 < uLimit) {
                        rowArr[dstIdx] = uSrc.get(uOff)
                        rowArr[dstIdx + 1] = uSrc.get(uOff + 1)
                    } else {
                        rowArr[dstIdx] = 0
                        rowArr[dstIdx + 1] = 0x80.toByte()
                    }
                    if (vOff + 1 < vLimit) {
                        rowArr[dstIdx + 2] = vSrc.get(vOff)
                        rowArr[dstIdx + 3] = vSrc.get(vOff + 1)
                    } else {
                        rowArr[dstIdx + 2] = 0
                        rowArr[dstIdx + 3] = 0x80.toByte()
                    }
                }
                dst.put(rowArr, 0, rowBytes)
            }
        }
        dst.position(0)
        dst.limit(chromaHeight * rowBytes)
    }

    private fun copyBytePlane(
        plane: Image.Plane,
        cropLeft: Int,
        cropTop: Int,
        width: Int,
        height: Int,
        dst: ByteBuffer
    ) {
        val src = plane.buffer.duplicate()
        val srcLimit = src.limit()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        dst.clear()
        if (pixelStride == 1) {
            val startOffset = cropTop * rowStride + cropLeft
            if (cropLeft == 0 && rowStride == width && startOffset + height * width <= srcLimit) {
                src.limit(startOffset + height * width)
                src.position(startOffset)
                dst.put(src)
            } else {
                for (row in 0 until height) {
                    val rowOffset = (cropTop + row) * rowStride + cropLeft
                    val avail = (srcLimit - rowOffset).coerceIn(0, width)
                    if (avail > 0) {
                        src.limit(rowOffset + avail)
                        src.position(rowOffset)
                        dst.put(src)
                    }
                    for (pad in avail until width) {
                        dst.put(0)
                    }
                }
            }
        } else {
            val rowArr = ensureScratchRow(width)
            for (row in 0 until height) {
                val baseOffset = (cropTop + row) * rowStride + cropLeft * pixelStride
                for (col in 0 until width) {
                    val off = baseOffset + col * pixelStride
                    rowArr[col] = if (off < srcLimit) src.get(off) else 0
                }
                dst.put(rowArr, 0, width)
            }
        }
        dst.position(0)
        dst.limit(height * width)
    }

    private fun uploadMutableColorUniforms() {
        GLES20.glUniformMatrix3fv(uRgbToYuvLoc, 1, false, rgbToYuvMatrix, 0)
        GLES20.glUniform1f(uLimitedRangeLoc, if (limitedRange) 1.0f else 0.0f)
        GLES20.glUniform1f(uReshapeC0Loc, reshapeC0)
        GLES20.glUniform1f(uReshapeC1Loc, reshapeC1)
        colorUniformsDirty = false
    }

    private fun querySurfaceDim(attribute: Int, fallback: Int): Int {
        surfaceDimQuery[0] = 0
        val ok = EGL14.eglQuerySurface(eglDisplay, eglSurface, attribute, surfaceDimQuery, 0)
        return if (ok && surfaceDimQuery[0] > 0) surfaceDimQuery[0] else fallback.coerceAtLeast(1)
    }

    private fun releaseGlResources() {
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { createdInputSurface?.release() }
        createdInputSurface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                }
            }
            if (programId != 0) {
                runCatching { GLES20.glDeleteProgram(programId) }
                programId = 0
            }
            if (yuvProgramId != 0) {
                runCatching { GLES20.glDeleteProgram(yuvProgramId) }
                yuvProgramId = 0
            }
            if (oesTextureId != 0) {
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0) }
                oesTextureId = 0
            }
            if (yuvTextureIds.any { it != 0 }) {
                runCatching { GLES20.glDeleteTextures(yuvTextureIds.size, yuvTextureIds, 0) }
                yuvTextureIds.fill(0)
            }
            texYWidth = 0
            texYHeight = 0
            texYFormat = 0
            texUWidth = 0
            texUHeight = 0
            texUFormat = 0
            texVWidth = 0
            texVHeight = 0
            texVFormat = 0
            runCatching {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            runCatching { EGL14.eglTerminate(eglDisplay) }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
        eglConfig = null
    }

    private fun buildProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = try {
            compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        } catch (t: Throwable) {
            GLES20.glDeleteShader(vertexShader)
            throw t
        }
        val program = GLES20.glCreateProgram()
        if (program == 0) {
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
            throw IllegalStateException("GLES20.glCreateProgram failed")
        }
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        if (linkStatus[0] == 0) {
            val infoLog = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw IllegalStateException("GL program link failed: $infoLog")
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "GLES20.glCreateShader($type) failed" }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compileStatus = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compileStatus, 0)
        if (compileStatus[0] == 0) {
            val infoLog = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("GL shader compile failed ($type): $infoLog")
        }
        return shader
    }

    companion object {
        private const val INIT_TIMEOUT_MS: Long = 5_000L
        private const val FRAME_UPLOAD_TIMEOUT_MS: Long = 2_000L
        private const val CLOSE_TIMEOUT_MS: Long = 3_000L
        private const val QUAD_STRIDE_BYTES: Int = 4 * 4

        private val QUAD_VERTICES: FloatArray = floatArrayOf(
            -1.0f, -1.0f, 0.0f, 0.0f,
            1.0f, -1.0f, 1.0f, 0.0f,
            -1.0f, 1.0f, 0.0f, 1.0f,
            1.0f, 1.0f, 1.0f, 1.0f
        )

        internal const val VERTEX_SHADER_SOURCE: String = """
attribute vec4 aPosition;
attribute vec4 aTexCoord;
uniform mat4 uTexMatrix;
varying vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = (uTexMatrix * aTexCoord).xy;
}
"""

        internal const val FRAGMENT_SHADER_SOURCE: String = """
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vTexCoord;
uniform samplerExternalOES uTexture;
uniform mat3 uRgbToYuv;
uniform mat3 uIptToLms;
uniform mat3 uLmsToBt709;
uniform float uLimitedRange;
uniform float uReshapeC0;
uniform float uReshapeC1;

vec3 safePow(vec3 base, float exponent) {
    vec3 positive = max(base, vec3(1e-7));
    return mix(vec3(0.0), pow(positive, vec3(exponent)), step(vec3(1e-7), base));
}

vec3 pqEotf(vec3 v) {
    const float m1 = 2610.0 / 16384.0;
    const float m2 = 2523.0 / 32.0;
    const float c1 = 3424.0 / 4096.0;
    const float c2 = 2413.0 / 128.0;
    const float c3 = 2392.0 / 128.0;
    vec3 clamped = clamp(v, 0.0, 1.0);
    vec3 vp = safePow(clamped, 1.0 / m2);
    vec3 num = max(vp - vec3(c1), vec3(0.0));
    vec3 den = max(vec3(c2) - vec3(c3) * vp, vec3(1e-6));
    return safePow(num / den, 1.0 / m1);
}

vec3 rec709Oetf(vec3 x) {
    vec3 clamped = clamp(x, 0.0, 1.0);
    vec3 low = 4.5 * clamped;
    vec3 high = 1.099 * pow(max(clamped, vec3(0.018)), vec3(0.45)) - vec3(0.099);
    return mix(low, high, step(vec3(0.018), clamped));
}

void main() {
    vec3 rgb = texture2D(uTexture, vTexCoord).rgb;
    vec3 yuv = uRgbToYuv * rgb;
    if (uLimitedRange > 0.5) {
        yuv.x = (yuv.x * 219.0 + 16.0) / 255.0;
        yuv.yz = yuv.yz * (224.0 / 255.0);
    }
    yuv.x = clamp(uReshapeC0 + uReshapeC1 * yuv.x, 0.0, 1.0);
    vec3 lmsPq = uIptToLms * yuv;
    vec3 lmsLin = pqEotf(lmsPq);
    vec3 rgbLin = uLmsToBt709 * lmsLin;
    rgbLin = max(rgbLin, vec3(0.0)) * (10000.0 / 203.0);
    float lum = max(dot(rgbLin, vec3(0.2126, 0.7152, 0.0722)), 1e-6);
    float mappedLum = lum * (1.0 + lum / 16.0) / (1.0 + lum);
    vec3 rgbTm = clamp(rgbLin * (mappedLum / lum), 0.0, 1.0);
    vec3 rgbSdr = rec709Oetf(rgbTm);
    gl_FragColor = vec4(rgbSdr, 1.0);
}
"""

        internal const val YUV_VERTEX_SHADER_SOURCE: String = """
attribute vec4 aPosition;
attribute vec4 aTexCoord;
varying vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = vec2(aTexCoord.x, 1.0 - aTexCoord.y);
}
"""

        internal const val YUV_FRAGMENT_SHADER_SOURCE: String = """
precision highp float;
varying vec2 vTexCoord;
uniform sampler2D uTexY;
uniform sampler2D uTexU;
uniform sampler2D uTexV;
uniform int uIsP010;
uniform int uColorMode;
uniform float uLimitedRange;
uniform float uReshapeC0;
uniform float uReshapeC1;
uniform mat3 uIptToLms;
uniform mat3 uLmsToBt709;
uniform mat3 uBt2020ToBt709;

vec3 safePow(vec3 base, float exponent) {
    vec3 positive = max(base, vec3(1e-7));
    return mix(vec3(0.0), pow(positive, vec3(exponent)), step(vec3(1e-7), base));
}

vec3 pqEotf(vec3 v) {
    const float m1 = 2610.0 / 16384.0;
    const float m2 = 2523.0 / 32.0;
    const float c1 = 3424.0 / 4096.0;
    const float c2 = 2413.0 / 128.0;
    const float c3 = 2392.0 / 128.0;
    vec3 clamped = clamp(v, 0.0, 1.0);
    vec3 vp = safePow(clamped, 1.0 / m2);
    vec3 num = max(vp - vec3(c1), vec3(0.0));
    vec3 den = max(vec3(c2) - vec3(c3) * vp, vec3(1e-6));
    return safePow(num / den, 1.0 / m1);
}

float hlgInvOetfChannel(float e) {
    float c = clamp(e, 0.0, 1.0);
    if (c <= 0.5) {
        return (c * c) / 3.0;
    }
    return (exp((c - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
}

vec3 hlgInvOetf(vec3 v) {
    return vec3(
        hlgInvOetfChannel(v.r),
        hlgInvOetfChannel(v.g),
        hlgInvOetfChannel(v.b)
    );
}

vec3 rec709Oetf(vec3 x) {
    vec3 clamped = clamp(x, 0.0, 1.0);
    vec3 low = 4.5 * clamped;
    vec3 high = 1.099 * pow(max(clamped, vec3(0.018)), vec3(0.45)) - vec3(0.099);
    return mix(low, high, step(vec3(0.018), clamped));
}

vec3 toneMapAndEncodeBt709(vec3 rgbLin) {
    vec3 clampedPos = max(rgbLin, vec3(0.0));
    float lum = max(dot(clampedPos, vec3(0.2126, 0.7152, 0.0722)), 1e-6);
    float mappedLum = lum * (1.0 + lum / 16.0) / (1.0 + lum);
    vec3 rgbTm = clamp(clampedPos * (mappedLum / lum), 0.0, 1.0);
    return rec709Oetf(rgbTm);
}

void main() {
    float y;
    float u;
    float v;
    if (uIsP010 > 0) {
        vec4 yTex = texture2D(uTexY, vTexCoord);
        vec4 uvTex = texture2D(uTexU, vTexCoord);
        y = (yTex.a * 65280.0 + yTex.r * 255.0) / 65535.0;
        u = (uvTex.g * 65280.0 + uvTex.r * 255.0) / 65535.0;
        v = (uvTex.a * 65280.0 + uvTex.b * 255.0) / 65535.0;
    } else {
        y = texture2D(uTexY, vTexCoord).r;
        u = texture2D(uTexU, vTexCoord).r;
        v = texture2D(uTexV, vTexCoord).r;
    }

    vec2 uv;
    if (uLimitedRange > 0.5) {
        y = (y * 255.0 - 16.0) / 219.0;
        uv = (vec2(u, v) * 255.0 - vec2(128.0)) / 224.0;
    } else {
        uv = vec2(u, v) - vec2(0.5);
    }

    if (uColorMode == 0) {
        float iVal = clamp(uReshapeC0 + uReshapeC1 * y, 0.0, 1.0);
        vec3 lmsPq = uIptToLms * vec3(iVal, uv.x, uv.y);
        vec3 lmsLin = pqEotf(clamp(lmsPq, 0.0, 1.0));
        vec3 rgbLin = max(uLmsToBt709 * lmsLin, vec3(0.0)) * (10000.0 / 203.0);
        gl_FragColor = vec4(toneMapAndEncodeBt709(rgbLin), 1.0);
    } else if (uColorMode == 1) {
        float rPrime = y + 1.4746 * uv.y;
        float gPrime = y - 0.1645531268 * uv.x - 0.5713531268 * uv.y;
        float bPrime = y + 1.8814 * uv.x;
        vec3 rgb2020Lin = pqEotf(clamp(vec3(rPrime, gPrime, bPrime), 0.0, 1.0)) * (10000.0 / 203.0);
        vec3 rgb709Lin = max(uBt2020ToBt709 * rgb2020Lin, vec3(0.0));
        gl_FragColor = vec4(toneMapAndEncodeBt709(rgb709Lin), 1.0);
    } else if (uColorMode == 2) {
        float rPrime = y + 1.4746 * uv.y;
        float gPrime = y - 0.1645531268 * uv.x - 0.5713531268 * uv.y;
        float bPrime = y + 1.8814 * uv.x;
        vec3 rgbHlg = hlgInvOetf(vec3(rPrime, gPrime, bPrime));
        float ys = dot(rgbHlg, vec3(0.2627, 0.6780, 0.0593));
        vec3 rgb2020Lin = rgbHlg * pow(max(ys, 1e-6), 0.2) * 3.0;
        vec3 rgb709Lin = max(uBt2020ToBt709 * rgb2020Lin, vec3(0.0));
        gl_FragColor = vec4(toneMapAndEncodeBt709(rgb709Lin), 1.0);
    } else {
        float rSdr = y + 1.5748 * uv.y;
        float gSdr = y - 0.1873242729 * uv.x - 0.4681242729 * uv.y;
        float bSdr = y + 1.8556 * uv.x;
        gl_FragColor = vec4(clamp(vec3(rSdr, gSdr, bSdr), 0.0, 1.0), 1.0);
    }
}
"""
    }
}

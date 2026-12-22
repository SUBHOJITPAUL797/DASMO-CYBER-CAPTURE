package com.example.screen

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.example.model.StreamResolution
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures the Android device screen via MediaProjection + VirtualDisplay + ImageReader
 * and emits compressed JPEG frames into the existing CyberStreamServer video pipeline.
 */
class CyberScreenCaptureManager(
    private val context: Context,
    private val onFrameEncoded: (ByteArray) -> Unit,
    private val onProjectionStoppedBySystem: () -> Unit = {}
) {
    private val isActive = AtomicBoolean(false)
    private val _measuredFps = MutableStateFlow(0f)
    val measuredFps: StateFlow<Float> = _measuredFps

    @Volatile private var isPaused = false
    @Volatile private var targetResolution: StreamResolution = StreamResolution.HD_720P
    @Volatile private var jpegQuality: Int = 82
    @Volatile private var lastJpegBytes: ByteArray? = null
    @Volatile private var lastEmitTimeNs: Long = 0L

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var reusablePaddedBitmap: Bitmap? = null
    private var outputBuffer = ByteArrayOutputStream(128 * 1024)

    private var curWidth: Int = 0
    private var curHeight: Int = 0
    private var curDensityDpi: Int = DisplayMetrics.DENSITY_DEFAULT

    private var frameCount = 0
    private var lastFpsCalcMs = System.currentTimeMillis()
    private var configCallbacksRegistered = false

    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            if (!isActive.get()) return
            val nowNs = System.nanoTime()
            val lastBytes = lastJpegBytes
            // Keep-alive resend (~2 Hz) ensures static Gallery photos stay fresh for new PC connections/snapshots
            if (!isPaused && lastBytes != null && (nowNs - lastEmitTimeNs) >= 480_000_000L) {
                onFrameEncoded(lastBytes)
                lastEmitTimeNs = nowNs
            }
            captureHandler?.postDelayed(this, 500L)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            val wasRunning = isActive.get()
            stopInternal(notifySystemStop = false)
            if (wasRunning) {
                onProjectionStoppedBySystem()
            }
        }
    }

    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (!isActive.get()) return
            captureHandler?.post {
                reconfigureVirtualDisplayIfNeeded()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() {}
    }

    fun isCapturing(): Boolean = isActive.get()

    fun setPaused(paused: Boolean) {
        isPaused = paused
    }

    fun updateResolution(resolution: StreamResolution, quality: Int = 82) {
        targetResolution = resolution
        jpegQuality = quality.coerceIn(55, 92)
        if (isActive.get()) {
            captureHandler?.post {
                reconfigureVirtualDisplayIfNeeded()
            }
        }
    }

    fun getLastRealBitmap(): Bitmap? {
        val bytes = lastJpegBytes ?: return null
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    fun start(
        projection: MediaProjection,
        resolution: StreamResolution = StreamResolution.HD_720P,
        quality: Int = 82
    ) {
        stop()

        targetResolution = resolution
        jpegQuality = quality.coerceIn(55, 92)
        mediaProjection = projection
        isActive.set(true)
        frameCount = 0
        lastFpsCalcMs = System.currentTimeMillis()

        val thread = HandlerThread("CyberScreenCaptureThread").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        // Android 14+ requires registering MediaProjection.Callback BEFORE createVirtualDisplay()
        projection.registerCallback(projectionCallback, handler)

        val (rawW, rawH, dpi) = readDisplayMetrics()
        val (scaledW, scaledH) = computeScaledScreenSize(rawW, rawH, maxLongEdgeFor(resolution))
        curWidth = scaledW
        curHeight = scaledH
        curDensityDpi = dpi

        createReaderAndDisplay(projection, scaledW, scaledH, dpi, handler)

        try {
            context.applicationContext.registerComponentCallbacks(configCallbacks)
            configCallbacksRegistered = true
        } catch (_: Exception) {}

        handler.postDelayed(keepAliveRunnable, 500L)
        Log.i(TAG, "Started screen capture ${scaledW}x${scaledH} (src ${rawW}x${rawH}, ${dpi}dpi)")
    }

    private fun createReaderAndDisplay(
        projection: MediaProjection,
        width: Int,
        height: Int,
        dpi: Int,
        handler: Handler
    ) {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ ir ->
            processAvailableImage(ir)
        }, handler)

        virtualDisplay = projection.createVirtualDisplay(
            "DASMO_Screen_Mirror",
            width,
            height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun reconfigureVirtualDisplayIfNeeded() {
        val projection = mediaProjection ?: return
        val handler = captureHandler ?: return
        val (rawW, rawH, dpi) = readDisplayMetrics()
        val (newW, newH) = computeScaledScreenSize(rawW, rawH, maxLongEdgeFor(targetResolution))
        if (newW == curWidth && newH == curHeight && dpi == curDensityDpi) return

        try {
            val oldReader = imageReader
            val newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 2)
            newReader.setOnImageAvailableListener({ ir ->
                processAvailableImage(ir)
            }, handler)

            imageReader = newReader
            virtualDisplay?.resize(newW, newH, dpi)
            virtualDisplay?.setSurface(newReader.surface)
            oldReader?.close()

            reusablePaddedBitmap?.recycle()
            reusablePaddedBitmap = null
            curWidth = newW
            curHeight = newH
            curDensityDpi = dpi
            Log.i(TAG, "Resized screen capture -> ${newW}x${newH}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resize virtual display", e)
        }
    }

    private fun processAvailableImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (!isActive.get() || isPaused) return

            val nowNs = System.nanoTime()
            // Cap screen encoding at ~30 FPS (33ms) for sharp, cool, low-bandwidth mirror streaming
            if ((nowNs - lastEmitTimeNs) < 30_000_000L) return

            val width = image.width
            val height = image.height
            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer ?: return
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || width <= 0 || height <= 0) return

            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + (rowPadding / pixelStride)

            val paddedBmp = if (
                reusablePaddedBitmap == null ||
                reusablePaddedBitmap?.isRecycled == true ||
                reusablePaddedBitmap?.width != paddedWidth ||
                reusablePaddedBitmap?.height != height
            ) {
                reusablePaddedBitmap?.recycle()
                Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888).also {
                    reusablePaddedBitmap = it
                }
            } else {
                reusablePaddedBitmap!!
            }

            buffer.rewind()
            paddedBmp.copyPixelsFromBuffer(buffer)

            val frameBitmap = if (paddedWidth != width) {
                Bitmap.createBitmap(paddedBmp, 0, 0, width, height)
            } else {
                paddedBmp
            }

            try {
                outputBuffer.reset()
                frameBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, outputBuffer)
                val jpeg = outputBuffer.toByteArray()
                if (jpeg.isNotEmpty()) {
                    lastJpegBytes = jpeg
                    lastEmitTimeNs = nowNs
                    onFrameEncoded(jpeg)

                    frameCount++
                    val nowMs = System.currentTimeMillis()
                    val elapsed = nowMs - lastFpsCalcMs
                    if (elapsed >= 1000L) {
                        _measuredFps.value = (frameCount * 1000f) / elapsed.toFloat()
                        frameCount = 0
                        lastFpsCalcMs = nowMs
                    }
                }
            } finally {
                if (frameBitmap !== paddedBmp) {
                    frameBitmap.recycle()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Screen frame capture error", e)
        } finally {
            try {
                image.close()
            } catch (_: Exception) {}
        }
    }

    private fun readDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val dm = context.resources.displayMetrics
        val dpi = if (dm.densityDpi > 0) dm.densityDpi else DisplayMetrics.DENSITY_DEFAULT
        return if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(2), bounds.height().coerceAtLeast(2), dpi)
        } else {
            val real = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(real)
            val w = if (real.widthPixels > 0) real.widthPixels else dm.widthPixels.coerceAtLeast(720)
            val h = if (real.heightPixels > 0) real.heightPixels else dm.heightPixels.coerceAtLeast(1280)
            val realDpi = if (real.densityDpi > 0) real.densityDpi else dpi
            Triple(w, h, realDpi)
        }
    }

    fun stop() {
        stopInternal(notifySystemStop = false)
    }

    private fun stopInternal(notifySystemStop: Boolean) {
        val wasActive = isActive.getAndSet(false)
        _measuredFps.value = 0f
        isPaused = false

        if (configCallbacksRegistered) {
            try {
                context.applicationContext.unregisterComponentCallbacks(configCallbacks)
            } catch (_: Exception) {}
            configCallbacksRegistered = false
        }

        captureHandler?.removeCallbacksAndMessages(null)
        captureHandler = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {}
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null

        val proj = mediaProjection
        mediaProjection = null
        if (proj != null) {
            try {
                proj.unregisterCallback(projectionCallback)
            } catch (_: Exception) {}
            try {
                proj.stop()
            } catch (_: Exception) {}
        }

        val thread = captureThread
        captureThread = null
        if (thread != null) {
            try {
                thread.quitSafely()
                if (Thread.currentThread() !== thread) {
                    thread.join(250)
                }
            } catch (_: Exception) {}
        }

        try {
            reusablePaddedBitmap?.recycle()
        } catch (_: Exception) {}
        reusablePaddedBitmap = null

        lastJpegBytes = null
        lastEmitTimeNs = 0L

        if (wasActive && notifySystemStop) {
            onProjectionStoppedBySystem()
        }
    }

    companion object {
        private const val TAG = "CyberScreenCapture"

        fun maxLongEdgeFor(resolution: StreamResolution): Int = when (resolution) {
            StreamResolution.SD_480P -> 960
            StreamResolution.HD_720P -> 1280
            StreamResolution.FHD_1080P -> 1920
            StreamResolution.UHD_4K -> 2560
        }

        /**
         * Scales screen dimensions proportionally so the longer edge fits inside maxLongEdge
         * without upscaling, rounded down to even integers for broad codec/driver compatibility.
         */
        fun computeScaledScreenSize(srcWidth: Int, srcHeight: Int, maxLongEdge: Int): Pair<Int, Int> {
            val safeW = srcWidth.coerceAtLeast(2)
            val safeH = srcHeight.coerceAtLeast(2)
            val longEdge = maxOf(safeW, safeH)
            val scale = if (longEdge > maxLongEdge && maxLongEdge > 2) {
                maxLongEdge.toFloat() / longEdge.toFloat()
            } else {
                1.0f
            }
            val w = ((safeW * scale).toInt() and 1.inv()).coerceAtLeast(2)
            val h = ((safeH * scale).toInt() and 1.inv()).coerceAtLeast(2)
            return w to h
        }
    }
}

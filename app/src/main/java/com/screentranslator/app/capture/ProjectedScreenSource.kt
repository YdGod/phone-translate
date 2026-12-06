package com.screentranslator.app.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.nio.ByteBuffer

/** Reads the current system-authorized projection. Control methods and callbacks use the main thread. */
internal class ProjectedScreenSource(
    context: Context,
    resultData: Intent,
    private val onVisibilityChanged: (Boolean) -> Unit,
    private val onStopped: () -> Unit,
) {
    private val projection = context.getSystemService(MediaProjectionManager::class.java)
        .getMediaProjection(Activity.RESULT_OK, resultData)
        ?: throw CaptureFailure("无法读取已授权的屏幕共享，请重新选择应用")
    private val density = context.resources.displayMetrics.densityDpi
    private val main = Handler(Looper.getMainLooper())
    private val frameThread = HandlerThread("ScreenProjectionFrames").apply { start() }
    private val worker = Handler(frameThread.looper)
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var hasContentSize = false
    private var contentVisible: Boolean? = null
    private var callbackRegistered = false
    private var closed = false

    // A new feed on resize or visibility changes invalidates captures already queued for delivery.
    @Volatile private var feed: Feed? = null
    private var latest: Frame? = null // Frame thread only. Owns one acquired image.
    private var packedPixels: ByteBuffer? = null // Reused on the frame thread for padded buffers.

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (closed || width <= 0 || height <= 0) return
            val virtualDisplay = display ?: return
            if (hasContentSize && reader?.width == width && reader?.height == height) return
            try {
                val replacement = openReader(width, height)
                val previous = reader
                reader = replacement
                hasContentSize = true
                updateFeed()
                try {
                    virtualDisplay.resize(width, height, density)
                    virtualDisplay.surface = replacement.surface
                } finally {
                    if (previous != null) retireReader(previous)
                }
            } catch (_: Exception) {
                if (finish(stopProjection = true)) onStopped()
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (closed || contentVisible == isVisible) return
            val previous = feed
            contentVisible = isVisible
            updateFeed()
            if (previous != null) worker.post { discardFrame { it.feed === previous } }
            onVisibilityChanged(isVisible)
        }

        override fun onStop() {
            if (finish(stopProjection = false)) onStopped()
        }
    }

    fun start() {
        check(!closed && reader == null)
        try {
            projection.registerCallback(projectionCallback, main)
            callbackRegistered = true
            // A surface starts recording, but these first frames have unverified geometry.
            val bootstrap = openReader(2, 2)
            reader = bootstrap
            display = projection.createVirtualDisplay(
                "Screen translation", bootstrap.width, bootstrap.height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, bootstrap.surface, null, main,
            ) ?: throw CaptureFailure("无法启动屏幕共享，请重新选择应用")
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    fun capture(callback: (Result<Bitmap>) -> Unit) {
        val current = feed
        if (current == null || closed) {
            callback(Result.failure(frameUnavailable()))
            return
        }
        val queued = worker.post {
            val result = if (feed !== current) {
                Result.failure(CaptureFailure("画面已切换，正在等待新画面"))
            } else runCatching {
                val frame = latest?.takeIf { it.feed === current }
                    ?: throw CaptureFailure("正在等待共享画面")
                readBitmap(frame.image)
            }
            main.post {
                if (closed || feed !== current) {
                    result.getOrNull()?.recycle()
                    callback(Result.failure(frameUnavailable()))
                } else callback(result)
            }
        }
        if (!queued) callback(Result.failure(frameUnavailable()))
    }

    fun close() {
        finish(stopProjection = true)
    }

    private fun frameUnavailable(): CaptureFailure = CaptureFailure(when {
        closed -> "屏幕共享已结束"
        contentVisible == false -> "共享应用暂不可见"
        else -> "正在等待共享画面"
    })

    private fun updateFeed() {
        feed = if (hasContentSize && contentVisible != false) reader?.let(::Feed) else null
    }

    private fun openReader(width: Int, height: Int): ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener(::receiveImage, worker)
        }

    private fun receiveImage(imageReader: ImageReader) {
        val image = runCatching { imageReader.acquireLatestImage() }.getOrNull() ?: return
        val current = feed
        if (current == null || current.reader !== imageReader) {
            image.close()
            return
        }
        latest?.image?.close()
        latest = Frame(current, image)
    }

    private fun discardFrame(predicate: (Frame) -> Boolean) {
        val frame = latest?.takeIf(predicate) ?: return
        latest = null
        frame.image.close()
    }

    private fun retireReader(previous: ImageReader) {
        worker.post {
            discardFrame { it.feed.reader === previous }
            previous.setOnImageAvailableListener(null, null)
            previous.close()
        }
    }

    private fun finish(stopProjection: Boolean): Boolean {
        if (closed) return false
        closed = true
        feed = null
        runCatching { display?.release() }
        display = null
        reader?.let(::retireReader)
        reader = null
        worker.post { packedPixels = null }
        frameThread.quitSafely()
        if (callbackRegistered) runCatching { projection.unregisterCallback(projectionCallback) }
        if (stopProjection) runCatching { projection.stop() }
        return true
    }

    private fun readBitmap(image: Image): Bitmap {
        val plane = image.planes.single()
        val width = image.width
        val height = image.height
        val rowBytes = Math.multiplyExact(width, RGBA_BYTES)
        val pixelBytes = Math.multiplyExact(rowBytes, height)
        val original = plane.buffer
        val pixels = if (plane.pixelStride == RGBA_BYTES && plane.rowStride == rowBytes) {
            original.duplicate()
        } else {
            val packed = packedPixels?.takeIf { it.capacity() >= pixelBytes }
                ?: ByteBuffer.allocateDirect(pixelBytes).also { packedPixels = it }
            packProjectedRgba(original, packed, width, height, plane.pixelStride, plane.rowStride)
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(pixels)
        } catch (error: Exception) {
            bitmap.recycle()
            throw error
        }
        return bitmap
    }

    private class Feed(val reader: ImageReader)
    private class Frame(val feed: Feed, val image: Image)
}

private const val RGBA_BYTES = 4

/** Packs only visible pixels. ImageReader may omit unused padding from the last row. */
internal fun packProjectedRgba(source: ByteBuffer, destination: ByteBuffer, width: Int, height: Int,
                               pixelStride: Int, rowStride: Int): ByteBuffer {
    val bytesInRow = (width - 1L) * pixelStride + RGBA_BYTES
    require(width > 0 && height > 0 && pixelStride >= RGBA_BYTES && rowStride >= bytesInRow)
    val start = source.position()
    require(start + (height - 1L) * rowStride + bytesInRow <= source.limit())
    val plane = source.duplicate().order(destination.order())
    destination.clear()
    for (y in 0 until height) {
        val rowStart = start + y * rowStride
        if (pixelStride == RGBA_BYTES) {
            plane.limit(rowStart + width * RGBA_BYTES)
            plane.position(rowStart)
            destination.put(plane)
        } else {
            for (x in 0 until width) destination.putInt(plane.getInt(rowStart + x * pixelStride))
        }
    }
    destination.flip()
    return destination
}

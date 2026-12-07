package com.ubtrobot.mini.sdkdemo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.FaceDetector
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

data class FrameAnalysis(
    val faces: List<DetectedFace>,
    val motionScore: Float,
    val timestampMs: Long
)

data class RecordedClip(
    val file: File,
    val isZipFrames: Boolean
)

/**
 * Unified Camera2 engine for Alpha Mini 2 Receptionist & Night Guard modes:
 *  - Runs ~5-6 FPS 320x240 YUV face detection + stationary frame-difference motion detection
 *  - Keeps latest NV21 frame in memory for instant JPEG snapshots
 *  - Supports video-only MP4 recording via MediaRecorder with automatic JPEG-zip fallback
 */
class ReceptionistCameraEngine(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onCameraReady()
        fun onFrameAnalyzed(analysis: FrameAnalysis)
        fun onCameraError(msg: String)
    }

    companion object {
        private const val TAG = "ReceptionistApp"
        private const val CAM_W = 320
        private const val CAM_H = 240
        private const val REC_W = 640
        private const val REC_H = 480
        private const val MAX_FACES = 3
        private const val MIN_FRAME_INTERVAL_MS = 180L
    }

    private val running = AtomicBoolean(false)
    private val recording = AtomicBoolean(false)
    private val frameLock = Any()

    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private var lastFrameTs = 0L
    private var prevLuma: ByteArray? = null
    private var latestNv21: ByteArray? = null
    private var activeFrameListener: ((ByteArray) -> Unit)? = null

    private val argbBuffer = IntArray(CAM_W * CAM_H)
    private val rgbBitmap = Bitmap.createBitmap(CAM_W, CAM_H, Bitmap.Config.RGB_565)
    private val faceDetector = FaceDetector(CAM_W, CAM_H, MAX_FACES)
    private val detectedBuffer = arrayOfNulls<FaceDetector.Face>(MAX_FACES)

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            listener.onCameraError("CAMERA permission not granted")
            running.set(false)
            return
        }

        val thread = HandlerThread("ReceptionistCam").apply { start() }
        camThread = thread
        val handler = Handler(thread.looper)
        camHandler = handler

        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = mgr.cameraIdList.firstOrNull()
        if (camId == null) {
            listener.onCameraError("No Camera2 device found")
            running.set(false)
            return
        }

        val reader = ImageReader.newInstance(CAM_W, CAM_H, ImageFormat.YUV_420_888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (running.get() && (recording.get() || now - lastFrameTs >= MIN_FRAME_INTERVAL_MS)) {
                    lastFrameTs = now
                    processFrame(img, now)
                }
            } finally {
                img.close()
            }
        }, handler)

        mgr.openCamera(camId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (!running.get()) {
                    device.close()
                    return
                }
                cameraDevice = device
                startPreviewSession(notifyReady = true)
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                if (running.get()) listener.onCameraError("Camera disconnected")
            }

            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                if (running.get()) listener.onCameraError("Camera error=$error")
            }
        }, handler)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        camThread?.quitSafely()
        camThread = null
        camHandler = null
        synchronized(frameLock) {
            prevLuma = null
            latestNv21 = null
        }
    }

    fun resetMotionBaseline() {
        synchronized(frameLock) {
            prevLuma = null
        }
    }

    fun captureSnapshotJpeg(quality: Int = 88): ByteArray? {
        val nv21 = synchronized(frameLock) { latestNv21?.copyOf() } ?: return null
        val out = ByteArrayOutputStream()
        val yuv = YuvImage(nv21, ImageFormat.NV21, CAM_W, CAM_H, null)
        yuv.compressToJpeg(Rect(0, 0, CAM_W, CAM_H), quality, out)
        return out.toByteArray()
    }

    /**
     * Records a video-only clip of `durationSec` seconds. Tries hardware `MediaRecorder` MP4 first,
     * falling back automatically to an 8 FPS JPEG-zip archive if MediaRecorder fails on the device HAL.
     */
    fun recordVideoClip(durationSec: Int, outMp4: File, fallbackFramesZip: File): RecordedClip? {
        if (!running.get()) return null
        if (!recording.compareAndSet(false, true)) return null
        try {
            val mp4Ok = tryMediaRecorderMp4(durationSec, outMp4)
            if (mp4Ok && outMp4.exists() && outMp4.length() > 2048L) {
                return RecordedClip(outMp4, isZipFrames = false)
            }
            Log.w(TAG, "[CAM] MediaRecorder unavailable/empty; falling back to JPEG-zip video capture")
            val zipOk = recordJpegFramesZip(durationSec, fallbackFramesZip)
            return if (zipOk && fallbackFramesZip.exists() && fallbackFramesZip.length() > 512L) {
                RecordedClip(fallbackFramesZip, isZipFrames = true)
            } else {
                null
            }
        } finally {
            recording.set(false)
            if (running.get()) {
                startPreviewSession(notifyReady = false)
            }
        }
    }

    private fun startPreviewSession(notifyReady: Boolean) {
        val device = cameraDevice ?: return
        val reader = imageReader ?: return
        val handler = camHandler ?: return
        try {
            runCatching { captureSession?.close() }
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!running.get()) {
                            session.close()
                            return
                        }
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(req.build(), null, handler)
                            if (notifyReady) {
                                Log.i(TAG, "[CAM] Preview ready (${CAM_W}x${CAM_H})")
                                listener.onCameraReady()
                            }
                        }.onFailure {
                            listener.onCameraError("Preview request failed: ${it.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        listener.onCameraError("Preview session configure failed")
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            listener.onCameraError("startPreviewSession exception: ${t.message}")
        }
    }

    private fun tryMediaRecorderMp4(durationSec: Int, outMp4: File): Boolean {
        val device = cameraDevice ?: return false
        val reader = imageReader ?: return false
        val handler = camHandler ?: return false
        var recorder: MediaRecorder? = null
        return try {
            outMp4.parentFile?.mkdirs()
            if (outMp4.exists()) outMp4.delete()

            recorder = MediaRecorder().apply {
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(outMp4.absolutePath)
                setVideoEncodingBitRate(1_200_000)
                setVideoFrameRate(15)
                setVideoSize(REC_W, REC_H)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                prepare()
            }
            val recSurface = recorder.surface

            runCatching { captureSession?.close() }
            captureSession = null

            val sessionLatch = CountDownLatch(1)
            var configured = false
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(recSurface)
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(recSurface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(req.build(), null, handler)
                            configured = true
                        }
                        sessionLatch.countDown()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        sessionLatch.countDown()
                    }
                },
                handler
            )
            sessionLatch.await(4, TimeUnit.SECONDS)
            if (!configured) return false

            recorder.start()
            Log.i(TAG, "[CAM] Recording MP4 (${durationSec}s) -> ${outMp4.name}")
            val endAt = System.currentTimeMillis() + durationSec * 1000L
            while (running.get() && System.currentTimeMillis() < endAt) {
                Thread.sleep(200)
            }
            runCatching { captureSession?.stopRepeating() }
            recorder.stop()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "[CAM] MediaRecorder failed: ${t.message}")
            false
        } finally {
            runCatching { recorder?.release() }
        }
    }

    private fun recordJpegFramesZip(durationSec: Int, outZip: File): Boolean {
        startPreviewSession(notifyReady = false)
        Thread.sleep(400)
        outZip.parentFile?.mkdirs()
        if (outZip.exists()) outZip.delete()
        var count = 0
        try {
            ZipOutputStream(FileOutputStream(outZip)).use { zos ->
                activeFrameListener = { nv21 ->
                    runCatching {
                        val baos = ByteArrayOutputStream()
                        YuvImage(nv21, ImageFormat.NV21, CAM_W, CAM_H, null)
                            .compressToJpeg(Rect(0, 0, CAM_W, CAM_H), 82, baos)
                        synchronized(zos) {
                            count++
                            zos.putNextEntry(ZipEntry("frame_%04d.jpg".format(count)))
                            zos.write(baos.toByteArray())
                            zos.closeEntry()
                        }
                    }
                }
                val endAt = System.currentTimeMillis() + durationSec * 1000L
                while (running.get() && System.currentTimeMillis() < endAt) {
                    Thread.sleep(150)
                }
                activeFrameListener = null
            }
            Log.i(TAG, "[CAM] Fallback recorded $count JPEG frames -> ${outZip.name}")
            return count > 0
        } catch (t: Throwable) {
            activeFrameListener = null
            Log.w(TAG, "[CAM] JPEG-zip fallback failed: ${t.message}")
            return false
        }
    }

    private fun processFrame(image: Image, now: Long) {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uvRowStride = uPlane.rowStride
        val uvPixStride = uPlane.pixelStride

        val nv21 = ByteArray(CAM_W * CAM_H * 3 / 2)
        val curLuma = ByteArray(CAM_W * CAM_H)
        var yOut = 0
        var uvOut = CAM_W * CAM_H

        for (row in 0 until CAM_H) {
            val yRowOff = row * yRowStride
            val uvRowOff = (row shr 1) * uvRowStride
            for (col in 0 until CAM_W) {
                val yVal = yBuf.get(yRowOff + col * yPixStride).toInt() and 0xFF
                val uvOff = uvRowOff + (col shr 1) * uvPixStride
                val uVal = uBuf.get(uvOff).toInt() and 0xFF
                val vVal = vBuf.get(uvOff).toInt() and 0xFF

                curLuma[yOut] = yVal.toByte()
                nv21[yOut] = yVal.toByte()
                if ((row and 1) == 0 && (col and 1) == 0 && uvOut + 1 < nv21.size) {
                    nv21[uvOut++] = vVal.toByte()
                    nv21[uvOut++] = uVal.toByte()
                }

                val yC = (yVal - 16).coerceAtLeast(0)
                val uC = uVal - 128
                val vC = vVal - 128
                val y1192 = 1192 * yC
                val r = ((y1192 + 1634 * vC) shr 10).coerceIn(0, 255)
                val g = ((y1192 - 833 * vC - 400 * uC) shr 10).coerceIn(0, 255)
                val b = ((y1192 + 2066 * uC) shr 10).coerceIn(0, 255)
                argbBuffer[yOut] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                yOut++
            }
        }

        val motionScore: Float
        synchronized(frameLock) {
            latestNv21 = nv21
            val prev = prevLuma
            motionScore = if (prev != null && prev.size == curLuma.size) {
                var changed = 0
                var sampled = 0
                var i = 0
                while (i < curLuma.size) {
                    val diff = abs((curLuma[i].toInt() and 0xFF) - (prev[i].toInt() and 0xFF))
                    if (diff > 28) changed++
                    sampled++
                    i += 4
                }
                if (sampled > 0) changed.toFloat() / sampled.toFloat() else 0f
            } else {
                0f
            }
            prevLuma = curLuma
        }

        activeFrameListener?.invoke(nv21)
        if (recording.get()) return

        rgbBitmap.setPixels(argbBuffer, 0, CAM_W, 0, 0, CAM_W, CAM_H)
        val count = faceDetector.findFaces(rgbBitmap, detectedBuffer)
        val faces = ArrayList<DetectedFace>(count.coerceAtLeast(0))
        if (count > 0) {
            val mid = PointF()
            for (i in 0 until count) {
                val f = detectedBuffer[i] ?: continue
                if (f.confidence() < 0.40f) continue
                f.getMidPoint(mid)
                val eyeDist = f.eyesDistance()
                val estW = eyeDist * 2.4f
                val estH = estW * 1.25f
                val rect = Rect(
                    (mid.x - estW / 2f).toInt().coerceIn(0, CAM_W),
                    (mid.y - estH / 2f).toInt().coerceIn(0, CAM_H),
                    (mid.x + estW / 2f).toInt().coerceIn(0, CAM_W),
                    (mid.y + estH / 2f).toInt().coerceIn(0, CAM_H)
                )
                faces.add(
                    DetectedFace(
                        id = i,
                        centerX = (mid.x / CAM_W.toFloat()).coerceIn(0f, 1f),
                        centerY = (mid.y / CAM_H.toFloat()).coerceIn(0f, 1f),
                        sizeFraction = ((estW * estH) / (CAM_W * CAM_H)).coerceIn(0f, 1f),
                        name = "",
                        rawRect = rect
                    )
                )
            }
        }
        listener.onFrameAnalyzed(FrameAnalysis(faces, motionScore, now))
    }
}

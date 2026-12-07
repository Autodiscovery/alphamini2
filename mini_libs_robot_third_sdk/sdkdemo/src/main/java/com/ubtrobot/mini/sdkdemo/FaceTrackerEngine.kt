package com.ubtrobot.mini.sdkdemo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.FaceDetector
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.ubtechinc.sauron.api.ActionCallback
import com.ubtechinc.sauron.api.FaceApi
import com.ubtechinc.sauron.api.FaceTrackCallback
import com.ubtechinc.sauron.api.FaceTrackWithRecInfo
import java.util.concurrent.atomic.AtomicBoolean

data class DetectedFace(
    val id: Int,
    val centerX: Float,
    val centerY: Float,
    val sizeFraction: Float,
    val name: String,
    val rawRect: Rect
)

/**
 * Dual-engine face tracker for Alpha Mini 2:
 *  1) Primary: UBTECH NPU-accelerated `FaceApi` (`com.ubtechinc.wk2vision`).
 *  2) Fallback: Android `Camera2` + `android.media.FaceDetector` (320x240 RGB_565, ~5 FPS).
 */
class FaceTrackerEngine(
    private val context: Context,
    private val engineMode: String = "auto",
    private val listener: Listener
) {
    interface Listener {
        fun onEngineReady(engineName: String)
        fun onFaces(faces: List<DetectedFace>)
        fun onError(msg: String)
    }

    companion object {
        private const val TAG = "ShowroomWindow"
        private const val FACE_API_TIMEOUT_SEC = 300
        private const val FACE_API_START_TIMEOUT_MS = 4000L
        private const val CAM_W = 320
        private const val CAM_H = 240
        private const val MAX_CAM_FACES = 3
        private const val MIN_FRAME_INTERVAL_MS = 180L
    }

    private val running = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var usingFaceApi = false
    private var faceApiStarted = false
    private var loggedFirstRect = false

    // Camera2 fallback state
    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var lastFrameTs = 0L
    private val rgb565Buffer = ShortArray(CAM_W * CAM_H)
    private val rgbBitmap = Bitmap.createBitmap(CAM_W, CAM_H, Bitmap.Config.RGB_565)
    private val androidDetector = FaceDetector(CAM_W, CAM_H, MAX_CAM_FACES)
    private val detectedBuffer = arrayOfNulls<FaceDetector.Face>(MAX_CAM_FACES)

    private val faceApiTimeoutRunnable = Runnable {
        if (running.get() && usingFaceApi && !faceApiStarted && engineMode == "auto") {
            Log.w(TAG, "[FACE] FaceApi start timed out after ${FACE_API_START_TIMEOUT_MS}ms; switching to Camera2 fallback")
            stopFaceApi()
            startCamera2Fallback()
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        when (engineMode.lowercase()) {
            "camera2" -> startCamera2Fallback()
            "faceapi" -> startFaceApi()
            else -> startFaceApi()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        mainHandler.removeCallbacksAndMessages(null)
        stopFaceApi()
        stopCamera2Fallback()
    }

    private val faceTrackCallback = object : FaceTrackCallback {
        override fun onStart() {
            if (!running.get()) return
            faceApiStarted = true
            mainHandler.removeCallbacks(faceApiTimeoutRunnable)
            Log.i(TAG, "[FACE] FaceApi/NPU tracking started")
            listener.onEngineReady("FaceApi/NPU")
        }

        override fun onFaceChange(faces: MutableList<FaceTrackWithRecInfo>) {
            if (!running.get()) return
            if (faces.isEmpty()) {
                listener.onFaces(emptyList())
                return
            }
            val mapped = ArrayList<DetectedFace>(faces.size)
            for (info in faces) {
                val r = info.rect
                if (!loggedFirstRect) {
                    loggedFirstRect = true
                    Log.i(TAG, "[FACE] first FaceApi rect=$r name='${info.name}' id=${info.faceId}")
                }
                val frameW = if (r.right > 640 || r.bottom > 480) 1280f else 640f
                val frameH = if (r.right > 640 || r.bottom > 480) 720f else 480f
                val cx = (r.exactCenterX() / frameW).coerceIn(0f, 1f)
                val cy = (r.exactCenterY() / frameH).coerceIn(0f, 1f)
                val area = ((r.width().coerceAtLeast(0) * r.height().coerceAtLeast(0)) / (frameW * frameH))
                    .coerceIn(0f, 1f)
                mapped.add(
                    DetectedFace(
                        id = info.faceId,
                        centerX = cx,
                        centerY = cy,
                        sizeFraction = area,
                        name = info.name ?: "",
                        rawRect = Rect(r)
                    )
                )
            }
            listener.onFaces(mapped)
        }

        override fun onStop() {
            if (!running.get() || !usingFaceApi) return
            Log.i(TAG, "[FACE] FaceApi session window ended; restarting continuous tracking")
            mainHandler.postDelayed({
                if (running.get() && usingFaceApi) {
                    launchFaceTrackCall()
                }
            }, 500L)
        }

        override fun onFail(code: Int, msg: String) {
            Log.w(TAG, "[FACE] FaceApi failed code=$code msg=$msg")
            if (!running.get()) return
            if (engineMode == "auto") {
                stopFaceApi()
                startCamera2Fallback()
            } else {
                listener.onError("FaceApi error $code: $msg")
            }
        }
    }

    private fun startFaceApi() {
        usingFaceApi = true
        faceApiStarted = false
        try {
            runCatching { FaceApi.startSession() }
            launchFaceTrackCall()
            if (engineMode == "auto") {
                mainHandler.postDelayed(faceApiTimeoutRunnable, FACE_API_START_TIMEOUT_MS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "[FACE] FaceApi launch exception: ${t.message}")
            usingFaceApi = false
            if (engineMode == "auto") {
                startCamera2Fallback()
            } else {
                listener.onError("FaceApi exception: ${t.message}")
            }
        }
    }

    private fun launchFaceTrackCall() {
        try {
            FaceApi.faceTrack(FACE_API_TIMEOUT_SEC, false, faceTrackCallback)
        } catch (t: Throwable) {
            Log.w(TAG, "[FACE] faceTrack call failed: ${t.message}")
            if (engineMode == "auto" && running.get()) {
                stopFaceApi()
                startCamera2Fallback()
            }
        }
    }

    private fun stopFaceApi() {
        if (!usingFaceApi) return
        usingFaceApi = false
        faceApiStarted = false
        runCatching {
            FaceApi.stopFaceTrack(object : ActionCallback {
                override fun onSuccess() {}
                override fun onFail(code: Int, msg: String) {}
            })
        }
        runCatching { FaceApi.stopSession() }
    }

    @SuppressLint("MissingPermission")
    private fun startCamera2Fallback() {
        if (!running.get()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            listener.onError("CAMERA permission not granted")
            return
        }

        val thread = HandlerThread("ShowroomCam2").apply { start() }
        camThread = thread
        val handler = Handler(thread.looper)
        camHandler = handler

        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = mgr.cameraIdList.firstOrNull()
        if (camId == null) {
            listener.onError("No Camera2 device available")
            return
        }

        val reader = ImageReader.newInstance(CAM_W, CAM_H, ImageFormat.YUV_420_888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (running.get() && now - lastFrameTs >= MIN_FRAME_INTERVAL_MS) {
                    lastFrameTs = now
                    processCameraImage(img)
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
                try {
                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(reader.surface)
                        set(
                            CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                        )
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
                                    Log.i(TAG, "[FACE] Camera2/FaceDetector ready (${CAM_W}x${CAM_H})")
                                    listener.onEngineReady("Camera2/FaceDetector")
                                }.onFailure {
                                    listener.onError("Camera2 repeating request failed: ${it.message}")
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                listener.onError("Camera2 session configuration failed")
                            }
                        },
                        handler
                    )
                } catch (t: Throwable) {
                    listener.onError("Camera2 preview setup failed: ${t.message}")
                }
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                if (running.get()) listener.onError("Camera2 disconnected")
            }

            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                if (running.get()) listener.onError("Camera2 error=$error")
            }
        }, handler)
    }

    private fun processCameraImage(image: Image) {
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

        var idx = 0
        for (row in 0 until CAM_H) {
            val yRowOff = row * yRowStride
            val uvRowOff = (row shr 1) * uvRowStride
            for (col in 0 until CAM_W) {
                val y = (yBuf.get(yRowOff + col * yPixStride).toInt() and 0xFF) - 16
                val uvOff = uvRowOff + (col shr 1) * uvPixStride
                val u = (uBuf.get(uvOff).toInt() and 0xFF) - 128
                val v = (vBuf.get(uvOff).toInt() and 0xFF) - 128

                val y1192 = 1192 * if (y < 0) 0 else y
                var r = (y1192 + 1634 * v) shr 10
                var g = (y1192 - 833 * v - 400 * u) shr 10
                var b = (y1192 + 2066 * u) shr 10
                r = r.coerceIn(0, 255)
                g = g.coerceIn(0, 255)
                b = b.coerceIn(0, 255)

                rgb565Buffer[idx++] = (((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)).toShort()
            }
        }
        rgbBitmap.setPixels(
            IntArray(CAM_W * CAM_H) { i ->
                val p = rgb565Buffer[i].toInt() and 0xFFFF
                val r = ((p shr 11) and 0x1F) shl 3
                val g = ((p shr 5) and 0x3F) shl 2
                val b = (p and 0x1F) shl 3
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            },
            0, CAM_W, 0, 0, CAM_W, CAM_H
        )

        val count = androidDetector.findFaces(rgbBitmap, detectedBuffer)
        if (count <= 0) {
            listener.onFaces(emptyList())
            return
        }
        val mid = PointF()
        val mapped = ArrayList<DetectedFace>(count)
        for (i in 0 until count) {
            val f = detectedBuffer[i] ?: continue
            if (f.confidence() < 0.40f) continue
            f.getMidPoint(mid)
            val eyeDist = f.eyesDistance()
            val estWidth = eyeDist * 2.4f
            val estHeight = estWidth * 1.25f
            val rect = Rect(
                (mid.x - estWidth / 2f).toInt().coerceIn(0, CAM_W),
                (mid.y - estHeight / 2f).toInt().coerceIn(0, CAM_H),
                (mid.x + estWidth / 2f).toInt().coerceIn(0, CAM_W),
                (mid.y + estHeight / 2f).toInt().coerceIn(0, CAM_H)
            )
            mapped.add(
                DetectedFace(
                    id = i,
                    centerX = (mid.x / CAM_W.toFloat()).coerceIn(0f, 1f),
                    centerY = (mid.y / CAM_H.toFloat()).coerceIn(0f, 1f),
                    sizeFraction = ((estWidth * estHeight) / (CAM_W * CAM_H)).coerceIn(0f, 1f),
                    name = "",
                    rawRect = rect
                )
            )
        }
        listener.onFaces(mapped)
    }

    private fun stopCamera2Fallback() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        camThread?.quitSafely()
        camThread = null
        camHandler = null
    }
}

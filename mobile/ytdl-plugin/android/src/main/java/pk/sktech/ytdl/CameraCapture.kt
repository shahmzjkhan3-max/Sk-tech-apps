package pk.sktech.ytdl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream

/**
 * Low-bandwidth camera stream for SK Call. Grabs frames from the front (or back) camera, scales them
 * small, turns them the right way up, and hands them over as small JPEGs — cheap enough to send over
 * a slow link. The call layer throttles how often they go out, so video degrades gracefully while
 * the voice stays clear.
 */
class CameraCapture(
    private val ctx: Context,
    @Volatile var front: Boolean,
    @Volatile var quality: Int,   // mutable so the call can adapt it to the network speed
    private val onJpeg: (ByteArray) -> Unit,
) {
    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile private var closed = false
    private var sensorRot = 0

    fun start() {
        closed = false
        thread = HandlerThread("sk-cam").apply { start() }
        handler = Handler(thread!!.looper)
        open()
    }

    private fun pickCamera(): String? {
        val wantFacing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        var fallback: String? = null
        for (id in mgr.cameraIdList) {
            val c = mgr.getCameraCharacteristics(id)
            if (fallback == null) fallback = id
            if (c.get(CameraCharacteristics.LENS_FACING) == wantFacing) return id
        }
        return fallback
    }

    @Suppress("MissingPermission")
    private fun open() {
        try {
            val id = pickCamera() ?: return
            val ch = mgr.getCameraCharacteristics(id)
            sensorRot = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            // pick a size the camera supports that is CLEAR enough but still light on bandwidth.
            // (Earlier this chose the SMALLEST size, which looked pixelated/"phata hua" on a big
            //  screen.) Target ~480x360; pick the supported size whose area is closest to that.
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
            val targetArea = 480 * 360
            val size = sizes.filter { it.width in 320..960 && it.height in 240..960 }
                .minByOrNull { Math.abs(it.width * it.height - targetArea) }
                ?: sizes.filter { it.width in 240..1280 }.minByOrNull { Math.abs(it.width * it.height - targetArea) }
                ?: sizes.minByOrNull { it.width * it.height }
            val w = size?.width ?: 640; val h = size?.height ?: 480
            val ir = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 2)
            reader = ir
            ir.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try { if (!closed) onJpeg(toJpeg(img)) } catch (e: Exception) {} finally { img.close() }
            }, handler)
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    device = cam
                    try {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(ir.surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        }
                        cam.createCaptureSession(listOf(ir.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (closed) { s.close(); return }
                                session = s
                                try { s.setRepeatingRequest(req.build(), null, handler) } catch (e: Exception) {}
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {}
                        }, handler)
                    } catch (e: Exception) {}
                }
                override fun onDisconnected(cam: CameraDevice) { cam.close(); if (device === cam) device = null }
                override fun onError(cam: CameraDevice, error: Int) { cam.close(); if (device === cam) device = null }
            }, handler)
        } catch (e: Exception) {}
    }

    fun switch() {
        front = !front
        closeCamera()
        if (!closed) open()
    }

    fun stop() {
        closed = true
        closeCamera()
        try { thread?.quitSafely() } catch (e: Exception) {}
        thread = null; handler = null
    }

    private fun closeCamera() {
        try { session?.close() } catch (e: Exception) {}
        try { device?.close() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        session = null; device = null; reader = null
    }

    // ---------- YUV_420_888 → oriented small JPEG ----------
    private fun toJpeg(img: Image): ByteArray {
        val nv21 = yuv420ToNv21(img)
        val yuv = YuvImage(nv21, ImageFormat.NV21, img.width, img.height, null)
        val tmp = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, img.width, img.height), quality.coerceIn(20, 80), tmp)
        var bmp = BitmapFactory.decodeByteArray(tmp.toByteArray(), 0, tmp.size()) ?: return tmp.toByteArray()
        // rotate the right way up (and mirror the front camera so it looks like a mirror)
        val rot = if (front) (sensorRot + 360) % 360 else sensorRot
        val m = Matrix()
        if (front) { m.postRotate(rot.toFloat()); m.postScale(-1f, 1f) } else m.postRotate(rot.toFloat())
        if (!m.isIdentity) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(20, 80), out)
        return out.toByteArray()
    }

    private fun yuv420ToNv21(img: Image): ByteArray {
        val w = img.width; val h = img.height
        val ySize = w * h
        val nv21 = ByteArray(ySize + ySize / 2)
        val y = img.planes[0]; val u = img.planes[1]; val v = img.planes[2]
        // Y
        var pos = 0
        val yBuf = y.buffer; val yRow = y.rowStride
        for (row in 0 until h) {
            val start = row * yRow
            yBuf.position(start)
            yBuf.get(nv21, pos, w)
            pos += w
        }
        // VU interleaved
        val uBuf = u.buffer; val vBuf = v.buffer
        val uRow = u.rowStride; val uPix = u.pixelStride
        val vRow = v.rowStride; val vPix = v.pixelStride
        val cw = w / 2; val cvh = h / 2
        for (row in 0 until cvh) {
            for (col in 0 until cw) {
                val vi = row * vRow + col * vPix
                val ui = row * uRow + col * uPix
                nv21[pos++] = vBuf.get(vi)
                nv21[pos++] = uBuf.get(ui)
            }
        }
        return nv21
    }
}

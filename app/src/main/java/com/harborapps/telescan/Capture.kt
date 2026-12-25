package com.harborapps.telescan

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

data class CaptureUi(
    val ready: Boolean = false, val locking: Boolean = false, val locked: Boolean = false, val auto: Boolean = true, val torch: Boolean = false,
    val count: Int = 0, val laps: Int = 0, val turn: Float = 0f, val overlap: Float = 1f, val speed: Float = 0f, val light: Float = 0.5f, val detail: Float = 1f, val blurred: Int = 0, val behind: Boolean = false,
    val busy: Boolean = false, val error: String? = null,
)

/**
 * Camera2 capture for scanning. Works from the preview picture only: no motion sensors, no depth sensor.
 * Focus, exposure and white balance stay fixed for the whole scan, because the engine solves for a single lens.
 */
@SuppressLint("MissingPermission")
class Capture(private val ctx: Context, private val lens: Lens, private val dir: File) {
    val ui = MutableStateFlow(CaptureUi(count = dir.listFiles { f -> f.name.endsWith(".jpg") }?.size ?: 0))
    @Volatile var focusMm = 0.0; private set
    private val thread = HandlerThread("camera").apply { start() }; private val h = Handler(thread.looper)
    private val work = HandlerThread("guide").apply { start() }; private val wh = Handler(work.looper)
    private var cam: CameraDevice? = null; private var session: CameraCaptureSession? = null; private var preview: Surface? = null
    private val jpeg = ImageReader.newInstance(lens.photo.width, lens.photo.height, ImageFormat.JPEG, 3)
    private val yuv = ImageReader.newInstance(lens.analysis.width, lens.analysis.height, ImageFormat.YUV_420_888, 3)
    private val guide = Native.guideNew(); private val shooting = AtomicBoolean(false); @Volatile private var closed = false
    private var frame = 0; private var lastFrame = 0L; private var pace = 0f; private var lastShot = 0L; private var fixedExposure: Pair<Long, Int>? = null; private var last: TotalCaptureResult? = null
    private val sharp = ArrayDeque<Float>(); private var next = (dir.listFiles()?.mapNotNull { it.nameWithoutExtension.toIntOrNull() }?.maxOrNull() ?: -1) + 1; private var lapFrom = 0; private var setLap = false

    fun open(tex: SurfaceTexture) {
        tex.setDefaultBufferSize(lens.preview.width, lens.preview.height); val s = Surface(tex); preview = s
        yuv.setOnImageAvailableListener({ onFrame() }, wh); jpeg.setOnImageAvailableListener({ onJpeg() }, wh)
        try {
            ctx.getSystemService(CameraManager::class.java).openCamera(lens.id, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) { if (closed) { c.close(); return }; cam = c; start(c, s) }
                override fun onDisconnected(c: CameraDevice) { c.close(); cam = null; if (!closed) fail("Another app took over the camera. Go back and open the scan again.") }
                override fun onError(c: CameraDevice, e: Int) { c.close(); cam = null; if (!closed) fail("The camera stopped working (code $e). Close other camera apps and try again.") }
            }, h)
        } catch (e: Exception) { fail("Couldn't open the camera. Check that TeleScan has camera permission.") }
    }
    private fun fail(m: String) { ui.update { it.copy(error = m, ready = false) } }

    @Suppress("DEPRECATION")
    private fun start(c: CameraDevice, s: Surface) = try {
        c.createCaptureSession(listOf(s, yuv.surface, jpeg.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(x: CameraCaptureSession) { if (closed) return; session = x; repeat(); ui.update { it.copy(ready = true) } }
            override fun onConfigureFailed(x: CameraCaptureSession) = fail("This camera can't run a preview and full-size photos together. Choose another lens under Phone and calibration.")
        }, h)
    } catch (e: Exception) { fail("Couldn't start the camera.") }

    private fun has(k: CameraCharacteristics.Key<IntArray>, v: Int) = lens.chars.get(k)?.contains(v) == true
    private fun request(template: Int): CaptureRequest.Builder = cam!!.createCaptureRequest(template).apply {
        // Stabilisation shifts the lens or the picture between shots, which the camera solve would see as error.
        if (lens.hasOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        val st = ui.value; val on = st.locked || st.locking
        if (lens.canFocus) set(CaptureRequest.CONTROL_AF_MODE, if (on || !has(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) CameraMetadata.CONTROL_AF_MODE_AUTO else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        lens.chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a -> val w = a.width() / 6; val hh = a.height() / 6; val r = arrayOf(MeteringRectangle(Rect(a.width() / 2 - w / 2, a.height() / 2 - hh / 2, a.width() / 2 + w / 2, a.height() / 2 + hh / 2), 900))
            if ((lens.chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) set(CaptureRequest.CONTROL_AF_REGIONS, r); if ((lens.chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) set(CaptureRequest.CONTROL_AE_REGIONS, r) }
        if (st.torch) set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        if (st.locked) {
            val fx = fixedExposure
            if (fx != null) { set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF); set(CaptureRequest.SENSOR_EXPOSURE_TIME, fx.first); set(CaptureRequest.SENSOR_SENSITIVITY, fx.second) } else set(CaptureRequest.CONTROL_AE_LOCK, true)
            set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
    }
    private val watch = object : CameraCaptureSession.CaptureCallback() { override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { last = t; if (ui.value.locking) checkLock(t) } }
    private fun repeat() = safely { val b = request(CameraDevice.TEMPLATE_PREVIEW); preview?.let(b::addTarget); b.addTarget(yuv.surface); session?.setRepeatingRequest(b.build(), watch, h) }
    private fun safely(f: () -> Unit) { try { if (!closed && session != null && cam != null) f() } catch (e: Exception) { if (!closed) android.util.Log.w("TeleScan", "camera request failed", e) } }

    private var lockStart = 0L
    /** Focus on the middle of the picture, then hold focus, exposure and colour for the whole scan. */
    fun lock() = h.post { if (ui.value.locked || ui.value.locking) return@post; ui.update { it.copy(locking = true) }; lockStart = SystemClock.elapsedRealtime(); repeat()
        if (lens.canFocus) safely { val b = request(CameraDevice.TEMPLATE_PREVIEW); preview?.let(b::addTarget); b.addTarget(yuv.surface); b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START); session?.capture(b.build(), watch, h) } }
    private fun checkLock(t: TotalCaptureResult) {
        val dt = SystemClock.elapsedRealtime() - lockStart; val af = t.get(CaptureResult.CONTROL_AF_STATE)
        val done = !lens.canFocus || af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED || (af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED && dt > 800)
        if (dt < 500 || (!done && dt < 3500)) return
        t.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { if (it > 0.05f) focusMm = 1000.0 / it }
        // Hand-held photos need a short shutter. Trade it for sensor gain where the phone allows that.
        val e = t.get(CaptureResult.SENSOR_EXPOSURE_TIME); val iso = t.get(CaptureResult.SENSOR_SENSITIVITY); val rng = lens.chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE); val er = lens.chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        if (lens.manualExposure && e != null && iso != null && rng != null && er != null) { val maxIso = minOf(rng.upper, 3200); var ne = minOf(e, 8_000_000L); var ni = (iso.toDouble() * e / ne).toInt(); if (ni > maxIso) { ni = maxIso; ne = (iso.toDouble() * e / ni).toLong() }; fixedExposure = er.clamp(ne) to rng.clamp(ni) }
        ui.update { it.copy(locking = false, locked = true) }; setLap = true; repeat(); h.postDelayed({ shoot() }, 350)
    }

    private fun onFrame() {
        val im = try { yuv.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            if (closed || !ui.value.locked) return; val p = im.planes[0]; frame++
            if (setLap) { setLap = false; Native.guideLap(guide, p.buffer, im.width, im.height, p.rowStride, true); Native.guideKeyframe(guide); lapFrom = next }
            val g = Native.guideFeed(guide, p.buffer, im.width, im.height, p.rowStride) ?: return
            if (frame % 12 == 0 && next - lapFrom >= 18 && Native.guideLap(guide, p.buffer, im.width, im.height, p.rowStride, false)) { lapFrom = next; ui.update { it.copy(laps = it.laps + 1) } }
            // Speed in picture widths per second, so it means the same on a 15 and a 30 frame-a-second phone.
            val dt = ((im.timestamp - lastFrame) / 1e9f).coerceIn(.01f, .5f); lastFrame = im.timestamp; pace = .6f * pace + .4f * g[2] / dt
            ui.update { it.copy(turn = g[0].coerceIn(0f, 1f), overlap = g[1], speed = pace, behind = g[0] > 1.7f, light = g[3], detail = g[4]) }
            if (g[0] >= 1f && pace < .11f && ui.value.auto && ui.value.count < MAX) shoot()
        } finally { im.close() }
    }

    fun shoot() {
        if (closed || !ui.value.locked || !shooting.compareAndSet(false, true)) return; lastShot = SystemClock.elapsedRealtime(); ui.update { it.copy(busy = true) }
        h.post { var sent = false; safely { val b = request(CameraDevice.TEMPLATE_STILL_CAPTURE); b.addTarget(jpeg.surface); b.set(CaptureRequest.JPEG_QUALITY, 95); b.set(CaptureRequest.JPEG_ORIENTATION, 0)
            session?.capture(b.build(), object : CameraCaptureSession.CaptureCallback() { override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) = finishShot() }, h); sent = true }
            if (!sent) finishShot() }
        h.postDelayed({ if (shooting.get() && SystemClock.elapsedRealtime() - lastShot > 4900) finishShot() }, 5000)
    }
    private fun finishShot() { shooting.set(false); ui.update { it.copy(busy = false) } }

    private fun onJpeg() {
        val im = try { jpeg.acquireNextImage() } catch (e: Exception) { null } ?: return; var ok = false
        try {
            val b = im.planes[0].buffer; val bytes = ByteArray(b.remaining()); b.get(bytes); if (closed) return; val f = File(dir, "%04d.jpg".format(next)); f.writeBytes(bytes)
            // Compare sharpness with the recent photos. A clearly softer one is dropped and retaken.
            val bmp = Store.decode(f, 1000); val s = if (bmp != null) Native.sharpness(bmp) else 0f; bmp?.recycle(); val med = sharp.sorted().let { if (it.size >= 4) it[it.size / 2] else 0f }
            if (bmp == null || (med > 0 && s < 0.45f * med)) { f.delete(); ui.update { it.copy(blurred = it.blurred + 1) }; if (sharp.isNotEmpty() && ui.value.blurred % 4 == 3) sharp.clear() }
            else { sharp.addLast(s); if (sharp.size > 9) sharp.removeFirst(); next++; ok = true; Native.guideKeyframe(guide); ui.update { it.copy(count = it.count + 1, blurred = 0, turn = 0f, behind = false) } }
        } catch (e: Exception) { fail("Couldn't save a photo. The phone may be out of storage.") } finally { im.close(); finishShot(); if (ok) Unit }
    }

    fun undo() = wh.post { val f = dir.listFiles { x -> x.name.endsWith(".jpg") }?.maxByOrNull { it.name } ?: return@post; if (f.delete()) ui.update { it.copy(count = maxOf(0, it.count - 1)) } }
    fun setAuto(v: Boolean) { ui.update { it.copy(auto = v) } }
    fun setTorch(v: Boolean) { ui.update { it.copy(torch = v) }; h.post { repeat() } }

    fun close() {
        if (closed) return; closed = true
        h.post { try { session?.close() } catch (_: Exception) {}; try { cam?.close() } catch (_: Exception) {}; cam = null; session = null; preview?.release()
            wh.post { yuv.close(); jpeg.close(); Native.guideFree(guide); work.quitSafely() }; thread.quitSafely() }
    }
    companion object { const val MAX = 120 }
}

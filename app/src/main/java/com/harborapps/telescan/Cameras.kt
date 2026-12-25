package com.harborapps.telescan

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata as CM
import android.os.Build
import android.util.Size
import java.util.Locale
import kotlin.math.abs

data class Lens(
    val id: String, val chars: CC, val photo: Size, val preview: Size, val analysis: Size, val focalFrac: Double, val rotation: Int,
) {
    private fun caps(c: Int) = chars.get(CC.REQUEST_AVAILABLE_CAPABILITIES)?.contains(c) == true
    val manualExposure get() = caps(CM.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    val canFocus get() = (chars.get(CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f
    val closestMm get() = (chars.get(CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f).let { if (it > 0) 1000f / it else 0f }
    val hasOis get() = chars.get(CC.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(CM.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true
    val hasFlash get() = chars.get(CC.FLASH_INFO_AVAILABLE) == true
    /** Angle of view across the long edge, in degrees. */
    val view get() = if (focalFrac > 0) Math.toDegrees(2 * Math.atan(0.5 / focalFrac)) else 0.0
}

/** Finds cameras on any phone without a device list: everything comes from what the phone itself reports. */
object Cameras {
    private fun is43(s: Size) = abs(s.width / s.height.toDouble() - 4 / 3.0) < 0.02
    private fun near(all: Array<Size>?, w: Int, max: Int): Size? = all?.filter { is43(it) && it.width <= max }?.minByOrNull { abs(it.width - w) } ?: all?.filter { it.width <= max }?.minByOrNull { abs(it.width - w) }

    fun lens(ctx: Context, id: String): Lens? = try {
        val c = ctx.getSystemService(CameraManager::class.java).getCameraCharacteristics(id); val map = c.get(CC.SCALER_STREAM_CONFIGURATION_MAP)
        // Up to about 13 MP: bigger modes on budget sensors are interpolated and add nothing but time.
        val jpg = map?.getOutputSizes(ImageFormat.JPEG); val photo = jpg?.filter { is43(it) && it.width.toLong() * it.height <= 13_500_000 }?.maxByOrNull { it.width.toLong() * it.height } ?: jpg?.maxByOrNull { it.width.toLong() * it.height }
        val pre = near(map?.getOutputSizes(SurfaceTexture::class.java), 1280, 1600); val ana = near(map?.getOutputSizes(ImageFormat.YUV_420_888), 640, 1300)
        if (photo == null || pre == null || ana == null) null else Lens(id, c, photo, pre, ana, focal(c, photo), c.get(CC.SENSOR_ORIENTATION) ?: 90)
    } catch (e: Exception) { null }

    private fun focal(c: CC, out: Size): Double {
        val act = c.get(CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return 0.0; val aw = act.width().toDouble(); val ah = act.height().toDouble()
        val a = out.width / out.height.toDouble(); val crop = if (a >= aw / ah) aw else ah * a   // sensor width that ends up in the photo
        val cal = if (Build.VERSION.SDK_INT >= 28) c.get(CC.LENS_INTRINSIC_CALIBRATION) else null
        if (cal != null && cal.isNotEmpty() && cal[0] > 0) (cal[0] / crop).let { if (it in 0.3..5.0) return it }
        val f = c.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0.0; val phys = c.get(CC.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0.0; val px = c.get(CC.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return 0.0
        if (phys.width <= 0 || f <= 0) return 0.0; return (f * px.width / phys.width / crop).let { if (it in 0.3..5.0) it else 0.0 }
    }

    /** Every rear camera the phone lets apps open. The phone's own main camera is listed first. */
    fun rear(ctx: Context): List<Lens> = try {
        val m = ctx.getSystemService(CameraManager::class.java)
        val back = m.cameraIdList.filter { m.getCameraCharacteristics(it).get(CC.LENS_FACING) == CM.LENS_FACING_BACK }.ifEmpty { m.cameraIdList.toList() }
        back.mapNotNull { lens(ctx, it) }
    } catch (e: Exception) { emptyList() }

    fun chosen(ctx: Context): Lens? { val all = rear(ctx); val want = Settings(ctx).cameraId; return all.firstOrNull { it.id == want } ?: all.firstOrNull() }

    /** Plain-text report of everything the phone exposes, including cameras hidden from the normal list. */
    fun report(ctx: Context): String = buildString {
        appendLine("TeleScan camera report"); appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"); appendLine("TeleScan ${ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName}"); appendLine()
        val m = ctx.getSystemService(CameraManager::class.java); val listed = try { m.cameraIdList.toList() } catch (e: Exception) { emptyList() }
        val physical = mutableSetOf<String>(); val pairs = try { if (Build.VERSION.SDK_INT >= 30) m.concurrentCameraIds.map { it.toString() } else emptyList() } catch (e: Exception) { emptyList() }
        fun one(id: String, tag: String) {
            val c = try { m.getCameraCharacteristics(id) } catch (e: Exception) { return }
            val face = when (c.get(CC.LENS_FACING)) { CM.LENS_FACING_BACK -> "rear"; CM.LENS_FACING_FRONT -> "front"; else -> "external" }; appendLine("Camera $id ($face, $tag)")
            val lv = when (c.get(CC.INFO_SUPPORTED_HARDWARE_LEVEL)) { 0 -> "limited"; 1 -> "full"; 2 -> "legacy"; 3 -> "level 3"; 4 -> "external"; else -> "?" }; val caps = c.get(CC.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val big = c.get(CC.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }; val sz = c.get(CC.SENSOR_INFO_PHYSICAL_SIZE)
            appendLine("  level: $lv"); appendLine("  largest photo: $big"); appendLine("  focal length: ${c.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString()} mm, sensor: ${sz?.width} x ${sz?.height} mm")
            lens(ctx, id)?.let { appendLine(String.format(Locale.US, "  scan photo: %s, focal/long edge: %.4f, view: %.0f deg", it.photo, it.focalFrac, it.view)) }
            appendLine("  RAW: ${CM.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps}, manual exposure: ${CM.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps}, depth output: ${CM.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT in caps}")
            appendLine("  closest focus: ${c.get(CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE)} dioptres, focus distance scale: ${when (c.get(CC.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)) { 0 -> "uncalibrated"; 1 -> "approximate"; 2 -> "calibrated"; else -> "not reported" }}")
            if (Build.VERSION.SDK_INT >= 28) { appendLine("  factory lens calibration: ${c.get(CC.LENS_INTRINSIC_CALIBRATION)?.joinToString() ?: "none"}"); appendLine("  distortion: ${c.get(CC.LENS_DISTORTION)?.joinToString() ?: "none"}"); appendLine("  position: ${c.get(CC.LENS_POSE_TRANSLATION)?.joinToString() ?: "none"}"); if (c.physicalCameraIds.isNotEmpty()) { physical += c.physicalCameraIds; appendLine("  combines cameras: ${c.physicalCameraIds.joinToString()}") } }
            appendLine()
        }
        listed.forEach { one(it, "open to apps") }; (physical - listed.toSet()).forEach { one(it, "only through a combined camera") }
        (0..9).map { "$it" }.filter { it !in listed && it !in physical }.forEach { one(it, "hidden from the normal list") }
        appendLine("Can run at the same time: ${if (pairs.isEmpty()) "none reported" else pairs.joinToString()}")
        val p = PhoneProfile(ctx, chosen(ctx)?.id ?: ""); appendLine(if (p.known) String.format(Locale.US, "Learned lens: focal %.4f, k1 %.4f, k2 %.4f from %d scans; focus correction %.3f", p.focalFrac, p.k1, p.k2, p.scans, p.focusRatio) else "Learned lens: not calibrated yet")
    }
}

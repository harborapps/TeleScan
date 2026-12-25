package com.harborapps.telescan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** One known length: a ruler span or a caliper reading, against the same span on the model. */
data class Reading(val kind: String, val units: Double, val mm: Double) {
    companion object { const val RULER = "ruler"; const val CALIPER = "caliper" }
}

enum class SizeSource { NONE, ESTIMATE, RULER, CALIPER }

data class ScanMeta(
    val id: String,
    val name: String,
    val created: Long,
    val rotation: Int = 0,          // degrees clockwise to show photos upright
    val focalFrac: Double = 0.0,    // focal length / long photo edge, 0 = unknown
    val cameraId: String = "",
    val focusMm: Double = 0.0,      // distance the lens reported when focus was locked, 0 = unknown
    val calibration: Boolean = false,
    val status: String = NEW,
    val error: String = "",
    val readings: List<Reading> = emptyList(),
    val estimate: Double = 0.0,     // mm per model unit from the phone's focus distance
) {
    /** Caliper readings beat ruler readings, which beat the rough estimate. */
    val source get() = when {
        readings.any { it.kind == Reading.CALIPER } -> SizeSource.CALIPER
        readings.isNotEmpty() -> SizeSource.RULER
        estimate > 0 -> SizeSource.ESTIMATE
        else -> SizeSource.NONE
    }
    private val used get() = if (source == SizeSource.CALIPER) readings.filter { it.kind == Reading.CALIPER } else readings
    /** Least-squares mm per model unit over all readings, so several readings average out. */
    val mmPerUnit: Double get() = when (source) {
        SizeSource.NONE -> 0.0
        SizeSource.ESTIMATE -> estimate
        else -> used.sumOf { it.mm * it.units } / used.sumOf { it.units * it.units }
    }
    /** Largest disagreement between readings, in mm. Needs two or more. */
    val worstMismatch: Double? get() = if (source.ordinal < SizeSource.RULER.ordinal || used.size < 2) null else used.maxOf { abs(it.mm - it.units * mmPerUnit) }

    companion object { const val NEW = "new"; const val WORKING = "working"; const val READY = "ready"; const val FAILED = "failed" }
}

class Store(private val ctx: Context) {
    private val root = File(ctx.filesDir, "scans").apply { mkdirs() }
    fun dir(id: String) = File(root, id)
    fun photosDir(id: String) = File(dir(id), "photos").apply { mkdirs() }
    fun photos(id: String): List<File> = photosDir(id).listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.name } ?: emptyList()
    fun model(id: String) = File(dir(id), "scan.tsn")

    fun create(meta: ScanMeta) = meta.also { photosDir(it.id); save(it) }

    fun save(m: ScanMeta) {
        if (!dir(m.id).exists()) return
        val o = JSONObject().put("name", m.name).put("created", m.created).put("rotation", m.rotation).put("focalFrac", m.focalFrac).put("cameraId", m.cameraId)
            .put("focusMm", m.focusMm).put("calibration", m.calibration).put("status", m.status).put("error", m.error).put("estimate", m.estimate)
            .put("readings", JSONArray().apply { m.readings.forEach { put(JSONObject().put("kind", it.kind).put("units", it.units).put("mm", it.mm)) } })
        val tmp = File(dir(m.id), "meta.tmp"); tmp.writeText(o.toString()); tmp.renameTo(File(dir(m.id), "meta.json"))
    }

    fun load(id: String): ScanMeta? = try {
        val o = JSONObject(File(dir(id), "meta.json").readText()); val r = o.getJSONArray("readings")
        ScanMeta(id, o.getString("name"), o.getLong("created"), o.getInt("rotation"), o.getDouble("focalFrac"), o.getString("cameraId"), o.getDouble("focusMm"), o.getBoolean("calibration"),
            o.getString("status"), o.getString("error"), (0 until r.length()).map { val q = r.getJSONObject(it); Reading(q.getString("kind"), q.getDouble("units"), q.getDouble("mm")) }, o.getDouble("estimate"))
    } catch (e: Exception) { null }

    fun list(): List<ScanMeta> = root.listFiles()?.mapNotNull { load(it.name) }?.sortedByDescending { it.created } ?: emptyList()
    fun delete(id: String) { dir(id).deleteRecursively() }

    fun thumb(id: String, rotation: Int): Bitmap? = photos(id).firstOrNull()?.let { decode(it, 320, rotation) }

    companion object {
        fun newId() = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        fun defaultName() = "Scan " + SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date())

        /** Decodes to at least [edge] pixels on the long side where possible, using power-of-two reduction. */
        fun decode(f: File, edge: Int, rotation: Int = 0): Bitmap? {
            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, b)
            val long = maxOf(b.outWidth, b.outHeight); if (long <= 0) return null
            var s = 1; while (long / (s * 2) >= edge) s *= 2
            val o = BitmapFactory.Options().apply { inSampleSize = s; inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bmp = BitmapFactory.decodeFile(f.path, o) ?: return null
            return if (rotation == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
        }
    }
}

/** What TeleScan has learned about this phone's camera. One entry per lens. */
class PhoneProfile(ctx: Context, private val cameraId: String) {
    private val p = ctx.getSharedPreferences("phone", Context.MODE_PRIVATE)
    private fun d(k: String) = p.getString("$cameraId.$k", null)?.toDoubleOrNull() ?: 0.0
    val focalFrac get() = d("f"); val k1 get() = d("k1"); val k2 get() = d("k2")
    val focusRatio get() = d("focus")     // true distance / reported focus distance
    val scans get() = p.getInt("$cameraId.n", 0)
    val when_ get() = p.getLong("$cameraId.when", 0)
    val method get() = p.getString("$cameraId.method", "") ?: ""
    val known get() = focalFrac > 0

    fun learnLens(f: Double, a: Double, b: Double) {
        val n = minOf(scans, 4); fun mix(old: Double, new: Double) = if (known) (old * n + new) / (n + 1) else new
        val nf = mix(focalFrac, f); val na = mix(k1, a); val nb = mix(k2, b)
        p.edit().putString("$cameraId.f", "$nf").putString("$cameraId.k1", "$na").putString("$cameraId.k2", "$nb").putInt("$cameraId.n", scans + 1).apply()
    }
    fun learnFocus(ratio: Double, how: String) { if (ratio in 0.3..3.0) p.edit().putString("$cameraId.focus", "$ratio").putLong("$cameraId.when", System.currentTimeMillis()).putString("$cameraId.method", how).apply() }
    fun forget() { p.edit().apply { listOf("f", "k1", "k2", "focus", "n", "when", "method").forEach { remove("$cameraId.$it") } }.apply() }
}

class Settings(ctx: Context) {
    private val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var inches get() = p.getBoolean("inches", false); set(v) = p.edit().putBoolean("inches", v).apply()
    var detail get() = p.getInt("detail", 1); set(v) = p.edit().putInt("detail", v).apply()
    var cameraId get() = p.getString("camera", "") ?: ""; set(v) = p.edit().putString("camera", v).apply()
}

fun length(mm: Double, inches: Boolean): String = if (inches) String.format(Locale.US, "%.3f in", mm / 25.4) else if (abs(mm) >= 1000) String.format(Locale.US, "%.1f mm", mm) else String.format(Locale.US, "%.2f mm", mm)
fun percent(f: Float) = "${(f * 100).roundToInt()}%"
/** Accepts 60, 2.5, 5/8 and 2 5/8. */
fun parseLength(s: String): Double? {
    var sum = 0.0; val parts = s.trim().replace(',', '.').split(Regex("\\s+")); if (parts.isEmpty() || parts.size > 2) return null
    for (t in parts) { val q = t.split('/'); val v = if (q.size == 2) { val b = q[1].toDoubleOrNull() ?: return null; if (b == 0.0) return null; (q[0].toDoubleOrNull() ?: return null) / b } else if (q.size == 1) q[0].toDoubleOrNull() ?: return null else return null; if (v < 0) return null; sum += v }
    return sum.takeIf { it > 0 && it.isFinite() }
}

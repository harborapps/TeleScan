package com.harborapps.telescan

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Limits and habits of a printer. Temperatures are the most the slicer will ever ask for. */
data class Printer(val name: String, val x: Double, val y: Double, val z: Double, val maxNozzle: Int, val maxBed: Int, val speed: Double, val accel: Double, val flow: Double, val retract: Double, val nozzle: Double = 0.4, val start: String = START, val end: String = END) {
    fun json(): String = JSONObject().put("x", x).put("y", y).put("z", z).put("mn", maxNozzle).put("mb", maxBed).put("s", speed).put("a", accel).put("f", flow).put("r", retract).put("n", nozzle).put("start", start).put("end", end).toString()
    companion object {
        /** Heats, homes, then lifts clear. The skirt primes the nozzle, so there is no purge line that could miss a small bed. */
        const val START = "M140 S{first_bed}\nM104 S150\nG90\nG28\nG1 Z10 F600\nM190 S{first_bed}\nM109 S{first_nozzle}"
        const val END = "G91\nG1 Z5 F600\nG90\nM104 S0\nM140 S0\nM107\nG28 X\nM84"
        val presets = listOf(
            Printer("Artillery Sidewinder X3 Pro", 240.0, 240.0, 260.0, 300, 100, 100.0, 3000.0, 14.0, 1.2, start = "M140 S{first_bed}\nM104 S150\nG90\nG28\nM420 S1\nG1 Z10 F600\nM190 S{first_bed}\nM109 S{first_nozzle}"),
            Printer("Snapmaker Original", 125.0, 125.0, 125.0, 250, 80, 45.0, 800.0, 6.0, 1.0),
            Printer("Other printer, 220 mm bed", 220.0, 220.0, 250.0, 250, 90, 60.0, 1000.0, 9.0, 1.5),
        )
        fun custom(ctx: Context): Printer? = try { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("printer", null)?.let { t -> val o = JSONObject(t); Printer("My printer", o.getDouble("x"), o.getDouble("y"), o.getDouble("z"), o.getInt("mn"), o.getInt("mb"), o.getDouble("s"), o.getDouble("a"), o.getDouble("f"), o.getDouble("r"), o.getDouble("n"), o.getString("start"), o.getString("end")) } } catch (e: Exception) { null }
        fun saveCustom(ctx: Context, p: Printer) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("printer", p.json()).putString("printerName", "My printer").apply()
        fun all(ctx: Context) = presets + listOfNotNull(custom(ctx))
        fun chosen(ctx: Context): Printer? { val n = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("printerName", null); return all(ctx).firstOrNull { it.name == n } }
        fun choose(ctx: Context, p: Printer) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("printerName", p.name).apply()
    }
}
data class Material(val name: String, val nozzle: Int, val bed: Int, val density: Double, val fan: Double, val flow: Double, val speed: Double)
val materials = listOf(Material("PLA", 210, 60, 1.24, 1.0, 1.0, 1.0), Material("PETG", 238, 75, 1.27, .45, .8, .8), Material("ABS", 245, 95, 1.04, .0, .9, .8), Material("TPU", 222, 45, 1.21, .6, .3, .4))

data class PrintJob(val printer: Printer, val material: Int = 0, val layer: Int = 1, val infill: Int = 1, val walls: Int = 3, val supports: Boolean = false, val brim: Boolean = false) {
    val layerMm get() = listOf(.12, .2, .28)[layer] * printer.nozzle / .4; val infillPart get() = listOf(.08, .15, .35, 1.0)[infill]
    fun settings(): DoubleArray { val m = materials[material]; val t = minOf(m.nozzle, printer.maxNozzle).toDouble(); val b = minOf(m.bed, printer.maxBed).toDouble(); val sp = printer.speed * m.speed
        return doubleArrayOf(printer.x, printer.y, printer.z, printer.nozzle, 1.75, m.density, layerMm, maxOf(layerMm, .5 * printer.nozzle) , walls.toDouble(), maxOf(.8, layerMm * 4), infillPart, if (supports) 1.0 else 0.0, if (brim) 5.0 else 0.0, t, minOf(t + 5, printer.maxNozzle.toDouble()), b, b, sp, sp * .6, minOf(20.0, sp), minOf(150.0, printer.speed * 1.8), printer.accel, printer.flow * m.flow, printer.retract, 35.0, m.fan) }
}

/** Wraps the engine's model part in the small zip container that makes it a .3mf file. */
fun zip3mf(model: File, out: File) = ZipOutputStream(out.outputStream().buffered()).use { z ->
    fun put(n: String, t: String) { z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() }
    put("[Content_Types].xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"model\" ContentType=\"application/vnd.ms-package.3dmanufacturing-3dmodel+xml\"/></Types>")
    put("_rels/.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Target=\"/3D/3dmodel.model\" Id=\"rel0\" Type=\"http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel\"/></Relationships>")
    z.putNextEntry(ZipEntry("3D/3dmodel.model")); model.inputStream().use { it.copyTo(z) }; z.closeEntry()
}

/** Turns a model so that a face with this normal ends up on the bed. Row-major 3x3, applied after [old]. */
fun layOn(old: FloatArray, n: FloatArray): FloatArray { val c = -n[2]; if (c > .9999f) return old; if (c < -.9999f) return mul(floatArrayOf(1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, -1f), old)
    val vx = -n[1]; val vy = n[0]; val k = 1 / (1 + c)  // axis = n x (0,0,-1)
    return mul(floatArrayOf(c + vx * vx * k, vx * vy * k, vy, vx * vy * k, c + vy * vy * k, -vx, -vy, vx, c), old) }
fun mul(a: FloatArray, b: FloatArray) = FloatArray(9) { i -> (0..2).sumOf { (a[i / 3 * 3 + it] * b[it * 3 + i % 3]).toDouble() }.toFloat() }
val turnX = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f); val turnY = floatArrayOf(0f, 0f, 1f, 0f, 1f, 0f, -1f, 0f, 0f); val turnZ = floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f); val upright = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

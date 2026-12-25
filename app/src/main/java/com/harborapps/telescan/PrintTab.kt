package com.harborapps.telescan

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/** Owns one print-ready part in millimetres. */
class OpenPart(private val p: Long) {
    private val m = Mutex(); private var shut = false; val info: FloatArray = Native.partInfo(p); val mesh = MeshData.ofPart(p)
    suspend fun <T> use(f: (Long) -> T): T? = withContext(Dispatchers.Default) { m.withLock { if (shut) null else f(p) } }
    @OptIn(DelicateCoroutinesApi::class) fun close() { GlobalScope.launch(Dispatchers.Default) { m.withLock { if (!shut) { shut = true; Native.partFree(p) } } } }
    val size get() = Triple(info[4] - info[1], info[5] - info[2], info[6] - info[3]); val overhang get() = info[10]
    companion object {
        /** Returns the part, or a message saying why it can't be made. */
        suspend fun make(m: OpenModel, mm: Double, flatten: Boolean, maxTris: Int, maxErr: Float, rot: FloatArray): Result<OpenPart> { val e = arrayOfNulls<String>(1); val h = m.use { Native.partNew(it, mm.toFloat(), flatten, maxTris, maxErr, rot, e) } ?: 0L; return if (h != 0L) Result.success(withContext(Dispatchers.Default) { OpenPart(h) }) else Result.failure(Exception(e[0] ?: "Couldn't prepare the model.")) }
    }
}

class PrintState { var part by mutableStateOf<OpenPart?>(null); var error by mutableStateOf<String?>(null); var rot by mutableStateOf(upright); var flatten by mutableStateOf(true); var stats by mutableStateOf<DoubleArray?>(null); var layer by mutableIntStateOf(0); var path by mutableStateOf(FloatArray(0)); var laying by mutableStateOf(false); var file: File? = null
    fun drop() { stats = null; path = FloatArray(0) } }

/** One layer of the sliced print, seen from above. */
@Composable fun LayerView(s: PrintState, p: Printer, modifier: Modifier) = Canvas(modifier.background(Ink)) {
    val part = s.part ?: return@Canvas; val (w, d, _) = part.size; val span = maxOf(w, d) + 14f; val k = minOf(size.width, size.height) / span; val c = Offset(size.width / 2, size.height / 2)
    val bed = Offset((p.x * k / 2).toFloat(), (p.y * k / 2).toFloat()); drawRect(InkSoft, c - bed, androidx.compose.ui.geometry.Size(bed.x * 2, bed.y * 2)); val a = s.path; if (a.isEmpty()) return@Canvas; var i = 1
    val col = listOf(Color(0xFFF7C325), Color(0xFFC79A17), Color(0xFF8FB4C4), Color(0xFF5F8798), Color(0xFFD98A7E), Color(0xFFBFD0D7)); val stroke = Stroke((p.nozzle * k).toFloat() * .85f, cap = StrokeCap.Round, join = StrokeJoin.Round); val paths = Array(6) { Path() }
    while (i + 2 < a.size) { val t = a[i].toInt().coerceIn(0, 5); val closed = a[i + 1] > 0; val n = a[i + 2].toInt(); i += 3; if (i + 2 * n > a.size) break; for (q in 0 until n) { val x = c.x + a[i + 2 * q] * k; val y = c.y - a[i + 2 * q + 1] * k; if (q == 0) paths[t].moveTo(x, y) else paths[t].lineTo(x, y) }; if (closed) paths[t].close(); i += 2 * n }
    for (t in 5 downTo 0) drawPath(paths[t], col[t], style = stroke)
}

@Composable fun PrintTab(meta: ScanMeta, s: PrintState) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope(); var printer by remember { mutableStateOf(Printer.chosen(ctx)) }; var job by remember { mutableStateOf(PrintJob(printer ?: Printer.presets[2])) }; var menu by remember { mutableStateOf(false) }; var edit by remember { mutableStateOf(false) }; var busy by remember { mutableStateOf(false) }; var msg by remember { mutableStateOf<String?>(null) }
    fun set(j: PrintJob) { job = j; s.drop(); msg = null }
    if (meta.source < SizeSource.RULER) Text(if (meta.source == SizeSource.NONE) "Size isn't set, so this would print at a guessed size. Set it on the Size tab first." else "Only a rough size is set. Add a ruler or caliper reading on the Size tab for parts that have to fit.", color = Tape, style = MaterialTheme.typography.bodyMedium)
    val part = s.part; if (part == null) { Text(s.error ?: "Preparing the part", color = Paper); return }
    Row(verticalAlignment = Alignment.CenterVertically) { Text("Printer", Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.titleMedium); Box { Quiet(printer?.name ?: "Choose your printer", dark = true) { menu = true }; DropdownMenu(menu, { menu = false }) { Printer.all(ctx).forEach { p -> DropdownMenuItem({ Text(p.name) }, { menu = false; Printer.choose(ctx, p); printer = p; set(job.copy(printer = p)) }) }; DropdownMenuItem({ Text(if (Printer.custom(ctx) == null) "Set up my own" else "Change my own") }, { menu = false; edit = true }) } } }
    val (w, d, h) = part.size; val p = printer; if (p == null) { Text("Pick a printer to slice for. For Bambu Lab and others with their own file type, export 3MF instead.", color = Pale, style = MaterialTheme.typography.bodyMedium); if (edit) PrinterDialog(Printer.custom(ctx) ?: Printer.presets[2], { edit = false }) { Printer.saveCustom(ctx, it); printer = Printer.custom(ctx); set(job.copy(printer = it)); edit = false }; return }
    val fits = w + 6 + (if (job.brim) 10 else 0) <= p.x && d + 6 + (if (job.brim) 10 else 0) <= p.y && h <= p.z
    Text(String.format(Locale.US, "%.1f × %.1f × %.1f mm on a %.0f × %.0f × %.0f mm printer", w, d, h, p.x, p.y, p.z) + (if (fits) "" else ". It doesn't fit. Turn it, or use a bigger printer."), color = if (fits) Pale else Tape, style = MaterialTheme.typography.bodyMedium)
    val st = s.stats
    if (st != null) { val n = st[0].toInt(); val t = st[1].toInt(); Text(String.format(Locale.US, "About %d h %02d min, %.1f m of filament, %.0f g", t / 3600, t / 60 % 60, st[2] / 1000, st[3]), color = Paper, style = MaterialTheme.typography.titleMedium); Text("Layer ${s.layer + 1} of $n", color = Pale); Slider(s.layer.toFloat(), { s.layer = it.roundToInt() }, valueRange = 0f..(n - 1).coerceAtLeast(1).toFloat(), colors = SliderDefaults.colors(thumbColor = Tape, activeTrackColor = Tape, inactiveTrackColor = Mid))
        val name = meta.name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "scan" }; val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u -> val f = s.file; if (u != null && f != null) scope.launch { msg = if (withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openOutputStream(u)!!.use { o -> f.inputStream().use { it.copyTo(o) } } }.isSuccess }) "Saved. Watch the first layer when you print it." else "Couldn't save the file. Check free storage." } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Primary("Save G-code", Modifier.weight(1f)) { save.launch("$name.gcode") }; Primary("Share", Modifier.weight(1f)) { s.file?.let { share(ctx, it) } } }; msg?.let { Text(it, color = Paper) }; Quiet("Change settings", dark = true) { s.drop() }; return }
    Row { Quiet(if (s.laying) "Tap a side" else "Lay on a side", dark = true) { s.laying = !s.laying }; Quiet("Tip", dark = true) { s.rot = mul(turnX, s.rot) }; Quiet("Roll", dark = true) { s.rot = mul(turnY, s.rot) }; Quiet("Reset", dark = true) { s.rot = upright } }
    @Composable fun row(t: String, o: List<String>, v: Int, f: (Int) -> Unit) { Text(t, color = Paper, style = MaterialTheme.typography.bodyMedium); Choice(o, v, Modifier.fillMaxWidth(), dark = true, onPick = f) }
    row("Material", materials.map { it.name }, job.material) { set(job.copy(material = it)) }; row("Layer height", (0..2).map { String.format(Locale.US, "%.2f mm", job.copy(layer = it).layerMm) }, job.layer) { set(job.copy(layer = it)) }; row("Infill", listOf("8%", "15%", "35%", "Solid"), job.infill) { set(job.copy(infill = it)) }; row("Walls", listOf("2", "3", "4", "5"), job.walls - 2) { set(job.copy(walls = it + 2)) }
    Check("Supports", job.supports) { set(job.copy(supports = it)) }; if (!job.supports && part.overhang > 25) Text("Some areas hang over empty space, so it probably needs supports.", color = Tape, style = MaterialTheme.typography.bodyMedium); Check("Brim, for a better grip on the bed", job.brim) { set(job.copy(brim = it)) }; Check("Make flat sides truly flat", s.flatten) { s.flatten = it }
    val mt = materials[job.material]; if (mt.nozzle > p.maxNozzle || mt.bed > p.maxBed) Text("${mt.name} prefers ${mt.nozzle}°C with a ${mt.bed}°C bed. This printer is held to ${p.maxNozzle}°C and ${p.maxBed}°C.", color = Tape, style = MaterialTheme.typography.bodyMedium)
    Primary(if (busy) "Slicing" else "Slice", Modifier.fillMaxWidth(), enabled = !busy && fits) { busy = true; msg = null; scope.launch { val f = File(File(ctx.cacheDir, "exports").apply { mkdirs() }, "print.gcode"); val nm = meta.name; val e = part.use { Native.slice(it, job.settings(), p.start, p.end) }; val r = if (e == null) part.use { Native.sliceSave(it, f.path, nm) } else null; busy = false; if (r == null) msg = e ?: "Couldn't write the G-code. Check free storage." else { s.file = f; s.layer = 0; s.stats = r } } }; msg?.let { Text(it, color = Tape) }
    if (edit) PrinterDialog(Printer.custom(ctx) ?: p, { edit = false }) { Printer.saveCustom(ctx, it); printer = Printer.custom(ctx); set(job.copy(printer = it)); edit = false }
}

fun share(ctx: Context, f: File) { val u = FileProvider.getUriForFile(ctx, "com.harborapps.telescan.files", f); ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share ${f.name}")) }

@Composable fun Check(t: String, v: Boolean, on: Boolean = true, f: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = on) { f(!v) }, verticalAlignment = Alignment.CenterVertically) { Text(t, Modifier.weight(1f), color = if (on) Paper else Mid); Switch(v && on, { f(it) }, enabled = on, colors = SwitchDefaults.colors(checkedTrackColor = Tape, checkedThumbColor = Ink)) }

@Composable private fun PrinterDialog(from: Printer, cancel: () -> Unit, save: (Printer) -> Unit) {
    val num = remember { mutableStateMapOf("x" to from.x, "y" to from.y, "z" to from.z, "n" to from.nozzle, "mn" to from.maxNozzle.toDouble(), "mb" to from.maxBed.toDouble(), "s" to from.speed, "a" to from.accel, "f" to from.flow, "r" to from.retract).let { m -> mutableStateMapOf<String, String>().apply { m.forEach { (k, v) -> put(k, if (v % 1 == 0.0) "${v.toInt()}" else "$v") } } } }; var st by remember { mutableStateOf(from.start) }; var en by remember { mutableStateOf(from.end) }
    val lim = mapOf("x" to 50.0..1000.0, "y" to 50.0..1000.0, "z" to 50.0..1500.0, "n" to .15..1.2, "mn" to 170.0..320.0, "mb" to 0.0..130.0, "s" to 10.0..400.0, "a" to 100.0..20000.0, "f" to 1.0..40.0, "r" to 0.0..10.0); val v = num.mapValues { it.value.toDoubleOrNull() }; val ok = lim.all { (k, r) -> v[k]?.let { it in r } == true }
    AlertDialog(cancel, { Quiet("Save printer", enabled = ok) { save(Printer("My printer", v["x"]!!, v["y"]!!, v["z"]!!, v["mn"]!!.toInt(), v["mb"]!!.toInt(), v["s"]!!, v["a"]!!, v["f"]!!, v["r"]!!, v["n"]!!, st, en)) } }, title = { Text("My printer") }, dismissButton = { Quiet("Cancel", onClick = cancel) }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        @Composable fun f(k: String, t: String) = OutlinedTextField(num[k] ?: "", { num[k] = it.take(8) }, Modifier.fillMaxWidth(), label = { Text(t) }, singleLine = true, isError = v[k]?.let { it in lim[k]!! } != true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        f("x", "Bed width, mm"); f("y", "Bed depth, mm"); f("z", "Height, mm"); f("n", "Nozzle, mm"); f("mn", "Hottest nozzle temperature, °C"); f("mb", "Hottest bed temperature, °C"); f("s", "Print speed, mm/s"); f("a", "Acceleration, mm/s²"); f("f", "Most plastic per second, mm³"); f("r", "Retraction, mm (about 1 for direct drive, 5 for a Bowden tube)")
        OutlinedTextField(st, { st = it }, Modifier.fillMaxWidth(), label = { Text("Start G-code") }); OutlinedTextField(en, { en = it }, Modifier.fillMaxWidth(), label = { Text("End G-code") }); Text("You can use {first_nozzle}, {first_bed}, {bed_x}, {bed_y} and {bed_z}.", style = MaterialTheme.typography.bodyMedium) } })
}

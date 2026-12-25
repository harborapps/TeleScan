package com.harborapps.telescan

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Owns one open model. All engine calls go through [use], so the model can't be freed while it is being read. */
class OpenModel(private val h: Long) {
    private val m = Mutex(); private var shut = false; val info: DoubleArray = Native.info(h); val used: BooleanArray = Native.photosUsed(h)
    suspend fun <T> use(f: (Long) -> T): T? = withContext(Dispatchers.Default) { m.withLock { if (shut) null else f(h) } }
    @OptIn(DelicateCoroutinesApi::class) fun close() { GlobalScope.launch(Dispatchers.Default) { m.withLock { if (!shut) { shut = true; Native.close(h) } } } }
    val voxel get() = info[7]; val camDist get() = info[8]; val roi get() = info[9]; val hasTable get() = info[11] > 0
}

data class Edits(val table: Boolean = true, val biggest: Boolean = true, val close: Boolean = true, val smooth: Int = 1, val lift: Float = 0f, val radius: Float = 1f)

/** Saves a size reading, and teaches the phone profile from it when the scan was shot with this phone's camera. */
fun addReading(ctx: Context, store: Store, id: String, r: Reading, camDist: Double): ScanMeta? {
    val m = store.load(id) ?: return null; val n = m.copy(readings = m.readings + r); store.save(n)
    if (n.cameraId.isNotEmpty() && n.focusMm > 0) PhoneProfile(ctx, n.cameraId).learnFocus(n.mmPerUnit * camDist / n.focusMm, if (r.kind == Reading.CALIPER) "calipers" else "a ruler"); ScanService.changed.value++; return n
}

@Composable fun ScanPage(id: String, back: () -> Unit, go: (Page) -> Unit) {
    val ctx = LocalContext.current; val store = remember { Store(ctx) }; val tick by ScanService.changed.collectAsState(); val job by ScanService.current.collectAsState(); var bump by remember { mutableIntStateOf(0) }; val meta = remember(tick, bump) { store.load(id) } ?: return Notice("This scan is gone", "It was deleted.", back)
    var menu by remember { mutableStateOf(false) }; var ask by remember { mutableStateOf<String?>(null) }; val live = job?.takeIf { it.id == id }
    Column(Modifier.fillMaxSize()) {
        TopLine(meta.name, dark = true, onBack = back) { Box { Quiet("Options", dark = true) { menu = true }; DropdownMenu(menu, { menu = false }) { DropdownMenuItem({ Text("Rename") }, { menu = false; ask = "rename" }); if (live == null && meta.status != ScanMeta.WORKING) { DropdownMenuItem({ Text("Build again") }, { menu = false; ScanService.start(ctx, id) }); if (meta.cameraId.isNotEmpty()) DropdownMenuItem({ Text("Add photos") }, { menu = false; go(Page.Shoot(id)) }); DropdownMenuItem({ Text("Delete scan") }, { menu = false; ask = "delete" }) } } } }
        when { live != null || meta.status == ScanMeta.WORKING -> Building(live) { ScanService.cancel(ctx, id) }
            meta.status == ScanMeta.READY -> key(tick.takeIf { false } ?: store.model(id).lastModified()) { Ready(id, meta, store, go) { bump++ } }
            else -> Waiting(id, meta, store, go) }
    }
    if (ask == "rename") { var t by remember { mutableStateOf(meta.name) }; AlertDialog({ ask = null }, { Quiet("Rename", enabled = t.isNotBlank()) { store.save(meta.copy(name = t.trim().take(80))); ScanService.changed.value++; ask = null } }, title = { Text("Rename scan") }, text = { OutlinedTextField(t, { t = it }, singleLine = true) }, dismissButton = { Quiet("Cancel") { ask = null } }) }
    if (ask == "delete") AlertDialog({ ask = null }, { Quiet("Delete scan") { ask = null; store.delete(id); ScanService.changed.value++; back() } }, title = { Text("Delete this scan?") }, text = { Text("Its photos and model are removed from this phone. This can't be undone.") }, dismissButton = { Quiet("Cancel") { ask = null } })
}

@Composable private fun Waiting(id: String, meta: ScanMeta, store: Store, go: (Page) -> Unit) { val ctx = LocalContext.current; val n = remember { store.photos(id).size }; val set = remember { Settings(ctx) }; var d by remember { mutableIntStateOf(set.detail) }
    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { val failed = meta.status == ScanMeta.FAILED
        Text(if (failed) "This scan didn't build" else "$n photos ready", color = Paper, style = MaterialTheme.typography.headlineSmall); Text(if (failed) meta.error else "Pick how much detail you want, then build. You can switch to other apps while it works.", color = Pale, style = MaterialTheme.typography.bodyLarge)
        Choice(listOf("Fast", "Standard", "Fine"), d, dark = true) { d = it; set.detail = it }; Primary(if (failed) "Build again" else "Build model", Modifier.fillMaxWidth()) { ScanService.start(ctx, id) }; if (meta.cameraId.isNotEmpty()) Quiet("Add photos", dark = true) { go(Page.Shoot(id)) } } }

@Composable private fun Building(j: JobState?, cancel: () -> Unit) { var now by remember { mutableLongStateOf(System.currentTimeMillis()) }; LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { Text(j?.stage ?: "Waiting for another scan to finish", color = Paper, style = MaterialTheme.typography.headlineSmall); val p = j?.progress ?: 0f; TapeStrip((p * 100).toInt() / 2, 0f, 50); val s = if (j != null) (now - j.started).coerceAtLeast(0) / 1000 else 0
        Text("${percent(p)} done, ${s / 60}:${"%02d".format(s % 60)} so far", color = Pale, style = MaterialTheme.typography.bodyLarge); Text("Carries on if you leave the app. Plugging in the phone helps with bigger scans.", color = Pale, style = MaterialTheme.typography.bodyMedium); Quiet("Cancel", dark = true, onClick = cancel) } }

@Composable private fun ColumnScope.Ready(id: String, meta: ScanMeta, store: Store, go: (Page) -> Unit, changed: () -> Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope(); val inch = remember { Settings(ctx).inches }; var model by remember { mutableStateOf<OpenModel?>(null) }; var bad by remember { mutableStateOf(false) }; val pr = remember { PrintState() }
    LaunchedEffect(Unit) { val h = withContext(Dispatchers.IO) { Native.open(store.model(id).path) }; if (h == 0L) bad = true else model = OpenModel(h) }; DisposableEffect(Unit) { onDispose { model?.close(); pr.part?.close() } }
    if (bad) { Text("The saved model can't be read. Use Options, then Build again.", Modifier.padding(24.dp), color = Paper); return }
    val m = model ?: return Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Opening", color = Pale) }
    var edits by remember { mutableStateOf(Edits()) }; var mesh by remember { mutableStateOf<MeshData?>(null) }; var empty by remember { mutableStateOf(false) }; var tab by remember { mutableIntStateOf(if (meta.calibration && meta.source < SizeSource.RULER) 1 else 0) }; var tool by remember { mutableIntStateOf(0) }; var look by remember { mutableIntStateOf(1) }
    var picks by remember { mutableStateOf<List<FloatArray>>(emptyList()) }; var moved by remember { mutableIntStateOf(0) }; var view by remember { mutableStateOf<ModelView?>(null) }; var caliper by remember { mutableStateOf<DoubleArray?>(null) }
    LaunchedEffect(edits) { delay(120); val e = edits; val r = m.use { h -> Native.edit(h, e.table, e.biggest, e.close, e.smooth, (e.lift * m.roi).toFloat(), if (e.radius >= .999f) 0f else (e.radius * m.roi).toFloat())?.let { q -> MeshData.from(h, q) } }; empty = r == null; if (r != null) { mesh = r; if (tab != 4) view?.setMesh(r) }; picks = emptyList(); caliper = null }
    LaunchedEffect(picks) { caliper = if (picks.size == 2) m.use { Native.caliper(it, picks[0], picks[1], (8 * m.voxel).toFloat()) } else null }
    val mm = meta.mmPerUnit; val sized = meta.source != SizeSource.NONE; val exact = meta.source >= SizeSource.RULER
    // The Print tab works on its own copy in real millimetres, turned the way it will sit on the bed.
    val scale = if (sized) mm else 300 / m.camDist; val printing = tab == 4
    LaunchedEffect(printing, mesh, scale, pr.rot, pr.flatten) { if (!printing || mesh == null) return@LaunchedEffect; val old = pr.part; pr.part = null; pr.drop(); pr.error = null; pr.laying = false; view?.showFresh(null); old?.close(); val r = OpenPart.make(m, scale, pr.flatten, 400_000, .02f, pr.rot); r.fold({ pr.part = it; view?.showFresh(it.mesh) }, { pr.error = it.message }) }
    LaunchedEffect(printing, mm, view) { view?.let { it.gridStep = if (printing) 10f else if (sized) (10 / mm).toFloat() else 0f; if (!printing) it.showFresh(mesh); it.requestRender() } }
    LaunchedEffect(pr.layer, pr.stats) { if (pr.stats != null) pr.path = pr.part?.use { Native.sliceLayer(it, pr.layer) } ?: FloatArray(0) }
    fun len(units: Double) = if (sized) (if (exact) "" else "about ") + length(units * mm, inch) else "size not set"
    Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
        AndroidView({ c -> ModelView(c).also { v -> view = v; v.onMoved = { moved++ }; mesh?.let(v::setMesh) } }, Modifier.fillMaxSize(), onRelease = { it.onPause() }) { v -> v.look = if (tab == 4) 0 else look; v.requestRender()
            v.onTap = { o, d -> if (tab == 4 && pr.laying) scope.launch { pr.part?.use { Native.partPick(it, o[0], o[1], o[2], d[0], d[1], d[2]) }?.let { q -> pr.rot = layOn(pr.rot, floatArrayOf(q[3], q[4], q[5])) } } else if (tab == 1) scope.launch { m.use { Native.pick(it, o[0], o[1], o[2], d[0], d[1], d[2]) }?.let { p -> picks = if (picks.size >= 2) listOf(p) else picks + listOf(p) } } } }
        if (tab == 1) Canvas(Modifier.fillMaxSize()) { moved.let { }; val s = picks.mapNotNull { view?.project(it)?.let { q -> Offset(q.first, q.second) } }; if (s.size == 2) drawLine(Tape, s[0], s[1], 3.dp.toPx()); s.forEach { drawCircle(Ink, 8.dp.toPx(), it); drawCircle(Tape, 6.dp.toPx(), it) } }
        if (tab == 4 && pr.stats != null) LayerView(pr, Printer.chosen(ctx) ?: Printer.presets[2], Modifier.fillMaxSize())
        if (mesh == null || empty) Text(if (empty) "Nothing left. Ease off the crop." else "Preparing the model", Modifier.align(Alignment.Center), color = Paper)
    }
    Column(Modifier.fillMaxWidth().background(InkSoft).padding(12.dp)) {
        Choice(listOf("View", "Size", "Clean up", "Export", "Print"), tab, Modifier.fillMaxWidth(), dark = true) { tab = it }
        Column(Modifier.fillMaxWidth().heightIn(max = 290.dp).verticalScroll(rememberScrollState()).padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { when (tab) {
            0 -> { mesh?.let { q -> Text("${len((q.hi[0] - q.lo[0]).toDouble())} × ${len((q.hi[1] - q.lo[1]).toDouble())} × ${len((q.hi[2] - q.lo[2]).toDouble())}".let { t -> if (sized) t else "Size not set. Open the Size tab to set it." }, color = Paper, style = MaterialTheme.typography.titleMedium) }
                Text("${m.info[13].toInt()} of ${m.info[14].toInt()} photos used, ${"%,d".format(mesh?.triangles ?: 0)} triangles" + (if (sized) ". Photos agree with each other to ${length(m.info[6] * mm, inch)} on average." else "."), color = Pale, style = MaterialTheme.typography.bodyMedium)
                Choice(listOf("Plain", "Colour", "Weak spots"), look, Modifier.fillMaxWidth(), dark = true) { look = it }; if (look == 2) Text("Yellow areas were seen by few photos. Red was filled in, not measured. To fix them: Options, Add photos, then take slow close shots of those places.", color = Pale, style = MaterialTheme.typography.bodyMedium)
                Row { Quiet("Reset view", dark = true) { view?.reframe() } } }
            1 -> SizeTab(meta, picks.size, picks.takeIf { it.size == 2 }?.let { (a, b) -> sqrt((0..2).sumOf { i -> ((a[i] - b[i]) * (a[i] - b[i])).toDouble() }) }, caliper, tool, { tool = it; picks = emptyList() }, { len(it) }, inch, { go(Page.Ruler(id)) }, { r -> addReading(ctx, store, id, r, m.camDist); picks = emptyList(); changed() }) { store.save(meta.copy(readings = emptyList())); ScanService.changed.value++; changed() }
            2 -> {
                @Composable fun sl(t: String, v: Float, r: ClosedFloatingPointRange<Float>, f: (Float) -> Unit) { var x by remember(v) { mutableFloatStateOf(v) }; Text(t, color = Paper); Slider(x, { x = it }, valueRange = r, onValueChangeFinished = { f(x) }, colors = SliderDefaults.colors(thumbColor = Tape, activeTrackColor = Tape, inactiveTrackColor = Mid)) }
                Check(if (m.hasTable) "Remove the table" else "No table found", edits.table, m.hasTable) { edits = edits.copy(table = it) }; Check("Keep only the biggest piece", edits.biggest) { edits = edits.copy(biggest = it) }; Check("Close holes (for 3D printing)", edits.close) { edits = edits.copy(close = it) }
                sl("Cut from the bottom", edits.lift, 0f..0.6f) { edits = edits.copy(lift = it) }; sl("Crop around the middle", edits.radius, .1f..1f) { edits = edits.copy(radius = it) }; sl("Smoothing", edits.smooth.toFloat(), 0f..5f) { edits = edits.copy(smooth = it.roundToInt()) } }
            3 -> ExportTab(meta, m, mm, pr)
            else -> PrintTab(meta, pr) } }
    }
}

@Composable private fun SizeTab(meta: ScanMeta, n: Int, dist: Double?, cal: DoubleArray?, tool: Int, setTool: (Int) -> Unit, len: (Double) -> String, inch: Boolean, ruler: () -> Unit, add: (Reading) -> Unit, clear: () -> Unit) {
    Text(when (meta.source) { SizeSource.NONE -> "Size not set. Use a ruler that's in the photos, or calipers on the object."; SizeSource.ESTIMATE -> "Rough size from this phone's focus distance. It can be off by 10% or more, so add a ruler or caliper reading."; SizeSource.RULER -> "Sized with a ruler"; SizeSource.CALIPER -> "Sized with ${meta.readings.count { it.kind == Reading.CALIPER }} caliper reading${if (meta.readings.count { it.kind == Reading.CALIPER } == 1) "" else "s"}" } + (meta.worstMismatch?.let { ". Readings disagree by up to ${length(it, inch)}." } ?: ""), color = Paper, style = MaterialTheme.typography.bodyLarge)
    Row { Quiet("Size with a ruler", dark = true, onClick = ruler); if (meta.readings.isNotEmpty()) Quiet("Clear readings", dark = true, onClick = clear) }
    Choice(listOf("Measure", "Size with calipers"), tool, Modifier.fillMaxWidth(), dark = true, onPick = setTool)
    if (tool == 0) { Text(if (n < 2) "Tap two points on the model." else "Point to point: ${len(dist ?: 0.0)}", color = Paper, style = if (n < 2) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium); if (cal != null && cal[1] < 15) Text("Face to face, as calipers would read it: ${len(cal[0])}", color = Paper, style = MaterialTheme.typography.titleMedium) }
    else { Text(when { n < 2 -> "Measure across two flat, opposite faces with your calipers. Then tap the middle of each of those faces here."; cal == null -> "Those spots are too small to fit a face to. Tap somewhere flatter."; cal[1] > 15 -> "Those two faces aren't opposite each other. Tap two parallel faces."; else -> "Type what the calipers say." }, color = Pale, style = MaterialTheme.typography.bodyMedium)
        if (n == 2 && cal != null && cal[1] <= 15) LengthEntry("Caliper reading", inch) { add(Reading(Reading.CALIPER, cal[0], it)) } }
}

@Composable fun LengthEntry(label: String, inch: Boolean, save: (Double) -> Unit) { var t by remember { mutableStateOf("") }; var u by remember { mutableIntStateOf(if (inch) 1 else 0) }; val v = parseLength(t)?.let { if (u == 1) it * 25.4 else it }?.takeIf { it in 0.5..20000.0 }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { OutlinedTextField(t, { t = it.take(12) }, Modifier.weight(1f), label = { Text(label) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = if (u == 1) KeyboardType.Text else KeyboardType.Decimal), colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Paper, unfocusedTextColor = Paper, focusedBorderColor = Tape, unfocusedBorderColor = Pale, focusedLabelColor = Tape, unfocusedLabelColor = Pale, cursorColor = Tape)); Choice(listOf("mm", "in"), u, Modifier.width(96.dp), dark = true) { u = it } }
    Primary("Set size", Modifier.fillMaxWidth(), enabled = v != null) { v?.let(save) } }

private class Format(val label: String, val ext: String, val about: String, val part: Boolean, val tris: Int = 400_000, val err: Float = .02f)
private val formats = listOf(Format("3MF", "3mf", "Ready to print. Opens in Orca, Cura, PrusaSlicer and Bambu Studio at the right size, sitting flat on the bed.", true), Format("STL", "stl", "For any slicer. Shape only.", true), Format("STEP", "step", "A solid for CAD, such as FreeCAD or Fusion. Flat sides become real faces. Curves are many small facets.", true, 0, .1f), Format("Light OBJ", "obj", "Fewer triangles, so it's easy to edit in Blender or Tinkercad. Includes colour in Blender.", true, 20_000, .1f), Format("GLB", "glb", "For viewing and sharing. Full colour.", false), Format("PLY", "ply", "For measuring in CloudCompare. Every point, untouched.", false))

@Composable private fun ExportTab(meta: ScanMeta, m: OpenModel, mm: Double, pr: PrintState) { val ctx = LocalContext.current; val scope = rememberCoroutineScope(); var f by remember { mutableIntStateOf(0) }; var msg by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }; val q = formats[f]
    val base = meta.name.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().ifEmpty { "scan" }; val scale = if (mm > 0) mm else 300 / m.camDist
    suspend fun make(): Result<File> { val d = File(ctx.cacheDir, "exports").apply { mkdirs(); listFiles()?.forEach { if (it.name != "print.gcode") it.delete() } }; val o = File(d, "$base.${q.ext}"); val full = Result.failure<File>(Exception("Couldn't write the file. Check free storage."))
        if (!q.part) return if (m.use { Native.export(it, o.path, q.ext, scale.toFloat()) } == true) Result.success(o) else full
        val p = OpenPart.make(m, scale, pr.flatten || q.ext == "step", q.tris, q.err, pr.rot).getOrElse { return Result.failure(it) }; try { val raw = if (q.ext == "3mf") File(d, "3dmodel.model") else o; if (p.use { Native.partWrite(it, raw.path, q.ext, base) } != true) return full; if (q.ext == "3mf") { if (withContext(Dispatchers.IO) { runCatching { zip3mf(raw, o) }.isFailure }) return full; raw.delete() }; return Result.success(o) } finally { p.close() } }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u -> if (u != null) scope.launch { busy = true; val o = make(); msg = o.fold({ x -> if (withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openOutputStream(u)!!.use { s -> x.inputStream().use { it.copyTo(s) } } }.isSuccess }) "Saved" else "Couldn't save the file. Check free storage." }, { it.message }); busy = false } }
    Choice(formats.take(3).map { it.label }, f, Modifier.fillMaxWidth(), dark = true) { f = it; msg = null }; Choice(formats.drop(3).map { it.label }, f - 3, Modifier.fillMaxWidth(), dark = true) { f = it + 3; msg = null }; Text(q.about, color = Pale, style = MaterialTheme.typography.bodyMedium)
    if (q.part && q.ext != "step") Check("Make flat sides truly flat", pr.flatten) { pr.flatten = it }
    if (meta.source == SizeSource.NONE) Text("Size isn't set, so the file's dimensions are only a guess.", color = Tape) else if (meta.source == SizeSource.ESTIMATE) Text("This scan only has a rough size.", color = Tape)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Primary("Share", Modifier.weight(1f), enabled = !busy) { scope.launch { busy = true; msg = null; val o = make(); busy = false; o.fold({ share(ctx, it) }, { msg = it.message }) } }; Primary("Save to phone", Modifier.weight(1f), enabled = !busy) { save.launch("$base.${q.ext}") } }
    msg?.let { Text(it, color = Paper) } }

/** Tap the same two ruler marks in two or more photos. The engine works out where they are in 3D, which gives the size. */
@Composable fun RulerPage(id: String, back: () -> Unit) {
    val ctx = LocalContext.current; val store = remember { Store(ctx) }; val meta = remember { store.load(id) } ?: return Notice("This scan is gone", "It was deleted.", back); val files = remember { store.photos(id) }; val scope = rememberCoroutineScope(); val inch = remember { Settings(ctx).inches }
    var model by remember { mutableStateOf<OpenModel?>(null) }; LaunchedEffect(Unit) { val h = withContext(Dispatchers.IO) { Native.open(store.model(id).path) }; if (h != 0L) model = OpenModel(h) }; DisposableEffect(Unit) { onDispose { model?.close() } }
    val m = model ?: return Notice("Opening", "", back); val ok = remember(m) { files.indices.filter { it < m.used.size && m.used[it] } }; if (ok.size < 2 || files.size != m.used.size) return Notice("Photos have changed", "Photos were added or removed since this model was built. Build it again first.", back)
    var cur by remember { mutableIntStateOf(ok[0]) }; val pins = remember { mutableStateMapOf<Pair<Int, Int>, Offset>() }; var mark by remember { mutableIntStateOf(0) }  // pins: (photo, mark) -> 0..1 in the unrotated photo
    val rot = ((meta.rotation % 360) + 360) % 360; val bmp by produceState<Bitmap?>(null, cur) { value = null; value = withContext(Dispatchers.IO) { store.photos(id).getOrNull(cur)?.let { Store.decode(it, 2000, rot) } } }
    fun toRaw(p: Offset) = when (rot) { 90 -> Offset(p.y, 1 - p.x); 180 -> Offset(1 - p.x, 1 - p.y); 270 -> Offset(1 - p.y, p.x); else -> p }
    fun toShown(p: Offset) = when (rot) { 90 -> Offset(1 - p.y, p.x); 180 -> Offset(1 - p.x, 1 - p.y); 270 -> Offset(p.y, 1 - p.x); else -> p }
    val full = pins.keys.map { it.first }.distinct().filter { pins.containsKey(it to 0) && pins.containsKey(it to 1) }.sorted(); var span by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    LaunchedEffect(pins.toMap()) { span = null; if (full.size >= 2) { val ph = full.toIntArray(); val r = (0..1).map { k -> m.use { h -> Native.locate(h, ph, DoubleArray(ph.size * 2) { val q = pins[ph[it / 2] to k]!!; (if (it % 2 == 0) q.x else q.y).toDouble() }) } }; val a = r[0]; val b = r[1]; if (a != null && b != null) span = sqrt((0..2).sumOf { (a[it] - b[it]) * (a[it] - b[it]) }) to maxOf(a[3], b[3]) } }
    Column(Modifier.fillMaxSize()) { TopLine("Size with a ruler", dark = true, onBack = back)
        Text(when { full.isEmpty() -> "Find a photo where the ruler is clear. Pinch to zoom, then tap mark ${mark + 1} of 2. Far apart is best."; full.size == 1 && cur == full[0] -> "Now pick another photo below, taken a few steps away."; full.size == 1 -> "Tap the same two marks, in the same order: mark ${mark + 1}."; span == null -> "Those two photos are too close together, or the marks don't match. Try a photo from further round."; span!!.second > 6 -> "The marks don't line up between photos. Check that both are on the same ruler lines."; else -> "Good match. Type the distance between the marks." }, Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), color = Paper, style = MaterialTheme.typography.bodyLarge)
        var box by remember { mutableStateOf(IntSize.Zero) }; var zoom by remember(cur) { mutableFloatStateOf(1f) }; var pan by remember(cur) { mutableStateOf(Offset.Zero) }; val b = bmp
        val fit = if (b != null && box.width > 0) minOf(box.width / b.width.toFloat(), box.height / b.height.toFloat()) else 1f; val sc = fit * zoom; fun org() = if (b == null) Offset.Zero else Offset((box.width - b.width * sc) / 2 + pan.x, (box.height - b.height * sc) / 2 + pan.y)
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds().background(androidx.compose.ui.graphics.Color.Black).onSizeChanged { box = it }.pointerInput(b, cur) { if (b == null) return@pointerInput; awaitEachGesture { val d = awaitFirstDown(); var travel = 0f; var multi = false; var last = d.position
                while (true) { val e = awaitPointerEvent(); val z = e.calculateZoom(); val p = e.calculatePan(); val live = e.changes.filter { it.pressed }; if (live.size > 1) multi = true; travel += hypot(p.x, p.y)
                    if (live.isNotEmpty()) { if (multi || travel > 14f) { val c = e.calculateCentroid(); val nz = (zoom * z).coerceIn(1f, 24f); val f = nz / zoom; val mid = Offset(box.width / 2f, box.height / 2f); if (c != Offset.Unspecified) pan = (pan - (c - mid)) * f + (c - mid) + p; zoom = nz; e.changes.forEach { it.consume() } }; last = live[0].position } else { if (!multi && travel <= 14f) { val f = minOf(box.width / b.width.toFloat(), box.height / b.height.toFloat()) * zoom; val o = Offset((box.width - b.width * f) / 2 + pan.x, (box.height - b.height * f) / 2 + pan.y); val q = (last - o) / f; val u = Offset(q.x / b.width, q.y / b.height); if (u.x in 0f..1f && u.y in 0f..1f) { pins[cur to mark] = toRaw(u); mark = if (mark == 0 && !pins.containsKey(cur to 1)) 1 else mark } }; break } } } }) {
            Canvas(Modifier.fillMaxSize()) { if (b != null) { val o = org(); drawImage(b.asImageBitmap(), dstOffset = IntOffset(o.x.roundToInt(), o.y.roundToInt()), dstSize = IntSize((b.width * sc).roundToInt(), (b.height * sc).roundToInt())); for (k in 0..1) pins[cur to k]?.let { r -> val s = toShown(r); val c = Offset(o.x + s.x * b.width * sc, o.y + s.y * b.height * sc); val g = 5.dp.toPx(); val l = 20.dp.toPx(); val col = if (k == 0) Tape else androidx.compose.ui.graphics.Color(0xFF6FE0FF); val w = 2.dp.toPx()  // crosshair with an open centre, so the ruler line stays visible
                        drawLine(col, c - Offset(l, 0f), c - Offset(g, 0f), w); drawLine(col, c + Offset(g, 0f), c + Offset(l, 0f), w); drawLine(col, c - Offset(0f, l), c - Offset(0f, g), w); drawLine(col, c + Offset(0f, g), c + Offset(0f, l), w); drawCircle(col, l, c, style = Stroke(w)) } } }
        }
        Choice(listOf(if (pins.containsKey(cur to 0)) "Move mark 1" else "Mark 1", if (pins.containsKey(cur to 1)) "Move mark 2" else "Mark 2"), mark, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), dark = true) { mark = it }
        LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) { items(ok, key = { it }) { k -> val t by produceState<Bitmap?>(null, k) { value = withContext(Dispatchers.IO) { Store.decode(files[k], 160, rot) } }; Box(Modifier.size(62.dp).clip(RoundedCornerShape(5.dp)).background(InkSoft).border(3.dp, if (k == cur) Tape else if (k in full) Pale else InkSoft, RoundedCornerShape(5.dp)).clickable(onClickLabel = "Photo ${k + 1}") { cur = k; mark = if (pins.containsKey(k to 0) && !pins.containsKey(k to 1)) 1 else 0 }) { t?.let { Image(it.asImageBitmap(), "Photo ${k + 1}", Modifier.fillMaxSize().padding(3.dp), contentScale = ContentScale.Crop) } } } }
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { val s = span; if (s != null && s.second <= 6) LengthEntry("Distance between marks", inch) { v -> scope.launch { withContext(Dispatchers.IO) { addReading(ctx, store, id, Reading(Reading.RULER, s.first, v), m.camDist) }; back() } } } }
}

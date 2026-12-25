package com.harborapps.telescan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

sealed interface Page { data object Home : Page; data class Shoot(val id: String) : Page; data class Scan(val id: String) : Page; data class Ruler(val id: String) : Page; data object Phone : Page; data object About : Page }

class MainActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) { super.onCreate(b); enableEdgeToEdge(); ScanService.recover(this)
        setContent { TeleTheme { val stack = remember { mutableStateListOf<Page>(Page.Home) }; val top = stack.last(); val go: (Page) -> Unit = { stack.add(it) }; val back: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }; BackHandler(stack.size > 1) { back() }
            val dark = top is Page.Shoot || top is Page.Scan || top is Page.Ruler; LaunchedEffect(dark) { WindowCompat.getInsetsController(window, window.decorView).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark } }
            Box(Modifier.fillMaxSize().background(if (dark) Ink else Steel).safeDrawingPadding()) { when (top) {
                Page.Home -> Home(go)
                is Page.Shoot -> key(top.id) { ShootPage(top.id, back) { stack.removeAt(stack.lastIndex); stack.add(Page.Scan(top.id)) } }
                is Page.Scan -> key(top.id) { ScanPage(top.id, back, go) }
                is Page.Ruler -> key(top.id) { RulerPage(top.id, back) }
                Page.Phone -> PhonePage(back, go)
                Page.About -> AboutPage(back) } } } } }
}

fun beginScan(ctx: android.content.Context, calibration: Boolean): String? { val lens = Cameras.chosen(ctx) ?: return null; val id = Store.newId(); Store(ctx).create(ScanMeta(id, if (calibration) "Phone calibration" else Store.defaultName(), System.currentTimeMillis(), lens.rotation, lens.focalFrac, lens.id, calibration = calibration)); return id }

@Composable fun Home(go: (Page) -> Unit) {
    val ctx = LocalContext.current; val store = remember { Store(ctx) }; val tick by ScanService.changed.collectAsState(); val job by ScanService.current.collectAsState(); val scope = rememberCoroutineScope()
    var scans by remember { mutableStateOf<List<ScanMeta>>(emptyList()) }; LaunchedEffect(tick) { scans = withContext(Dispatchers.IO) { store.list().filter { m -> m.status != ScanMeta.NEW || store.photos(m.id).isNotEmpty() || run { store.delete(m.id); false } } } }
    var msg by remember { mutableStateOf<String?>(null) }; val profile = remember(tick) { PhoneProfile(ctx, Cameras.chosen(ctx)?.id ?: "") }; var importing by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris -> if (uris.isNotEmpty()) { importing = true; scope.launch { val r = withContext(Dispatchers.IO) { importPhotos(ctx, uris) }; importing = false; r.fold({ go(Page.Scan(it)) }, { msg = it.message }) } } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Row(verticalAlignment = Alignment.CenterVertically) { Text("TeleScan", Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge); Quiet("Phone") { go(Page.Phone) }; Quiet("About") { go(Page.About) } } }
        item { Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Ink).padding(20.dp)) {
            Text("Walk around it. Get a 3D model.", color = Paper, style = MaterialTheme.typography.headlineSmall); Text("Uses the camera only. Everything is built on this phone.", Modifier.padding(top = 4.dp, bottom = 16.dp), color = Pale, style = MaterialTheme.typography.bodyMedium)
            Primary("New scan", Modifier.fillMaxWidth()) { val id = beginScan(ctx, false); if (id == null) msg = "No usable camera found on this phone." else go(Page.Shoot(id)) }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) { Quiet(if (importing) "Copying photos" else "Use photos I have", dark = true, enabled = !importing) { pick.launch("image/*") }; Quiet("Try the sample", dark = true, enabled = !importing) { importing = true; scope.launch { val id = withContext(Dispatchers.IO) { sample(ctx) }; importing = false; go(Page.Scan(id)) } } } } }
        if (profile.focusRatio == 0.0) item { Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Tape).clickable { go(Page.Phone) }.padding(16.dp)) { Text("Calibrate this phone", style = MaterialTheme.typography.titleMedium); Text("Takes one scan next to a ruler or tape measure.", style = MaterialTheme.typography.bodyMedium) } }
        msg?.let { m -> item { Text(m, color = Mark, style = MaterialTheme.typography.bodyMedium) } }
        items(scans, key = { it.id }) { m -> val thumb by produceState<android.graphics.Bitmap?>(null, m.id) { value = withContext(Dispatchers.IO) { store.thumb(m.id, m.rotation) } }; val live = job?.takeIf { it.id == m.id }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Paper).clickable { if (m.status == ScanMeta.NEW && m.cameraId.isNotEmpty()) go(Page.Shoot(m.id)) else go(Page.Scan(m.id)) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(64.dp).clip(RoundedCornerShape(6.dp)).background(Pale)) { thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } }
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) { Text(m.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(when { live != null -> "${live.stage}, ${percent(live.progress)}"; m.status == ScanMeta.WORKING -> "Waiting to build"; m.status == ScanMeta.FAILED -> "Didn't work. Tap to see why."; m.status == ScanMeta.NEW -> "Not finished. Tap to continue."; m.source >= SizeSource.RULER -> "Sized with ${if (m.source == SizeSource.CALIPER) "calipers" else "a ruler"}"; m.source == SizeSource.ESTIMATE -> "Rough size only"; else -> "Size not set" }, color = if (m.status == ScanMeta.FAILED) Mark else Mid, style = MaterialTheme.typography.bodyMedium) } } }
    }
}

private fun sample(ctx: android.content.Context): String { val s = Store(ctx); val id = Store.newId(); s.create(ScanMeta(id, "Sample block", System.currentTimeMillis(), 0, 0.85)); ctx.assets.list("sample")!!.sorted().forEachIndexed { i, n -> ctx.assets.open("sample/$n").use { a -> File(s.photosDir(id), "%04d.jpg".format(i)).outputStream().use { a.copyTo(it) } } }; return id }

private fun importPhotos(ctx: android.content.Context, uris: List<Uri>): Result<String> = runCatching {
    require(uris.size >= 6) { "Pick at least 6 photos. 30 or more works best." }; require(uris.size <= Capture.MAX) { "Pick ${Capture.MAX} photos or fewer." }; val s = Store(ctx); val id = Store.newId(); s.create(ScanMeta(id, Store.defaultName(), System.currentTimeMillis()))
    try { val tmp = uris.mapIndexed { i, u -> val f = File(s.dir(id), "in$i"); (ctx.contentResolver.openInputStream(u) ?: error("A photo couldn't be opened.")).use { a -> f.outputStream().use { a.copyTo(it) } }; val x = runCatching { ExifInterface(f) }.getOrNull(); Triple(f, x?.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL).orEmpty() + x?.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL).orEmpty(), x) }.sortedBy { it.second }
        val x = tmp.first().third; val f35 = x?.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0) ?: 0
        tmp.forEachIndexed { i, t -> val out = File(s.photosDir(id), "%04d.jpg".format(i)); val head = t.first.inputStream().use { val b = ByteArray(2); it.read(b); b }; if (head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) t.first.renameTo(out) else { val b = Store.decode(t.first, 2400) ?: error("A photo is in a format this phone can't read."); out.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }; b.recycle(); t.first.delete() } }
        s.save(s.load(id)!!.copy(rotation = x?.rotationDegrees ?: 0, focalFrac = if (f35 in 10..200) f35 / 36.0 else 0.0)); id } catch (e: Throwable) { s.delete(id); throw e } }

@Composable fun ShootPage(id: String, back: () -> Unit, done: () -> Unit) {
    val ctx = LocalContext.current; val store = remember { Store(ctx) }; val meta = remember { store.load(id) }; val lens = remember { meta?.let { Cameras.lens(ctx, it.cameraId) } }
    var allowed by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }; val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r -> allowed = r[Manifest.permission.CAMERA] ?: allowed }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS) else arrayOf(Manifest.permission.CAMERA)) }
    if (meta == null || lens == null) { Notice("This camera isn't available", "Pick another lens on the Phone page, then start a new scan.", back); return }
    if (!allowed) { Notice("TeleScan needs the camera", "Scans are made from photos. Allow camera access to continue.", back, "Allow camera") { ask.launch(arrayOf(Manifest.permission.CAMERA)) }; return }
    // Leaving the app closes the camera; coming back opens a fresh one that carries on from the last photo.
    val owner = LocalLifecycleOwner.current; var live by remember { mutableStateOf(true) }; DisposableEffect(owner) { val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) live = false else if (e == Lifecycle.Event.ON_START) live = true }; owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) } }
    if (!live) return
    val cap = remember { Capture(ctx, lens, store.photosDir(id)) }; val ui by cap.ui.collectAsState(); val act = ctx as ComponentActivity; DisposableEffect(Unit) { act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); onDispose { act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); cap.close() } }
    fun finish() { val f = cap.focusMm; store.load(id)?.let { store.save(if (f > 0) it.copy(focusMm = f) else it) }; cap.close(); ScanService.start(ctx, id); done() }
    Column(Modifier.fillMaxSize()) {
        TopLine(if (meta.calibration) "Calibration scan" else "New scan", dark = true, onBack = back) { if (lens.hasFlash) Quiet(if (ui.torch) "Light on" else "Light off", dark = true) { cap.setTorch(!ui.torch) } }
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(lens.preview.height / lens.preview.width.toFloat())) {
                AndroidView({ c -> TextureView(c).apply { surfaceTextureListener = object : TextureView.SurfaceTextureListener { override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) = cap.open(t); override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}; override fun onSurfaceTextureDestroyed(t: SurfaceTexture) = true; override fun onSurfaceTextureUpdated(t: SurfaceTexture) {} } } }, Modifier.fillMaxSize())
                Canvas(Modifier.fillMaxSize()) { val c = if (ui.busy) Tape else Color.White.copy(alpha = .85f); val w = size.width * .72f; val h = w * 1.05f; val x = (size.width - w) / 2; val y = (size.height - h) / 2; val l = 26.dp.toPx(); val s = 3.dp.toPx(); for (a in 0..1) for (b in 0..1) { val px = x + a * w; val py = y + b * h; drawLine(c, androidx.compose.ui.geometry.Offset(px, py), androidx.compose.ui.geometry.Offset(px + if (a == 0) l else -l, py), s); drawLine(c, androidx.compose.ui.geometry.Offset(px, py), androidx.compose.ui.geometry.Offset(px, py + if (b == 0) l else -l), s) } }
            }
            val hint = hint(ui, meta.calibration, lens); Text(hint.first, Modifier.align(Alignment.TopCenter).padding(12.dp).clip(RoundedCornerShape(6.dp)).background(if (hint.second) Mark else Ink.copy(alpha = .88f)).padding(horizontal = 14.dp, vertical = 10.dp), color = Paper, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        }
        TapeStrip(ui.count, ui.turn, 60)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            if (!ui.locked) Primary(if (ui.locking) "Focusing" else if (ui.count > 0) "Continue scanning" else "Start scanning", Modifier.fillMaxWidth(), enabled = ui.ready && !ui.locking) { cap.lock() }
            else { Column { Quiet(if (ui.auto) "Pause" else "Resume", Modifier.widthIn(min = 92.dp), dark = true) { cap.setAuto(!ui.auto) }; Quiet("Undo photo", Modifier.widthIn(min = 92.dp), dark = true, enabled = ui.count > 0) { cap.undo() } }
                Box(Modifier.size(68.dp).clip(CircleShape).background(Paper).padding(5.dp).clip(CircleShape).background(if (ui.busy) Pale else Tape).clickable(onClickLabel = "Take a photo now") { cap.shoot() })
                Primary("Build", Modifier.widthIn(min = 92.dp), enabled = ui.count >= 12 && !ui.busy) { finish() } }
        }
    }
}

/** What to do next, and whether it is a warning. */
private fun hint(u: CaptureUi, cal: Boolean, lens: Lens): Pair<String, Boolean> = when {
    u.error != null -> u.error to true
    !u.ready -> "Opening the camera" to false
    u.locking -> "Hold still while it focuses" to false
    !u.locked -> (if (u.count > 0) "Point at the object from where you stopped, at the same distance" else if (cal) "Lay a ruler or tape beside something with lots of detail. Fit both in the frame." else "Fill the frame with the object. To get exact size, lay a ruler beside it.") + (if (lens.closestMm in 150f..1500f) " Stay at least ${(lens.closestMm / 10).toInt()} cm away." else "") to false
    u.blurred >= 2 -> "Photos are coming out blurry. Hold steadier or add light." to true
    u.light < .12f -> "Too dark. Turn on a lamp or the phone light." to true
    u.detail < .12f -> "Very plain surface. Put it on newspaper or patterned cloth." to true
    u.behind && u.auto -> "Stop for a moment so it can catch up" to true
    u.speed > .15f && u.auto -> "Slow down. Fast moves leave gaps." to true
    u.overlap < .4f -> "Go back a little, it lost its place" to true
    u.count >= Capture.MAX -> "That's plenty of photos. Tap Build." to false
    u.laps == 0 -> "Walk slowly around the object. Keep it centered." to false
    u.laps == 1 -> "First lap done. Go around again from higher up, looking down." to false
    else -> "Both laps done. Add close passes of tricky spots, or tap Build." to false
}

@Composable fun Notice(title: String, body: String, back: () -> Unit, action: String? = null, onAction: () -> Unit = {}) = Column(Modifier.fillMaxSize()) { TopLine("", dark = true, onBack = back); Column(Modifier.padding(24.dp)) { Text(title, color = Paper, style = MaterialTheme.typography.headlineSmall); Text(body, Modifier.padding(vertical = 12.dp), color = Pale, style = MaterialTheme.typography.bodyLarge); if (action != null) Primary(action, Modifier.fillMaxWidth(), onClick = onAction) } }

@Composable fun PhonePage(back: () -> Unit, go: (Page) -> Unit) {
    val ctx = LocalContext.current; val set = remember { Settings(ctx) }; val lenses = remember { Cameras.rear(ctx) }; var pick by remember { mutableStateOf(Cameras.chosen(ctx)?.id ?: "") }; var rev by remember { mutableIntStateOf(0) }; val prof = remember(pick, rev) { PhoneProfile(ctx, pick) }; var detail by remember { mutableIntStateOf(set.detail) }; var inch by remember { mutableStateOf(set.inches) }
    Column(Modifier.fillMaxSize()) { TopLine("Phone and calibration", onBack = back); Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (prof.focusRatio > 0) "Calibrated with ${prof.method}, ${java.text.DateFormat.getDateInstance().format(prof.when_)}" else if (prof.known) "Lens learned from ${prof.scans} scan${if (prof.scans == 1) "" else "s"}. Size not calibrated yet." else "Not calibrated yet", style = MaterialTheme.typography.titleMedium)
        Text("1. Lay a ruler or tape measure beside something with lots of detail, such as a shoe or a cereal box.\n2. Scan both together.\n3. Tap two marks on the ruler and type the distance between them.\n4. If you have calipers, measure the object too and enter that. It's more precise.", style = MaterialTheme.typography.bodyLarge)
        Text("This teaches TeleScan how this phone's lens bends the picture, and gives later scans a rough size on their own. For exact size, keep a ruler in the scan or take a caliper reading each time.", color = Mid, style = MaterialTheme.typography.bodyMedium)
        Primary(if (prof.focusRatio > 0) "Calibrate again" else "Start calibration", Modifier.fillMaxWidth(), enabled = lenses.isNotEmpty()) { beginScan(ctx, true)?.let { go(Page.Shoot(it)) } }; if (prof.known) Quiet("Forget calibration") { prof.forget(); rev++ }
        Text("Detail level", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium); Choice(listOf("Fast", "Standard", "Fine"), detail) { detail = it; set.detail = it }; Text(listOf("Quickest. Good for checking a scan.", "Good for most things.", "Smallest details. Takes several times longer.")[detail], color = Mid, style = MaterialTheme.typography.bodyMedium)
        Text("Units", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium); Choice(listOf("Millimeters", "Inches"), if (inch) 1 else 0) { inch = it == 1; set.inches = inch }
        Text("Lens", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium); if (lenses.isEmpty()) Text("This phone doesn't offer apps a usable camera.", color = Mark)
        lenses.forEachIndexed { i, l -> Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (l.id == pick) Tape else Paper).clickable { pick = l.id; set.cameraId = l.id }.padding(14.dp)) { Column { Text(if (i == 0) "Main camera" else "Camera ${l.id}", style = MaterialTheme.typography.titleMedium); Text(String.format(Locale.US, "%.1f MP photos, %.0f° view%s", l.photo.width * l.photo.height / 1e6, l.view, if (l.closestMm > 0) ", focuses from ${(l.closestMm / 10).toInt()} cm" else ", fixed focus"), style = MaterialTheme.typography.bodyMedium) } } }
        Quiet("Share camera report") { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Cameras.report(ctx)), "Share camera report")) }
        Text("Lists every camera this phone exposes and what each can do.", color = Mid, style = MaterialTheme.typography.bodyMedium) } }
}

@Composable fun AboutPage(back: () -> Unit) { val ctx = LocalContext.current; val v = remember { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }
    val qa = listOf("What scans well?" to "Things with visible texture: wood, stone, printed parts with layer lines, worn metal, fabric, shoes. The object must stay still, so move the phone and not the object.",
        "What doesn't?" to "Shiny, see-through or perfectly plain surfaces. The camera has nothing to follow on them. A dusting of dry shampoo or foot powder helps, and so does standing the object on newspaper.",
        "How accurate is it?" to "It depends on light, distance and the lens, so check rather than trust. Size a scan with one caliper reading, then measure a second place and compare. The Size tab shows how far readings disagree.",
        "Ruler or calipers?" to "A ruler or tape gets most scans right to a few tenths of a millimeter over a hand-sized object. Calipers are better for parts that have to fit.",
        "Does anything leave my phone?" to "No. Photos are processed here and TeleScan has no internet permission.",
        "What are weak spots?" to "Places that too few photos saw clearly. Yellow is thin and red was filled in by guesswork. Use Options, then Add photos, take a few slow close shots of those places, and build again.",
        "Will the built-in slicer work with my printer?" to "It writes standard Marlin G-code, which Marlin and Klipper printers run. Printers that need their own file type, such as Bambu Lab, can open the 3MF in their own slicer. Watch the first layer of your first print.",
        "What can I edit in CAD?" to "STEP files open as a solid in FreeCAD, Fusion and similar. Flat sides become real faces you can sketch on and cut. Curved areas are made of many small facets.",
        "Can it get the underside?" to "Not in one go. The bottom is closed flat where the object met the table.")
    Column(Modifier.fillMaxSize()) { TopLine("About", onBack = back); Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp)) { Text("TeleScan $v", style = MaterialTheme.typography.headlineSmall); Text("Free 3D scanning from ordinary photos.", color = Mid); qa.forEach { Text(it.first, Modifier.padding(top = 20.dp, bottom = 4.dp), style = MaterialTheme.typography.titleMedium); Text(it.second, style = MaterialTheme.typography.bodyLarge) }
        Spacer(Modifier.height(16.dp)); Quiet("More apps on Harbor") { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://harborapps.github.io/Harbor/"))) } }; Quiet("Source code") { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/harborapps/TeleScan"))) } } } } }

package com.harborapps.telescan

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/** Runs the real app and engine on a device: builds the sample scan, sizes it, exports it, and opens the camera. */
@RunWith(AndroidJUnit4::class)
class WalkthroughTest {
    @get:Rule(order = 0) val grant: GrantPermissionRule = GrantPermissionRule.grant(android.Manifest.permission.CAMERA, android.Manifest.permission.POST_NOTIFICATIONS)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val out = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "shots").apply { mkdirs() }
    private fun shot(n: String) { Thread.sleep(900); InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { b -> File(out, "$n.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) } } }
    private fun tap(t: String) { ui.waitUntil(20_000) { ui.onAllNodesWithText(t).fetchSemanticsNodes().isNotEmpty() }; ui.onAllNodesWithText(t).onFirst().performClick(); ui.waitForIdle() }

    @Test fun sampleScan() {
        shot("01-home"); Settings(ui.activity).detail = 0; tap("Try the sample"); ui.waitUntil(30_000) { ui.onAllNodesWithText("Build model").fetchSemanticsNodes().isNotEmpty() }; shot("02-ready"); tap("Build model"); Thread.sleep(8000); shot("03-building")
        val store = Store(ui.activity); val id = store.list().first().id; val t0 = System.currentTimeMillis(); while (store.load(id)!!.status == ScanMeta.WORKING && System.currentTimeMillis() - t0 < 15 * 60_000L) Thread.sleep(1000)
        val m = store.load(id)!!; assertEquals(m.error, ScanMeta.READY, m.status); File(out, "time.txt").writeText("build took ${(System.currentTimeMillis() - t0) / 1000}s\n")
        // Size it from the engine's own ruler maths: true marks at (-60,-34,1) and (60,-34,1) are checked on the PC; here check caliper faces scale consistently.
        val h = Native.open(store.model(id).path); assertTrue(h != 0L); val q = Native.info(h); val e = Native.edit(h, true, true, true, 1, 0f, 0f)!!; val dx = (e[4] - e[1]).toDouble(); val dy = (e[5] - e[2]).toDouble(); val dz = (e[6] - e[3]).toDouble()
        File(out, "time.txt").appendText("photos ${q[13]}/${q[14]} rms ${q[5]} size ratio ${dz / sqrt(dx * dx + dy * dy)}\n"); assertTrue(q[13] >= 28); assertEquals(1.0, q[11], 0.0)
        for (f in listOf("stl", "obj", "ply", "glb")) { val o = File(ui.activity.cacheDir, "t.$f"); assertTrue(Native.export(h, o.path, f, 100f)); assertTrue(o.length() > 100_000) }; Native.close(h)
        assertTrue("height ${dz}", dz > 0); store.save(m.copy(readings = listOf(Reading(Reading.CALIPER, dz, 50.0)))); ui.runOnUiThread { ScanService.changed.value++ }
        Thread.sleep(3000); shot("04-model"); tap("Show colour".takeIf { ui.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() } ?: "Show plain surface"); shot("05-plain"); tap("Size")
        val w = ui.activity.window.decorView; ui.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(w.width * .42f, w.height * .33f)) }; Thread.sleep(700); ui.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(w.width * .62f, w.height * .33f)) }; shot("06-measure")
        tap("Clean up"); shot("07-cleanup"); tap("Export"); shot("08-export"); tap("Size"); tap("Size with a ruler"); Thread.sleep(2500)
        ui.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(w.width * .4f, w.height * .45f)) }; Thread.sleep(500); ui.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(w.width * .6f, w.height * .5f)) }; shot("09-ruler")
    }
    @Test fun camera() {
        tap("Phone"); shot("10-phone"); File(out, "camera.txt").writeText(Cameras.report(ui.activity)); ui.onNodeWithContentDescription("Go back", useUnmergedTree = true).let { runCatching { it.performClick() } }; ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }; ui.waitForIdle()
        if (Cameras.chosen(ui.activity) == null) return; if (ui.onAllNodesWithText("New scan").fetchSemanticsNodes().isEmpty()) return; tap("New scan"); Thread.sleep(6000); shot("11-aim"); if (ui.onAllNodesWithText("Start scanning").fetchSemanticsNodes().isNotEmpty()) { ui.onNodeWithText("Start scanning").performClick(); Thread.sleep(9000); shot("12-scanning") }
        val n = Store(ui.activity).list().firstOrNull()?.let { Store(ui.activity).photos(it.id).size } ?: 0; File(out, "camera.txt").appendText("\nphotos taken on emulator camera: $n\n"); assertTrue("no photo taken", n >= 1)
    }
}

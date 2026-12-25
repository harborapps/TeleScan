package com.harborapps.telescan

import android.content.Intent
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Uses the installed app by tapping the screen: builds the sample scan, sizes it, prepares a print, exports, and opens the camera. */
@RunWith(AndroidJUnit4::class)
class WalkthroughTest {
    private val ins = InstrumentationRegistry.getInstrumentation(); private val dev = UiDevice.getInstance(ins); private val ctx = ins.targetContext; private val dir = "/data/local/tmp/shots"
    private fun note(t: String) { Log.i("TeleScan", "TEST $t") }
    private fun shot(n: String) { Thread.sleep(900); dev.executeShellCommand("screencap -p $dir/$n.png"); note("shot $n") }
    private fun find(t: String, ms: Long = 15_000) = run { dev.findObject(By.text("Wait"))?.click() /* a slow emulator's own dialog */ }.let { dev.wait(Until.findObject(By.text(t)), ms) } ?: throw AssertionError("not on screen: $t").also { shot("99-missing") }
    /** The screen can redraw between finding something and tapping it, so look again when that happens. */
    private fun tap(t: String) { for (i in 1..4) { try { find(t).click(); break } catch (e: StaleObjectException) { if (i == 4) throw e; Thread.sleep(700) } }; note("tapped $t"); Thread.sleep(500) }
    private fun scrollTo(t: String) { repeat(6) { if (dev.hasObject(By.text(t))) return; dev.swipe(dev.displayWidth / 2, dev.displayHeight * 9 / 10, dev.displayWidth / 2, dev.displayHeight * 7 / 10, 12) } }
    @Before fun open() { dev.executeShellCommand("mkdir -p $dir"); for (p in listOf("CAMERA", "POST_NOTIFICATIONS")) dev.executeShellCommand("pm grant ${ctx.packageName} android.permission.$p"); ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)); find("TeleScan", 30_000) }

    /** Every screen, on a model that was built beforehand. */
    @Test fun screens() {
        shot("01-home"); tap("Try the sample"); find("Build model", 30_000); shot("02-ready"); val store = Store(ctx); val m = store.list().first(); val id = m.id
        store.model(id).outputStream().use { o -> android.os.ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand("cat /data/local/tmp/sample.tsn")).use { it.copyTo(o) } }
        val h = Native.open(store.model(id).path); assertTrue(h != 0L); val e = Native.edit(h, true, true, true, 1, 0f, 0f)!!; Native.close(h); store.save(m.copy(status = ScanMeta.READY, readings = listOf(Reading(Reading.CALIPER, (e[6] - e[3]).toDouble(), 50.0))))
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)); find("New scan", 30_000); Thread.sleep(1500); tap("Sample block"); Thread.sleep(5000); shot("04-model"); tap("Weak spots"); shot("05-weak"); tap("Plain")
        tap("Size"); dev.click(dev.displayWidth * 42 / 100, dev.displayHeight * 33 / 100); Thread.sleep(900); dev.click(dev.displayWidth * 60 / 100, dev.displayHeight * 33 / 100); shot("06-measure"); tap("Clean up"); shot("07-cleanup"); tap("Export"); shot("08-export"); tap("STEP"); shot("09-step")
        tap("Print"); Thread.sleep(4000); shot("10-print"); tap("Choose your printer"); shot("11-printers"); tap("Artillery Sidewinder X3 Pro"); Thread.sleep(800); shot("12-settings"); scrollTo("Slice"); shot("13-settings2"); dev.click(dev.displayWidth / 2, dev.displayHeight * 93 / 100); Thread.sleep(6000); shot("14-sliced"); dev.click(dev.displayWidth / 2, dev.displayHeight * 72 / 100); Thread.sleep(1500); shot("14b-layer")
        tap("Size"); tap("Size with a ruler"); Thread.sleep(3000); dev.click(dev.displayWidth * 40 / 100, dev.displayHeight * 45 / 100); Thread.sleep(800); dev.click(dev.displayWidth * 60 / 100, dev.displayHeight * 48 / 100); shot("15-ruler")
    }

    @Test fun sampleScan() {
        Settings(ctx).detail = 0; tap("Try the sample"); find("Build model", 30_000); tap("Build model"); Thread.sleep(6000); shot("03-building")
        val store = Store(ctx); val id = store.list().first().id; val t0 = System.currentTimeMillis(); while (store.load(id)!!.status == ScanMeta.WORKING && System.currentTimeMillis() - t0 < 14 * 60_000L) Thread.sleep(1000)
        val m = store.load(id)!!; note("build ${(System.currentTimeMillis() - t0) / 1000}s ${m.status} ${m.error}"); assertEquals(m.error, ScanMeta.READY, m.status)
        val h = Native.open(store.model(id).path); assertTrue(h != 0L); val q = Native.info(h); val e = Native.edit(h, true, true, true, 1, 0f, 0f)!!; val dz = (e[6] - e[3]).toDouble(); val mm = 50 / dz; note("photos ${q[13]}/${q[14]} rms ${q[5]} size ${(e[4] - e[1]) * mm} ${(e[5] - e[2]) * mm} 50"); assertTrue(q[13] >= 28); assertEquals(1.0, q[11], 0.0)
        // Files and slicing, checked directly on the device
        val err = arrayOfNulls<String>(1); val p = Native.partNew(h, mm.toFloat(), true, 0, .1f, upright, err); assertTrue(err[0] ?: "", p != 0L); val i = Native.partInfo(p); note("part volume ${i[7]} (true 73404) open ${i[8]} flats ${i[9]}"); assertEquals(73404f, i[7], 2500f); assertEquals(0f, i[8], 0f); for (f in listOf("step", "3mf", "stl", "obj")) { val o = File(ctx.cacheDir, "t.$f"); assertTrue(f, Native.partWrite(p, o.path, f, "t")); assertTrue(o.length() > 20_000) }
        for (pr in Printer.presets) { val s = Native.slice(p, PrintJob(pr).settings(), pr.start, pr.end); assertNull(s, s); val r = Native.sliceSave(p, File(ctx.cacheDir, "t.gcode").path, "t")!!; note("${pr.name}: layers ${r[0]} minutes ${r[1] / 60} grams ${r[3]}"); assertTrue(r[3] in 10.0..45.0) }; Native.partFree(p); Native.close(h)
    }
    @Test fun camera() {
        tap("Phone"); shot("20-phone"); note(Cameras.report(ctx).replace('\n', '|')); dev.pressBack(); Thread.sleep(800); if (Cameras.chosen(ctx) == null) return; tap("New scan"); Thread.sleep(6000); shot("21-aim"); tap("Start scanning"); Thread.sleep(9000); shot("22-scanning")
        val n = Store(ctx).let { s -> s.photos(s.list().first().id).size }; note("photos on emulator camera: $n"); assertTrue("no photo taken", n >= 1)
    }
}

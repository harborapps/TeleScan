package com.harborapps.telescan

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicInteger

data class JobState(val id: String, val progress: Float, val stage: String, val started: Long)

/** Builds 3D models on the phone. Runs as a foreground service so it carries on with the screen off. */
class ScanService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); private var lock: PowerManager.WakeLock? = null
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java); nm.createNotificationChannel(NotificationChannel(CH, "Building scans", NotificationManager.IMPORTANCE_LOW))
        val n = note("Building your scan", 0f)
        try { if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(1, n) } catch (e: Exception) { android.util.Log.w("TeleScan", "foreground start refused", e) }
        if (!running) { running = true; lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "telescan:build").apply { acquire(3 * 3600 * 1000L) }
            scope.launch { while (true) { val id = synchronized(queue) { queue.removeFirstOrNull() ?: run { running = false; null } } ?: break; try { build(id) } catch (e: Throwable) { android.util.Log.e("TeleScan", "build failed", e); val st = Store(this@ScanService); st.load(id)?.let { st.save(it.copy(status = ScanMeta.FAILED, error = "Something went wrong while building this scan. Try again.")) }; current.value = null; changed.update { it + 1 } } }
                lock?.let { if (it.isHeld) it.release() }; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }
        return START_NOT_STICKY
    }
    private fun note(text: String, p: Float) = NotificationCompat.Builder(this, CH).setSmallIcon(R.drawable.ic_note).setContentTitle(text).setOngoing(true).setOnlyAlertOnce(true).setProgress(100, (p * 100).toInt(), p == 0f)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()

    private suspend fun build(id: String) = coroutineScope {
        val store = Store(this@ScanService); var meta = store.load(id) ?: return@coroutineScope; val files = store.photos(id); val t0 = System.currentTimeMillis(); val nm = getSystemService(NotificationManager::class.java)
        current.value = JobState(id, 0f, "Reading photos", t0); val job = Native.jobNew(files.size); handle = job; if (cancelled == id) Native.jobCancel(job)
        val edge = denseEdge(this@ScanService, Settings(this@ScanService).detail, files.size); val next = AtomicInteger(0); val read = AtomicInteger(0); val bad = AtomicInteger(0)
        try {
            (0 until minOf(4, Runtime.getRuntime().availableProcessors())).map { launch { while (cancelled != id) { val k = next.getAndIncrement(); if (k >= files.size) break; val b = Store.decode(files[k], 1600); if (b == null || !Native.jobAdd(job, k, b, edge)) bad.incrementAndGet(); b?.recycle(); current.value = JobState(id, 0.2f * read.incrementAndGet() / files.size, "Finding surface detail", t0) } } }.joinAll()
            val prof = PhoneProfile(this@ScanService, meta.cameraId); val own = meta.cameraId.isNotEmpty() && prof.known
            var lastStage = ""
            val watch = launch { while (isActive) { delay(250); val p = 0.2f + 0.8f * Native.jobProgress(job); val st = Native.jobStage(job); if (st != lastStage) { lastStage = st; android.util.Log.i("TeleScan", "${(System.currentTimeMillis() - t0) / 1000}s $st") }; current.value = JobState(id, p, st.ifEmpty { "Comparing photos" }, t0); nm.notify(1, note("Building your scan", p)) } }
            val err = when { cancelled == id -> "Cancelled"; bad.get() > 0 -> "${bad.get()} photos couldn't be read."; else -> Native.jobRun(job, if (own) prof.focalFrac else meta.focalFrac, if (own) prof.k1 else 0.0, if (own) prof.k2 else 0.0, own, store.model(id).path) }; watch.cancelAndJoin()
            meta = store.load(id) ?: return@coroutineScope
            if (err == null) { var est = 0.0; val m = Native.open(store.model(id).path); if (m != 0L) { val q = Native.info(m); Native.close(m); if (meta.cameraId.isNotEmpty() && q[12] > 0) prof.learnLens(q[2], q[3], q[4]); if (meta.focusMm > 0 && prof.focusRatio > 0) est = meta.focusMm * prof.focusRatio / q[8] }; store.save(meta.copy(status = ScanMeta.READY, error = "", estimate = est, readings = emptyList())) }
            else store.save(if (err == "Cancelled") meta.copy(status = if (store.model(id).exists()) ScanMeta.READY else ScanMeta.NEW) else meta.copy(status = ScanMeta.FAILED, error = err))
        } finally { synchronized(queue) { handle = 0 }; Native.jobFree(job); if (cancelled == id) cancelled = null; lastMs.value = System.currentTimeMillis() - t0; current.value = null; changed.update { it + 1 } }
    }
    override fun onDestroy() { lock?.let { if (it.isHeld) it.release() }; super.onDestroy() }

    companion object {
        private const val CH = "build"; private val queue = ArrayDeque<String>(); @Volatile private var running = false; @Volatile private var handle = 0L; @Volatile private var cancelled: String? = null
        val current = MutableStateFlow<JobState?>(null); val changed = MutableStateFlow(0); val lastMs = MutableStateFlow(0L)

        fun start(ctx: Context, id: String) { val s = Store(ctx); s.load(id)?.let { s.save(it.copy(status = ScanMeta.WORKING, error = "")) }; synchronized(queue) { if (id !in queue && current.value?.id != id) queue.addLast(id) }; changed.update { it + 1 }; ContextCompat.startForegroundService(ctx, Intent(ctx, ScanService::class.java)) }
        fun cancel(ctx: Context, id: String) { synchronized(queue) { if (queue.remove(id)) { val s = Store(ctx); s.load(id)?.let { s.save(it.copy(status = ScanMeta.NEW)) }; changed.update { it + 1 }; return }; if (current.value?.id == id) { cancelled = id; if (handle != 0L) Native.jobCancel(handle) } } }
        /** Scans left half built when the app was killed can be built again. */
        fun recover(ctx: Context) { val s = Store(ctx); s.list().filter { it.status == ScanMeta.WORKING && current.value?.id != it.id && synchronized(queue) { it.id !in queue } }.forEach { s.save(it.copy(status = ScanMeta.FAILED, error = "Building was interrupted. Build it again.")) } }

        /** Pixels on the long edge for depth, lowered if this phone's memory couldn't hold that many photos. */
        fun denseEdge(ctx: Context, detail: Int, photos: Int): Int {
            val mi = ActivityManager.MemoryInfo(); ctx.getSystemService(ActivityManager::class.java).getMemoryInfo(mi); val want = when (detail) { 0 -> 640; 1 -> 1000; else -> 1600 }
            val fits = Math.sqrt(mi.totalMem * 0.33 / (20.0 * maxOf(photos, 1)) / 0.75).toInt(); return minOf(want, maxOf(fits, 480))
        }
    }
}

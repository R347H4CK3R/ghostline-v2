package dev.dell.rsv

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicReference

/** Exact process-only handoff. The service receives sanitized snapshots only, never a job ID,
 * connection address, bearer token, logs or media. The existing model remains the sole SSE observer. */
internal object BackgroundProgressBridge {
    const val ACTION = "dev.dell.rsv.action.PROGRESS_MONITOR"
    const val EXTRA = "monitor_permit"
    private val gate = BackgroundProgressGate()
    private var current: Session? = null

    class Session internal constructor(
        val permit: BackgroundProgressGate.Ticket,
        val reading: () -> BackgroundProgressGate.Reading,
        val jobCurrent: () -> Boolean,
        val attached: (Session) -> Unit,
        val retired: (Session, String?) -> Unit
    ) {
        val stopReason = AtomicReference<String?>(null)
    }

    @Synchronized fun offer(
        reading: () -> BackgroundProgressGate.Reading, jobCurrent: () -> Boolean,
        attached: (Session) -> Unit, retired: (Session, String?) -> Unit
    ): Session? {
        val permit = gate.offer(SystemClock.elapsedRealtime()) ?: return null
        return Session(permit, reading, jobCurrent, attached, retired).also { current = it }
    }

    @Synchronized fun claim(key: String?): Session? {
        val s = current ?: return null
        if (key == null || s.stopReason.get() != null || !gate.claim(key, SystemClock.elapsedRealtime())) return null
        return s
    }

    @Synchronized fun owns(s: Session): Boolean = current === s && gate.active(s.permit)

    fun expirePending(s: Session) {
        val retired = synchronized(this) {
            if (current !== s || !gate.expirePending(s.permit, SystemClock.elapsedRealtime())) false
            else { current = null; true }
        }
        if (retired) s.retired(s, "Background progress did not start. Reopen Ghostline to try again.")
    }

    fun stop(s: Session, reason: String) {
        s.stopReason.compareAndSet(null, reason)
        val retired = synchronized(this) {
            // Claimed owners stay reserved until their exact service retires, not on caller request.
            if (current !== s || gate.active(s.permit) || !gate.retire(s.permit)) false
            else { current = null; true }
        }
        if (retired) s.retired(s, reason)
    }

    fun retire(s: Session, reason: String?) {
        val retired = synchronized(this) {
            if (current !== s || !gate.retire(s.permit)) false
            else { current = null; true }
        }
        if (retired) s.retired(s, reason)
    }

    fun notificationsAllowed(context: Context): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager != null && manager.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    } catch (_: RuntimeException) { false }
}

/** User-initiated data fetching monitor, not a remote job executor. Never sticky or boot-started. */
class BackgroundProgressService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitor: BackgroundProgressBridge.Session? = null
    private var updates: Job? = null
    private var startedAt = 0L
    private var lastReading: BackgroundProgressGate.Reading? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (monitor != null) return START_NOT_STICKY // duplicate or stale starts cannot replace active owner
        val key = intent?.takeIf { it.action == BackgroundProgressBridge.ACTION }
            ?.getStringExtra(BackgroundProgressBridge.EXTRA)
        val s = BackgroundProgressBridge.claim(key)
        if (s == null) { stopSelf(startId); return START_NOT_STICKY }
        monitor = s
        try {
            check(BackgroundProgressBridge.notificationsAllowed(this) && s.jobCurrent())
            val manager = getSystemService(NotificationManager::class.java) ?: error("Notifications unavailable")
            val channel = NotificationChannel(CHANNEL, "Ghostline job progress", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress and estimated current voice time while monitoring a Dell job"
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannel(channel)
            check((manager.getNotificationChannel(CHANNEL)?.importance ?: NotificationManager.IMPORTANCE_NONE) != NotificationManager.IMPORTANCE_NONE)
            val initial = s.reading()
            check(!initial.terminal())
            val n = notification(initial)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, n)
            startedAt = SystemClock.elapsedRealtime()
            lastReading = initial
            s.attached(s)
            updates = scope.launch {
                while (isActive && monitor === s) {
                    val reason = s.stopReason.get()
                    if (reason != null) { finish(s, reason); break }
                    if (!BackgroundProgressBridge.owns(s) || !s.jobCurrent()) { finish(s, null); break }
                    if (!BackgroundProgressBridge.notificationsAllowed(this@BackgroundProgressService) ||
                        (manager.getNotificationChannel(CHANNEL)?.importance ?: NotificationManager.IMPORTANCE_NONE) == NotificationManager.IMPORTANCE_NONE) {
                        finish(s, "Progress notification is disabled. Reopen Ghostline to monitor the job."); break
                    }
                    if (BackgroundProgressGate.timedOut(startedAt, SystemClock.elapsedRealtime())) {
                        finish(s, TIMEOUT); break
                    }
                    try {
                        val reading = s.reading()
                        if (reading.terminal()) { finish(s, null); break }
                        if (reading != lastReading) { manager.notify(ID, notification(reading)); lastReading = reading }
                    } catch (_: RuntimeException) {
                        finish(s, "Background progress stopped. The Dell job is not cancelled."); break
                    }
                    delay(1000)
                }
            }
        } catch (_: RuntimeException) {
            finish(s, "Could not start background status. The Dell job is not cancelled.")
        }
        return START_NOT_STICKY
    }

    private fun notification(reading: BackgroundProgressGate.Reading): Notification {
        val launch = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val public = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.icon_monochrome)
            .setContentTitle("Ghostline").setContentText("Background job status")
            .setShowWhen(false).setContentIntent(launch).build()
        val detail = "${reading.percent()}% · ${reading.detail()}"
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.icon_monochrome)
            .setContentTitle("Ghostline · ${reading.title()}")
            .setContentText(detail).setStyle(Notification.BigTextStyle().bigText(detail))
            .setProgress(100, reading.percent(), reading.indeterminate())
            .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public).setContentIntent(launch).build()
    }

    private fun finish(s: BackgroundProgressBridge.Session, reason: String?) {
        if (monitor !== s) return
        updates?.cancel()
        updates = null
        // Remove only this exact monitor's fixed notification before freeing its owner token.
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: RuntimeException) { }
        if (BackgroundProgressBridge.owns(s)) {
            try { getSystemService(NotificationManager::class.java)?.cancel(ID) } catch (_: RuntimeException) { }
        }
        monitor = null
        lastReading = null
        BackgroundProgressBridge.retire(s, reason)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        monitor?.let { finish(it, TIMEOUT) } ?: stopSelf(startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        monitor?.let { finish(it, "Background monitoring stopped. The Dell job continues.") }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        monitor?.let { finish(it, "Background monitoring stopped. The Dell job continues.") }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "ghostline_job_progress_v1"
        private const val ID = 0x474C01
        private const val TIMEOUT = "Android background monitoring time limit reached. Reopen Ghostline to continue."
    }
}

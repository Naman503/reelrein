package com.naman.reelrein

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process

/**
 * Bank-safe mode: while Instagram is closed the accessibility service is off, so banking apps
 * see no accessibility service from ReelRein. This small foreground service notices Instagram
 * coming to the front and switches the accessibility service back on.
 *
 * Cost: one in-memory usage-events query every 0.2 s, and only while the screen is on.
 *
 * Phones kill and freeze this service (vivo does both, several times a day), so it never relies
 * on having seen Instagram open: every look asks whether Instagram is in front *now*
 * ([FrontTracker]), and [Reviver] starts it again shortly after a kill.
 */
class LaunchWatcher : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var usm: UsageStatsManager
    private lateinit var power: PowerManager
    private var lastChecked = 0L
    private var lastLateWake = 0L
    private var lateWakeGap = LATE_WAKE_EVERY_MS
    private var lastArmed = 0L
    private var armedOn = false
    private var front = FrontTracker(IgSignatures.PACKAGE)

    private val poll = object : Runnable {
        override fun run() {
            // Never stops: with the screen off it only looks, now and then, whether it's back on.
            // A missed "screen on" (the process was frozen) must not leave Instagram unguarded.
            val on = power.isInteractive
            if (on) check()
            val t = android.os.SystemClock.elapsedRealtime()
            if (lastArmed == 0L || on != armedOn || t - lastArmed >= if (on) Reviver.AFTER_MS / 2 else Reviver.AFTER_OFF_MS / 2) {
                lastArmed = t
                armedOn = on
                Reviver.arm(this@LaunchWatcher, on)
            }
            handler.postDelayed(this, if (on) POLL_MS else POLL_OFF_MS)
        }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handler.removeCallbacks(poll)
            handler.post(poll)
        }
    }

    /** Stopped on purpose (bank-safe switched off), not killed. */
    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        usm = getSystemService(UsageStatsManager::class.java)
        power = getSystemService(PowerManager::class.java)
        com.naman.reelrein.telemetry.Usage.start(this)
        com.naman.reelrein.telemetry.Usage.count("watcher_started")
        runCatching { startInForeground() }.onFailure {
            // Android 12+ can refuse a foreground service started from the background.
            com.naman.reelrein.telemetry.Usage.nonFatal("watcher_foreground", it)
            failOpen(this, "watcher couldn't start in the foreground")
            stopping = true
            stopSelf()
            return
        }
        alive = true
        registerReceiver(screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_DREAMING_STOPPED)
        })
        // Instagram may have been open for a while already (often what got us killed).
        lastChecked = System.currentTimeMillis() - FIRST_LOOK_BACK_MS
        ReelReinService.debugLog(this, "watcher started")
        handler.post(poll)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        alive = false
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screen) }
        // Going away without being asked: nothing would wake ReelRein, so keep it on instead.
        if (!stopping && Keys.prefs(this).getBoolean(Keys.BANK_SAFE, false)) failOpen(this, "watcher stopped")
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (Keys.prefs(this).getBoolean(Keys.BANK_SAFE, false)) failOpen(this, "watcher task removed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun check() {
        val now = System.currentTimeMillis()
        // Reads overlap: Android can write an event slightly after its own timestamp.
        if (now < lastChecked - OVERLAP_MS) front = FrontTracker(IgSignatures.PACKAGE) // the clock was moved back
        val from = minOf(lastChecked, now) - OVERLAP_MS
        val events = runCatching { usm.queryEvents(from, now) }.getOrNull() ?: return
        lastChecked = now
        val e = UsageEvents.Event()
        var opened = false
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val pkg = e.packageName ?: continue
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED ->
                    if (front.resumed(pkg, e.className, e.timeStamp)) opened = now - e.timeStamp < FRESH_MS
                UsageEvents.Event.ACTIVITY_PAUSED -> front.paused(pkg, e.className, e.timeStamp)
            }
        }
        if (opened || !front.inFront) {
            lastLateWake = 0L
            lateWakeGap = LATE_WAKE_EVERY_MS
        }
        if (!front.inFront || A11yToggle.isEnabled(this)) return
        if (!opened) {
            // In front and unguarded, but the opening itself was missed. Less and less often, in
            // case ReelRein has its own reason to be asleep (the other half of a split screen).
            val t = android.os.SystemClock.elapsedRealtime()
            if (lastLateWake != 0L && t - lastLateWake < lateWakeGap) return
            if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return
            if (lastLateWake != 0L) lateWakeGap = (lateWakeGap * 2).coerceAtMost(LATE_WAKE_MAX_MS)
            lastLateWake = t
        }
        wake(late = !opened)
    }

    private fun wake(late: Boolean) {
        // Pause screen first (Instagram pauses behind it), then wake ReelRein to fill it in.
        // Not on a late wake: ReelRein itself checks first that Instagram really is what's on screen.
        val early = !late && ReelReinService.pauseNeeded(this) && android.provider.Settings.canDrawOverlays(this)
        if (early) com.naman.reelrein.overlay.Gate.showSplash(this)
        val ok = A11yToggle.enable(this)
        val what = if (late) "Instagram was already open" else "Instagram opened"
        ReelReinService.debugLog(this, "bank-safe: $what, waking ReelRein (early screen=$early)")
        com.naman.reelrein.telemetry.Usage.count("bank_safe_wake", props = mapOf("ok" to ok.toString()))
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Bank-safe mode", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown while ReelRein waits for Instagram with accessibility switched off"
                setShowBadge(false)
            },
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_FROM, MainActivity.FROM_NOTIFICATION),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_verified_user)
            .setContentTitle("ReelRein is waiting for Instagram")
            .setContentText("Accessibility stays off until Instagram opens")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    companion object {
        private const val CHANNEL = "bank_safe"
        private const val NOTIFICATION_ID = 7
        private const val POLL_MS = 200L
        private const val POLL_OFF_MS = 5_000L
        private const val OVERLAP_MS = 1_500L
        private const val FRESH_MS = 3_000L
        private const val FIRST_LOOK_BACK_MS = 2 * 60 * 60_000L
        private const val LATE_WAKE_EVERY_MS = 30_000L
        private const val LATE_WAKE_MAX_MS = 10 * 60_000L

        /** The watcher is running in this process right now (it dies with the process). */
        @Volatile var alive = false
            private set

        /**
         * The watcher is gone, so nothing would switch ReelRein back on when Instagram opens.
         * Fail open: switch the accessibility service on now (bank-safe pauses until the watcher
         * is back) rather than leave Instagram unguarded.
         */
        fun failOpen(ctx: Context, why: String) {
            if (A11yToggle.isEnabled(ctx)) return
            val ok = A11yToggle.enable(ctx)
            ReelReinService.debugLog(ctx, "bank-safe: $why, accessibility back on (ok=$ok)")
            com.naman.reelrein.telemetry.Usage.count("bank_safe_fail_open", props = mapOf("why" to why.substringBefore(' ', why).take(20), "ok" to ok.toString()))
        }

        fun hasUsageAccess(ctx: Context): Boolean {
            val ops = ctx.getSystemService(AppOpsManager::class.java)
            val mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            return mode == AppOpsManager.MODE_ALLOWED
        }

        /** Everything bank-safe mode needs is in place. */
        fun ready(ctx: Context) = A11yToggle.canToggle(ctx) && hasUsageAccess(ctx)

        /** @param switchedOff true when the user just turned bank-safe mode off. */
        fun sync(ctx: Context, switchedOff: Boolean = false) {
            val on = Keys.prefs(ctx).getBoolean(Keys.BANK_SAFE, false) && ready(ctx)
            val intent = Intent(ctx, LaunchWatcher::class.java)
            if (on) {
                Watchdog.schedule(ctx)
                runCatching { ctx.startForegroundService(intent) }
                    .onFailure {
                        com.naman.reelrein.telemetry.Usage.nonFatal("watcher_start", it)
                        failOpen(ctx, "watcher start refused")
                    }
            } else {
                Watchdog.cancel(ctx)
                Reviver.cancel(ctx)
                ctx.stopService(intent)
                // Leaving bank-safe mode: the service should simply stay on from now on.
                if (switchedOff && A11yToggle.canToggle(ctx)) A11yToggle.enable(ctx)
            }
        }
    }
}

/**
 * A dead man's switch. While the watcher runs it keeps pushing this alarm into the future; if
 * it's killed, the alarm goes off and starts it again. Android's own restart takes up to a
 * quarter of an hour after a few kills. The alarm never wakes a sleeping phone.
 */
class Reviver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Keys.prefs(context).getBoolean(Keys.BANK_SAFE, false)) return
        arm(context, context.getSystemService(PowerManager::class.java).isInteractive)
        if (LaunchWatcher.alive) return
        ReelReinService.debugLog(context, "watcher was gone, starting it again")
        LaunchWatcher.sync(context)
    }

    companion object {
        const val AFTER_MS = 15_000L
        const val AFTER_OFF_MS = 60_000L

        private fun intent(ctx: Context) = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, Reviver::class.java).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        fun arm(ctx: Context, screenOn: Boolean) {
            val am = ctx.getSystemService(android.app.AlarmManager::class.java) ?: return
            val at = android.os.SystemClock.elapsedRealtime() + if (screenOn) AFTER_MS else AFTER_OFF_MS
            // Exact alarms are allowed for apps exempt from battery optimization (part of setup).
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            runCatching {
                if (exact) am.setExact(android.app.AlarmManager.ELAPSED_REALTIME, at, intent(ctx))
                else am.set(android.app.AlarmManager.ELAPSED_REALTIME, at, intent(ctx))
            }.onFailure { com.naman.reelrein.telemetry.Usage.nonFatal("reviver_arm", it) }
        }

        fun cancel(ctx: Context) {
            ctx.getSystemService(android.app.AlarmManager::class.java)?.cancel(intent(ctx))
        }
    }
}

/** Restarts the watcher after a reboot or an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        com.naman.reelrein.telemetry.Usage.start(context)
        val why = if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) "update" else "boot"
        com.naman.reelrein.telemetry.Usage.count("boot_event", props = mapOf("kind" to why))
        if (Keys.prefs(context).getBoolean(Keys.BANK_SAFE, false)) LaunchWatcher.sync(context)
    }
}

/**
 * Every 15 minutes (and after a reboot), while bank-safe mode is on: if ReelRein is asleep but
 * the watcher that should wake it is gone (vivo kills background services under memory
 * pressure), restart the watcher, or failing that switch ReelRein back on.
 */
class Watchdog : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val ctx = applicationContext
        if (!Keys.prefs(ctx).getBoolean(Keys.BANK_SAFE, false)) return false
        if (!LaunchWatcher.alive) {
            runCatching { ctx.startForegroundService(Intent(ctx, LaunchWatcher::class.java)) }
            Handler(Looper.getMainLooper()).postDelayed({
                if (!LaunchWatcher.alive) LaunchWatcher.failOpen(ctx, "watcher dead (watchdog)")
                jobFinished(params, false)
            }, 3_000)
            return true
        }
        return false
    }

    override fun onStopJob(params: JobParameters?) = false

    companion object {
        private const val JOB_ID = 7301

        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(JOB_ID) != null) return
            runCatching {
                js.schedule(
                    JobInfo.Builder(JOB_ID, ComponentName(ctx, Watchdog::class.java))
                        .setPeriodic(15 * 60_000L)
                        .setPersisted(true)
                        .build(),
                )
            }
        }

        fun cancel(ctx: Context) {
            ctx.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
    }
}

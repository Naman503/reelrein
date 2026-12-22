package com.naman.reelrein

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.naman.reelrein.SessionState.Session
import com.naman.reelrein.overlay.Gate
import com.naman.reelrein.overlay.HudActions
import com.naman.reelrein.overlay.HudState
import com.naman.reelrein.overlay.Overlays
import com.naman.reelrein.overlay.PauseInfo
import com.naman.reelrein.overlay.TimesUpInfo
import java.lang.ref.WeakReference
import com.naman.reelrein.telemetry.Buckets
import com.naman.reelrein.telemetry.Usage

/**
 * The only long-running piece. While Instagram is closed it receives nothing but app-switch
 * events (and in bank-safe mode it isn't running at all); scroll/click events are switched on
 * only while Instagram is in front.
 *
 * Flow: Instagram opens -> pause screen -> pick a session length -> counter pill + reel
 * counting (+ 2x if enabled) -> time's up screen -> close or +5 min.
 */
class ReelReinService : AccessibilityService(), SharedPreferences.OnSharedPreferenceChangeListener {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var stats: StatsStore
    private lateinit var overlays: Overlays
    private lateinit var speed: SpeedLock
    private lateinit var audio: AudioGate
    private lateinit var autoScroll: AutoScroll
    private val state = SessionState
    private val counter get() = state.counter

    private var connected = false
    private var sleepingOnPurpose = false
    private var igInFront = false
    private var lastTick = 0L
    private var pendingMs = 0L
    private var pendingReelMs = 0L
    private var pending2xMs = 0L
    private var ticks = 0
    private var onReels = false

    // Speed: after a real touch cancels a HOLD, or the pill was tapped for 1x,
    // wait until the next reel settles before turning 2x on again.
    private var waitingForNextReel = false
    private var lostAt = 0L
    private var lastScrollUptime = 0L

    // Which reel (pager position) is on screen, and how many lock attempts it has had.
    private var currentIndex = -1
    private var attempts = 0

    override fun onServiceConnected() {
        Usage.start(this)
        Usage.once("setup_accessibility")
        prefs = Keys.prefs(this)
        if (state.restoreOnce(this)) {
            debug { "session restored after a restart (${state.session?.usedMs?.div(1000)} s used)" }
            Usage.count("session_restored")
        }
        // Connected: normally, or switched on by bank-safe mode. If the last run never reached
        // onDestroy, Android killed it (or it crashed) and has now restarted it.
        val runtime = getSharedPreferences("runtime", MODE_PRIVATE)
        if (runtime.getBoolean(RT_ALIVE, false)) Usage.count("a11y_restart")
        runtime.edit().putBoolean(RT_ALIVE, true).apply()
        Usage.count("a11y_connected", props = mapOf("mode" to if (prefs.getBoolean(Keys.BANK_SAFE, false)) "bank_safe" else "normal"))
        stats = StatsStore(this)
        audio = AudioGate(this)
        audio.restore() // in case a previous run was killed while Instagram was muted
        // No muting needed any more: Instagram pauses itself behind the pause screen.
        overlays = Overlays(this, onFullShown = {}, onFullHidden = {})
        overlays.onStep = { screen, step -> Usage.count("screen_step", props = mapOf("screen" to screen, "step" to step)) }
        Gate.onBack = {
            screenLeft("back")
            if (igInFront) closeInstagram(endedBy()) else overlays.hideFull()
        }
        Gate.onLeave = { scheduleReconcile(RECONCILE_MS) }
        Gate.onResumed = {
            // Lift the cover once the pause screen has been in front for a moment.
            handler.removeCallbacks(dropCover)
            handler.postDelayed(dropCover, COVER_SETTLE_MS)
        }
        Gate.log = { m -> debug { "gate: $m" } }
        speed = SpeedLock(
            this, handler,
            onLost = { onHoldLost() },
            readHint = ::readSpeedHint,
            pagerMovedSince = { since -> lastScrollUptime > since },
            onChanged = { refreshHud() },
            cancelPoint = { if (igInFront) overlays.ensureCancelPad() else null },
            log = { m -> debug { m } },
            lockConfirmed = { now() - lockToastAt < 2_500 || visibleText(IgSignatures.TOAST_LOCKED, anyApp = true) },
            onResult = ::onLockResult,
            shouldStop = { topAppPackage() != IgSignatures.PACKAGE || isAdOnScreen() || autoScroll.sheetOpen() },
        )
        autoScroll = AutoScroll(this, handler) { m -> debug { m } }
        showSeconds = prefs.getBoolean(Keys.TIME_SECONDS, true)
        prefs.registerOnSharedPreferenceChangeListener(this)
        connected = true
        instanceRef = WeakReference(this)
        setListening(false)
        registerReceiver(screenReceiver, android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_OFF)
            addAction(android.content.Intent.ACTION_SCREEN_ON)
            addAction(android.content.Intent.ACTION_USER_PRESENT)
            addAction(android.content.Intent.ACTION_DREAMING_STARTED)
            addAction(android.content.Intent.ACTION_DREAMING_STOPPED)
        })
        // Bank-safe mode switches us on because Instagram just opened. The watcher already put
        // the (empty) pause screen up; fill it in now. Otherwise cover Instagram this instant.
        if (Gate.splash && !keyguardLocked()) {
            debug { "awake: taking over the early screen" }
            enterInstagram()
            return
        }
        if (!keyguardLocked() && topAppPackage() == IgSignatures.PACKAGE && pauseNeededOnEnter()) overlays.showCover()
        scheduleReconcile(0)
        // Woken for nothing (or switched on while the watcher was away): go back to sleep.
        // Entering Instagram cancels this.
        if (prefs.getBoolean(Keys.BANK_SAFE, false) && LaunchWatcher.ready(this)) handler.postDelayed(sleep, IDLE_SLEEP_MS)
    }

    // ---------------- screen lock ----------------
    // Locking the phone isn't leaving Instagram. While the screen is off or locked, nothing
    // is decided; on unlock, the time away is compared with the re-lock time.

    private var lockToastAt = 0L
    private var screenLocked = false
    private var awaySince = 0L

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: android.content.Intent) {
            when (i.action) {
                android.content.Intent.ACTION_SCREEN_OFF, android.content.Intent.ACTION_DREAMING_STARTED -> {
                    debug { if (i.action == android.content.Intent.ACTION_SCREEN_OFF) "screen off" else "screensaver on" }
                    screenLocked = true
                    overlays.hideHud()
                    overlays.hideCover()
                    if (igInFront && awaySince == 0L) {
                        accrue()
                        flushTime()
                        awaySince = now()
                        speed.forget()
                        handler.removeCallbacks(engage)
                    }
                }
                android.content.Intent.ACTION_SCREEN_ON, android.content.Intent.ACTION_USER_PRESENT,
                android.content.Intent.ACTION_DREAMING_STOPPED -> {
                    if (keyguardLocked()) return
                    debug { "unlocked" }
                    screenLocked = false
                    scheduleReconcile(RECONCILE_MS)
                }
            }
        }
    }

    private fun keyguardLocked() =
        getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (!connected) return
        val pkg = e.packageName?.toString() ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> onWindowChanged(pkg, e)
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> if (igInFront && pkg == IgSignatures.PACKAGE) onScrolled(e)
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> if (igInFront && pkg == IgSignatures.PACKAGE) scheduleSurfaceCheck(600)
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ->
                if (pkg == IgSignatures.PACKAGE && e.text.any { it.contains(IgSignatures.TOAST_LOCKED) }) lockToastAt = now()
        }
    }

    override fun onInterrupt() = Usage.count("a11y_interrupt")

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        Gate.onBack = null
        Gate.onLeave = null
        Gate.onResumed = null
        getSharedPreferences("runtime", MODE_PRIVATE).edit().putBoolean(RT_ALIVE, false).apply()
        Usage.count("a11y_disconnected", props = mapOf("reason" to if (sleepingOnPurpose) "bank_safe_sleep" else "stopped"))
        if (connected) {
            if (igInFront) leaveInstagram()
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            overlays.hideAll()
            audio.restore()
        }
        if (instanceRef.get() === this) instanceRef = WeakReference(null)
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------------- foreground tracking ----------------

    private fun onWindowChanged(pkg: String, e: AccessibilityEvent) {
        debug { "window pkg=$pkg cls=${e.className}" }
        if (screenLocked || keyguardLocked()) return // locked: decide on unlock
        // Fast path: Instagram just appeared and will need the pause screen. Cover it this
        // frame; the decision itself happens in reconcile() a moment later.
        if (pkg == IgSignatures.PACKAGE && !igInFront && !overlays.fullShowing && pauseNeededOnEnter()) {
            overlays.showCover()
        }
        if (pkg == IgSignatures.PACKAGE && igInFront) scheduleSurfaceCheck(400)
        // Instagram finished launching on top of the pause screen: cover it and bring the
        // pause screen back right now, not after the usual settle delay.
        if (pkg == IgSignatures.PACKAGE && overlays.fullShowing && !Gate.resumed) {
            overlays.showCover()
            scheduleReconcile(0)
            return
        }
        scheduleReconcile(RECONCILE_MS)
    }

    private fun scheduleReconcile(delay: Long) {
        handler.removeCallbacks(reconcile)
        handler.postDelayed(reconcile, delay)
    }

    /**
     * The one place that decides what's going on, from which app window is really in front
     * (not from the stream of window events, which on vivo includes volume popups, control
     * centre, Discover and fingerprint screens in odd orders).
     */
    private val homePackages by lazy {
        val home = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
        // Settings' FallbackHome answers HOME on many ROMs: it isn't a home screen.
        packageManager.queryIntentActivities(home, 0).mapNotNull { it.activityInfo?.packageName }.toSet() - "com.android.settings"
    }

    private fun isLauncher(pkg: String) = pkg in homePackages

    private var ensureTries = 0

    private val ensureInstagramInFront: Runnable = object : Runnable {
        override fun run() = ensureInstagram(this)
    }

    private fun ensureInstagram(self: Runnable) {
        if (screenLocked || keyguardLocked() || state.session == null) return
        // Home (or recents) pressed on purpose just now: respect it.
        if (SystemClock.elapsedRealtime() - Gate.lastLeaveHintAt < 1_500) return
        val top = topAppPackage()
        if (top == IgSignatures.PACKAGE) return
        if (top == null || top == packageName) { // unknown or the pause screen still closing: look again
            if (++ensureTries <= 3) handler.postDelayed(self, 300)
            return
        }
        if (top !in IgSignatures.LAUNCHER_COMPANIONS && !isLauncher(top)) return
        debug { "Instagram wasn't under the pause screen (top=$top), bringing it forward" }
        Usage.count("detect_issue", props = mapOf("kind" to "ig_not_under_gate"))
        packageManager.getLaunchIntentForPackage(IgSignatures.PACKAGE)?.let { i ->
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)
            runCatching { startActivity(i) }.onFailure { Usage.nonFatal("ig_refront", it) }
        }
    }

    private var callOnTop = false

    private val reconcile = Runnable {
        if (screenLocked || keyguardLocked()) return@Runnable
        val top = topAppPackage()
        trackCall(top)
        when {
            top == IgSignatures.PACKAGE -> when {
                !igInFront -> enterInstagram()
                awaySince > 0 -> backFromLock()
                // Instagram popped above the pause screen (it finishes launching after we open).
                overlays.fullShowing && !Gate.resumed -> {
                    if (now() - lastGateOpen > GATE_REOPEN_MS) {
                        debug { "pause screen back to front" }
                        Usage.count("gate_reopened")
                        overlays.showCover()
                        Gate.open(this)
                        lastGateOpen = now()
                    }
                }
                !overlays.fullShowing -> overlays.hideCover()
            }
            top == packageName -> Unit // the pause screen or ReelRein's own settings
            top == null -> Unit
            // Notification shade, control centre and the like slide over Instagram: not leaving.
            top in IgSignatures.SYSTEM_SHEETS -> handler.removeCallbacks(engage)
            else -> {
                overlays.hideCover()
                if (igInFront) {
                    debug { "left Instagram for $top" }
                    state.leftForCall = top in IgSignatures.CALL_APPS
                    val fromPause = overlays.fullShowing
                    if (fromPause) screenLeft("home")
                    overlays.hideFull()
                    val s = state.session
                    if (fromPause && (s == null || s.timesUpShown)) {
                        s?.let { reportSessionEnd(it, "times_up") }
                        state.session = null
                        state.save(this, inInstagram = false)
                    }
                    leaveInstagram()
                    if (fromPause && state.session == null) killInstagramSoon()
                } else if (overlays.fullShowing) {
                    overlays.hideFull() // a preview, left by going elsewhere
                }
            }
        }
    }

    private var lastGateOpen = 0L

    /** Phone call bookkeeping for the session grace (see SessionState.leftForCall). */
    private fun trackCall(top: String?) {
        if (!state.leftForCall || top == null) return
        when {
            top in IgSignatures.CALL_APPS -> callOnTop = true
            else -> {
                if (callOnTop) state.lastLeftAt = now() // the grace counts from the call's end
                callOnTop = false
                val neutral = top == IgSignatures.PACKAGE || top == packageName || top in IgSignatures.SYSTEM_SHEETS ||
                    top in IgSignatures.LAUNCHER_COMPANIONS || isLauncher(top)
                if (!neutral) state.leftForCall = false // went on to another app after the call
            }
        }
    }

    /** Back after the screen was off: continue, or a new session if away longer than the re-lock time. */
    private fun backFromLock() {
        val away = now() - awaySince
        awaySince = 0L
        debug { "back from lock after ${away / 1000}s" }
        lastTick = now()
        if (overlays.fullShowing) {
            if (!Gate.resumed) Gate.open(this)
            return
        }
        if (away >= relockMs() && prefs.getBoolean(Keys.INTERCEPT, true)) {
            overlays.showCover()
            startNewOpen()
        } else {
            refreshHud()
            scheduleSurfaceCheck(400)
            waitingForNextReel = false
            scheduleEngage(SETTLE_MS + 300)
        }
    }

    /** Will opening Instagram right now show the pause screen? */
    private fun pauseNeededOnEnter(): Boolean = pauseNeeded(this)

    /** The package of the app window that's really in front (null if unknown). */
    private fun topAppPackage(): String? {
        val apps = runCatching { windows }.getOrNull().orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        if (apps.isEmpty()) {
            Usage.count("detect_issue", props = mapOf("kind" to "no_windows"))
            return rootInActiveWindow?.packageName?.toString()
        }
        val top = apps.firstOrNull { it.isActive } ?: apps.maxByOrNull { it.layer }
        return top?.root?.packageName?.toString()
    }


    private fun enterInstagram() {
        handler.removeCallbacks(sleep)
        igInFront = true
        setListening(true)
        lastTick = now()
        handler.removeCallbacks(tick)
        handler.post(tick)

        val sameSession = state.stillSameSession(relockMs())
        state.leftForCall = false
        if (sameSession) {
            // Came back quickly (share sheet, notification, app switch): same session.
            Usage.count("session_resumed")
            debug { "enter Instagram: same session" }
            overlays.hideCover()
            if (Gate.splash) Gate.close() // the watcher's early screen isn't needed
            overlays.ensureCancelPad()
            scheduleSurfaceCheck(500)
            refreshHud()
            return
        }
        startNewOpen()
    }

    /** A fresh open of Instagram: count it and show the pause screen (or start straight away). */
    private fun startNewOpen() {
        debug { "enter Instagram: new open" }
        state.session?.let { reportSessionEnd(it, "left") } // away longer than the re-pause time
        state.session = null
        state.save(this, inInstagram = false)
        state.autoScrollDone = false
        state.autoScrollTries = 0
        state.autoScrollFailedAtReel = -1
        state.hudHidden = false
        counter.reset()
        stats.addOpen()
        Usage.count("instagram_opened")
        if (prefs.getBoolean(Keys.INTERCEPT, true)) {
            showPause()
            lastGateOpen = now()
        } else {
            overlays.hideCover()
            startSession(null)
        }
    }

    private fun leaveInstagram() {
        if (!igInFront) return
        debug { "leave Instagram" }
        accrue()
        flushTime()
        igInFront = false
        // Locked, then unlocked straight into another app: the time away started at the lock.
        state.lastLeftAt = if (awaySince > 0) awaySince else now()
        awaySince = 0L
        state.save(this, inInstagram = false)
        handler.removeCallbacks(tick)
        handler.removeCallbacks(surfaceCheck)
        handler.removeCallbacks(engage)
        speed.forget()
        setOnReels(false)
        overlays.hideAll()
        // A session that hit its limit is over; reopening starts with the pause screen again.
        state.session?.takeIf { it.timesUpShown }?.let {
            reportSessionEnd(it, "times_up")
            state.session = null
            state.save(this, inInstagram = false)
        }
        setListening(false)
        Usage.flushSoon()
        if (prefs.getBoolean(Keys.BANK_SAFE, false) && LaunchWatcher.ready(this)) {
            handler.removeCallbacks(sleep)
            handler.postDelayed(sleep, SLEEP_AFTER_MS)
        }
    }

    /** Bank-safe mode: switch accessibility off until the watcher sees Instagram again. */
    private var sleepRetried = false
    private fun sleepRunnable(): Runnable = sleep

    private val sleep = Runnable {
        if (igInFront) return@Runnable
        // Only sleep if the watcher that wakes us is really running; otherwise stay on.
        if (!LaunchWatcher.alive) {
            LaunchWatcher.sync(this)
            if (!sleepRetried) {
                sleepRetried = true
                handler.postDelayed(sleepRunnable(), 2_000)
            } else {
                debug { "bank-safe: watcher not running, staying on" }
                Usage.count("bank_safe_stay_on")
                sleepRetried = false
            }
            return@Runnable
        }
        sleepRetried = false
        debug { "bank-safe: switching off" }
        sleepingOnPurpose = true
        Usage.count("bank_safe_sleep")
        audio.restore()
        disableSelf()
    }

    /** Subscribe to scroll/click events (and not-important views) only while Instagram is in front. */
    private fun setListening(active: Boolean) {
        val info = serviceInfo ?: return
        info.eventTypes = if (active) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_VIEW_CLICKED or
                AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED // toasts ("Locked at 2x speed")
        } else {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        }
        val baseFlags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        info.flags = if (active) baseFlags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS else baseFlags
        serviceInfo = info
    }

    // ---------------- session ----------------

    private fun showPause() {
        val day = stats.day()
        val base = prefs.getInt(Keys.PAUSE_SECONDS, 5)
        val seconds = if (prefs.getBoolean(Keys.ESCALATE, true)) {
            (base + (day.opens - 1) * ESCALATE_STEP_S).coerceIn(base, MAX_PAUSE_S.coerceAtLeast(base))
        } else {
            base
        }
        speed.forget()
        Usage.count("pause_shown")
        Usage.count("pause_detail", props = mapOf("wait" to Buckets.waitSeconds(seconds), "nth" to Buckets.opens(day.opens)))
        Usage.once("first_pause")
        overlays.showPause(
            seconds = seconds,
            info = PauseInfo(day.opens, stats.opensLast24h(), formatDuration(day.ms), formatDuration(day.reelMs), day.reels, comparison(), brainMood()),
            initialMinutes = lastMinutes(),
            onStart = { minutes ->
                rememberMinutes(minutes)
                Usage.count("pause_result", props = mapOf("choice" to "opened"))
                Usage.count("limit_chosen", props = mapOf("minutes" to Buckets.limitMinutes(minutes)))
                ackReelCapIfReached() // the pause screen already showed today's reels and the fried brain
                startSession(minutes * 60_000L)
                backToInstagram()
            },
            onClose = {
                Usage.count("pause_result", props = mapOf("choice" to "closed"))
                screenLeft("button")
                closeInstagram(null)
            },
        )
        refreshHud()
    }

    private fun startSession(limitMs: Long?) {
        overlays.ensureCancelPad() // ready before the first 2x press
        state.session = Session(limitMs)
        state.save(this, inInstagram = true)
        Usage.count("session_start", props = mapOf(
            "limit" to (limitMs?.let { Buckets.limitMinutes((it / 60_000).toInt()) } ?: "none"),
            "via" to if (limitMs == null) "no_pause" else "pause",
        ))
        Usage.once("first_session")
        lastTick = now()
        refreshHud()
        scheduleSurfaceCheck(300)
    }

    private fun showTimesUp(s: Session) {
        debug { "time's up after ${s.usedMs / 1000} s (limit ${s.limitMs?.div(1000)} s)" }
        s.timesUpShown = true
        speed.forget()
        Usage.count("times_up")
        overlays.showTimesUp(
            sessionInfo(s),
            initialMinutes = lastMinutes(),
            onStart = { minutes ->
                rememberMinutes(minutes)
                Usage.count("times_up_result", props = mapOf("choice" to "extended"))
                Usage.count("extend_chosen", props = mapOf("minutes" to Buckets.limitMinutes(minutes)))
                s.limitMs = s.usedMs + minutes * 60_000L
                s.timesUpShown = false
                backToInstagram()
            },
            onClose = {
                Usage.count("times_up_result", props = mapOf("choice" to "closed"))
                screenLeft("button")
                closeInstagram("times_up")
            },
        )
        refreshHud()
    }

    /** How long you can be away from Instagram before the pause screen comes back (0 = always). */
    private fun relockMs() = prefs.getInt(Keys.RELOCK_SECONDS, DEFAULT_RELOCK_S) * 1000L

    private fun lastMinutes() = prefs.getInt(Keys.LAST_MINUTES, 10)

    private fun rememberMinutes(m: Int) = prefs.edit().putInt(Keys.LAST_MINUTES, m).apply()

    /**
     * Which full screen was left, at which step, and how (its button, Back, or Home / another
     * app). Fixed words only.
     */
    private fun screenLeft(via: String) {
        val screen = overlays.fullKind ?: return
        Usage.count("screen_exit", props = mapOf("screen" to screen, "step" to (overlays.fullStep ?: screen), "via" to via))
    }

    /** Why a session that's being closed ended, from the screen on top. */
    private fun endedBy(): String? = when (overlays.fullKind) {
        "times_up" -> "times_up"
        "brain_full" -> "reel_cap"
        "change_limit" -> "back"
        else -> null // the pause screen: no session yet
    }

    /**
     * One finished session, in ranges: how long, time on Reels, reels, whether it had a limit
     * and how it ended. A session with time in Instagram but no Reels found at all is also how
     * a missed Reels screen shows up.
     */
    private fun reportSessionEnd(s: Session, how: String) {
        if (s.reported) return
        s.reported = true
        Usage.count("session_end", props = mapOf(
            "length" to Buckets.duration(s.usedMs),
            "reel_time" to Buckets.duration(s.reelMs),
            "reels" to Buckets.reels(s.reels),
            "limit" to if (s.limited) "set" else "none",
            "end" to how,
        ))
        if (s.usedMs >= 2 * 60_000 && s.reels == 0 && s.reelMs == 0L) {
            Usage.count("detect_issue", props = mapOf("kind" to "no_reels_seen"))
        }
    }

    /**
     * "Close Instagram" / "I don't want to open Instagram" / Back on the pause screen: go home,
     * then end Instagram's background process so it's really closed, not just hidden.
     */
    private fun closeInstagram(how: String?) {
        debug { "close Instagram" }
        overlays.hideFull()
        speed.forget()
        state.session?.let { if (how != null) reportSessionEnd(it, how) else reportSessionEnd(it, "closed") }
        state.session = null
        state.save(this, inInstagram = false)
        performGlobalAction(GLOBAL_ACTION_HOME)
        killInstagramSoon()
    }

    /**
     * Android protects a just-used app for a while, so try now and again a minute later
     * (skipped if you've gone back to Instagram in the meantime).
     */
    private fun killInstagramSoon() {
        for (delay in listOf(KILL_DELAY_MS, KILL_RETRY_MS)) {
            handler.postDelayed({
                if (igInFront) return@postDelayed // you went back to Instagram
                runCatching {
                    getSystemService(android.app.ActivityManager::class.java).killBackgroundProcesses(IgSignatures.PACKAGE)
                }.onFailure { Usage.nonFatal("kill_instagram", it) }
                debug { "asked Android to close Instagram's background process" }
            }, delay)
        }
    }

    /** "Open Instagram for N min" / Continue: our screen closes and Instagram resumes underneath. */
    private fun backToInstagram() {
        val forwarded = Gate.bringInstagramForward()
        debug { "back to Instagram (brought forward=$forwarded)" }
        overlays.hideFull()
        // Instagram should simply be there under the pause screen. If Android brought back
        // the home screen instead (seen after a cold start under the early screen), bring
        // Instagram forward like a tap on its icon: same place, no restart.
        handler.removeCallbacks(ensureInstagramInFront)
        ensureTries = 0
        handler.postDelayed(ensureInstagramInFront, 450)
        lastTick = now()
        refreshHud()
        scheduleSurfaceCheck(500)
        waitingForNextReel = false
        scheduleEngage(SETTLE_MS + 300)
    }

    private val dropCover = Runnable { if (Gate.resumed) overlays.hideCover() }

    /** "12m less on Reels than yesterday so far" (compares with yesterday up to this time). */
    private fun comparison(): String? {
        val today = stats.day()
        val yesterday = stats.day(java.time.LocalDate.now().minusDays(1))
        if (yesterday.reelMs <= 0) return null
        val diff = today.reelMs - yesterday.reelMs
        return when {
            diff <= -60_000 -> "${formatDuration(-diff)} less on Reels than all of yesterday"
            diff >= 60_000 -> "${formatDuration(diff)} more on Reels than all of yesterday"
            else -> "About the same time on Reels as yesterday"
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!igInFront) return
            accrue()
            val s = state.session
            val limit = s?.limitMs
            if (s != null && limit != null && !s.timesUpShown && s.usedMs >= limit) showTimesUp(s)
            if (pendingMs >= FLUSH_MS) flushTime()
            // Safety net for a missed "left Instagram" event.
            if (++ticks % 5 == 0) {
                scheduleReconcile(0) // safety net for a missed change
                // Locked in Instagram: the user left when the screen went off.
                state.save(this@ReelReinService, inInstagram = awaySince == 0L && !screenLocked, awaySince = awaySince)
            }
            refreshHud()
            handler.postDelayed(this, 1_000)
        }
    }

    /** Time only counts while a session is running and no full-screen overlay covers Instagram. */
    private fun accrue() {
        val t = now()
        val d = t - lastTick
        lastTick = t
        val s = state.session ?: return
        if (overlays.fullShowing || d <= 0 || screenLocked || awaySince > 0) return // locked time doesn't count
        s.usedMs += d
        pendingMs += d
        if (onReels) {
            s.reelMs += d
            pendingReelMs += d
            if (speedOn() && speed.active) pending2xMs += d
        }
    }

    private fun flushTime() {
        stats.addTimeMs(pendingMs, pendingReelMs)
        stats.add2xMs(pending2xMs)
        pending2xMs = 0
        Usage.minutes("instagram_minutes", pendingMs)
        Usage.minutes("reel_minutes", pendingReelMs)
        pendingMs = 0
        pendingReelMs = 0
    }

    // ---------------- reels ----------------

    private fun onScrolled(e: AccessibilityEvent) {
        lastScrollUptime = SystemClock.uptimeMillis()
        if (state.session == null) return
        val src = e.source
        val id = src?.viewIdResourceName
        debug { "scroll id=$id cls=${e.className} from=${e.fromIndex} to=${e.toIndex} count=${e.itemCount}" }

        if (!IgSignatures.isReelsId(id) || (src != null && !isBig(src))) {
            // Another large list moved (feed, profile grid): we're not on Reels any more.
            if (onReels && src != null && isBig(src)) setOnReels(false)
            return
        }
        state.knownReelsId = id
        setOnReels(true)
        val move = counter.onScroll(e, screenHeight())
        if (move == ReelCounter.Move.FORWARD) addReel()
        // A different reel is on screen, however it got there (swipe, Auto scroll, refresh):
        // whatever was locked belonged to the previous reel.
        if (e.fromIndex >= 0 && e.fromIndex == e.toIndex) {
            if (e.fromIndex != currentIndex) {
                currentIndex = e.fromIndex
                onNewReel()
            }
        } else if (move != ReelCounter.Move.NONE) {
            Usage.count("detect_issue", props = mapOf("kind" to "pager_no_index"))
            onNewReel() // pager without indexes
        }
        // Every scroll event pushes this back, so the press only lands once the reel has stopped.
        // Auto scroll still to do (e.g. the first reel was an ad)? Try once the reel settles.
        if (!state.autoScrollDone && prefs.getBoolean(Keys.AUTO_SCROLL, false)) {
            handler.removeCallbacks(autoScrollWhenSettled)
            handler.postDelayed(autoScrollWhenSettled, SETTLE_MS)
        }
        scheduleEngage(SETTLE_MS)
    }

    /** A different reel is on screen: 2x has to be applied again. */
    private fun onNewReel() {
        waitingForNextReel = false
        attempts = 0
        speed.forget()
        refreshHud()
    }

    /** An unconfirmed lock (no "Locked at 2x" toast) gets one more try on the same reel. */
    private fun onLockResult(r: SpeedLock.Result) {
        if (r == SpeedLock.Result.LOCKED) Usage.count("speed_locked")
        Usage.count("speed_result", props = mapOf("result" to r.name.lowercase(), "method" to speedMethod().name.lowercase()))
        if (r == SpeedLock.Result.UNCONFIRMED && attempts < 1) {
            attempts++
            scheduleEngage(RETRY_MS)
        }
        // This reel has no 2x (photo, unlabelled ad, live): don't keep holding it, wait for the next one.
        if (r == SpeedLock.Result.NO_HINT || r == SpeedLock.Result.SKIPPED) {
            waitingForNextReel = true
            handler.removeCallbacks(engage)
            debug { "no-2x reel, labels: " + shortLabels() }
        }
    }

    /**
     * A visible, on-screen node in any Instagram window containing [text] (Instagram's own UI
     * labels only). All windows, because toasts like "Locked at 2x speed" live in their own.
     * [anyApp]: on Android 12+ a plain text toast is drawn by System UI, not by Instagram.
     */
    private fun visibleText(text: String, anyApp: Boolean = false): Boolean {
        val h = screenHeight()
        val r = Rect()
        val roots = runCatching { windows }.getOrNull().orEmpty().mapNotNull { it.root }
            .ifEmpty { listOfNotNull(rootInActiveWindow) }
            .filter { anyApp || it.packageName?.toString() == IgSignatures.PACKAGE }
        return roots.any { root ->
            root.findAccessibilityNodeInfosByText(text).any { n ->
                n.getBoundsInScreen(r)
                n.isVisibleToUser && r.top >= 0 && r.bottom <= h && r.height() > 0
            }
        }
    }

    private fun setOnReels(value: Boolean) {
        if (onReels == value) return
        onReels = value
        debug { "onReels=$value" }
        if (value) {
            if (state.session != null) Usage.count("reels_entered")
            if (state.session != null && counter.markEntered()) addReel()
            waitingForNextReel = false
            if (!maybeSetAutoScroll()) scheduleEngage(SETTLE_MS)
        } else {
            handler.removeCallbacks(engage)
            speed.forget()
            currentIndex = -1 // coming back may be a different pager
        }
        refreshHud()
    }

    private fun addReel() {
        val s = state.session ?: return
        s.reels++
        stats.addReels(1)
        Usage.count("reels")
        Usage.once("first_reel")
        refreshHud()
        checkReelCap()
    }

    /**
     * Daily reel cap: at the cap (and every 25 reels after, if you keep going) the brain pal
     * is "full" and Instagram pauses behind a screen saying so.
     */
    private fun checkReelCap() {
        val cap = prefs.getInt(Keys.REEL_CAP, 0)
        if (cap <= 0 || overlays.fullShowing) return
        val today = stats.day()
        val runtime = getSharedPreferences("runtime", MODE_PRIVATE)
        val ackDay = runtime.getString("cap_ack_day", "")
        val ackAt = if (ackDay == today.date.toString()) runtime.getInt("cap_ack_reels", 0) else 0
        val next = if (ackAt > 0) ackAt + CAP_REMIND_EVERY else cap
        if (today.reels < next) return
        val s = state.session ?: return
        speed.forget()
        Usage.count("reel_cap_hit")
        overlays.showBrainFull(
            reels = today.reels,
            cap = cap,
            info = sessionInfo(s),
            onClose = {
                Usage.count("reel_cap_result", props = mapOf("choice" to "closed"))
                screenLeft("button")
                closeInstagram("reel_cap")
            },
            onContinue = {
                Usage.count("reel_cap_result", props = mapOf("choice" to "continued"))
                screenLeft("continue")
                runtime.edit().putString("cap_ack_day", today.date.toString()).putInt("cap_ack_reels", today.reels).apply()
                backToInstagram()
            },
        )
        refreshHud()
    }

    /** Over the cap already: count it as seen, so the brain-full screen doesn't follow right after. */
    private fun ackReelCapIfReached() {
        val cap = prefs.getInt(Keys.REEL_CAP, 0)
        val today = stats.day()
        if (cap <= 0 || today.reels < cap) return
        getSharedPreferences("runtime", MODE_PRIVATE).edit()
            .putString("cap_ack_day", today.date.toString()).putInt("cap_ack_reels", today.reels).apply()
    }

    private fun brainMood(): Int = com.naman.reelrein.overlay.BrainView.moodFor(stats.day().reels, prefs.getInt(Keys.REEL_CAP, 0))

    private fun scheduleSurfaceCheck(delayMs: Long) {
        handler.removeCallbacks(surfaceCheck)
        handler.postDelayed(surfaceCheck, delayMs)
    }

    /** After taps and window changes, look for the Reels pager on screen (bounded search). */
    private val surfaceCheck = Runnable {
        if (!igInFront || state.session == null) return@Runnable
        val root = rootInActiveWindow ?: run {
            Usage.count("detect_issue", props = mapOf("kind" to "no_root"))
            return@Runnable
        }
        if (root.packageName?.toString() != IgSignatures.PACKAGE) return@Runnable
        val found = findReelsPager(root)
        debug { "surfaceCheck found=$found" }
        setOnReels(found)
    }

    private fun findReelsPager(root: AccessibilityNodeInfo): Boolean {
        state.knownReelsId?.let { id ->
            if (root.findAccessibilityNodeInfosByViewId(id).any { it.isVisibleToUser && isBig(it) }) return true
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val n = queue.removeFirst()
            visited++
            val id = n.viewIdResourceName
            if (IgSignatures.isReelsId(id) && n.isVisibleToUser && isBig(n)) {
                state.knownReelsId = id
                return true
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return false
    }

    private fun isBig(n: AccessibilityNodeInfo): Boolean {
        val r = Rect()
        n.getBoundsInScreen(r)
        return r.height() >= screenHeight() / 2
    }

    // ---------------- speed ----------------

    private fun speedOn() = prefs.getBoolean(Keys.SPEED_LOCK, false)

    private fun speedMethod() =
        if (prefs.getString(Keys.SPEED_METHOD, "lock") == "hold") SpeedLock.Method.HOLD else SpeedLock.Method.LOCK

    private fun holdX() = resources.displayMetrics.widthPixels * prefs.getFloat(Keys.HOLD_X, IgSignatures.DEFAULT_HOLD_X)
    private fun holdY() = resources.displayMetrics.heightPixels * prefs.getFloat(Keys.HOLD_Y, IgSignatures.DEFAULT_HOLD_Y)

    /** Signed slide for the LOCK gesture: positive is down. */
    private fun slideDy(): Float {
        val dist = screenHeight() * LOCK_SLIDE_FRACTION
        return if (prefs.getString(Keys.LOCK_DIRECTION, "down") == "up") -dist else dist
    }

    private val engage = Runnable {
        if (!igInFront || !onReels || waitingForNextReel || overlays.fullShowing) return@Runnable
        if (state.session == null || !speedOn() || autoScroll.running) return@Runnable
        // Already 2x (a small scroll on the same reel) or a press under way: nothing to check.
        if (!speed.canEngage) return@Runnable
        // Instagram itself must be in front: a press must never land on the control centre,
        // the notification shade or a share chooser sliding over it.
        val top = topAppPackage()
        if (top != IgSignatures.PACKAGE) {
            debug { "engage: $top is in front, no 2x press" }
            return@Runnable
        }
        if (isAdOnScreen()) {
            Usage.count("ad_skipped")
            debug { "ad on screen ($lastAdLabel, reel ${state.session?.reels}): no 2x press" }
            if (prefs.getBoolean(Keys.SKIP_ADS, true) && adSkipIndex != currentIndex) {
                adSkipIndex = currentIndex
                handler.removeCallbacks(skipAd)
                handler.postDelayed(skipAd, AD_SKIP_DELAY_MS)
            }
            return@Runnable
        }
        val sheet = autoScroll.openSheetMarker()
        if (sheet != null) {
            Usage.count("sheet_skipped")
            debug { "sheet or menu open ('$sheet'): no 2x press; labels: ${shortLabels()}" }
            return@Runnable
        }
        debug { "engage ${speedMethod()} at ${holdX()},${holdY()}" }
        speed.engage(speedMethod(), holdX(), holdY(), slideDy())
    }

    /**
     * Ads have no 2x and a tap on them opens the advertiser, so never press on one. Looks for
     * Instagram's exact ad labels ("Ad", "Sponsored") or call-to-action buttons ("Install now",
     * "Learn more"...) on the current screen; the reels above and below sit off-screen.
     */
    /** Debug: short on-screen texts/descriptions in Instagram's windows (to learn ad markers). */
    private fun shortLabels(): String {
        val out = mutableListOf<String>()
        val r = Rect()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || out.size > 40) return
            val t = (n.text ?: n.contentDescription)?.toString()?.trim()
            if (!t.isNullOrEmpty() && t.length <= 24 && n.isVisibleToUser) {
                n.getBoundsInScreen(r)
                out += "'$t'@${r.left},${r.top}" + (if (n.text == null) "(d)" else "")
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        runCatching { windows }.getOrNull().orEmpty().mapNotNull { it.root }
            .filter { it.packageName?.toString() == IgSignatures.PACKAGE }
            .forEach { walk(it, 0) }
        return out.joinToString(" ")
    }

    private val AD_WALK_MAX = 1_500

    /** Pager index where an ad was last skipped (one try per ad). */
    private var adSkipIndex = Int.MIN_VALUE

    /**
     * Skip ads: Instagram's own "scroll forward" accessibility action on the Reels pager, the
     * same as a screen reader's "next". Nothing on the ad is touched, so no ad link can open.
     */
    private val skipAd = Runnable {
        if (!igInFront || !onReels || overlays.fullShowing || autoScroll.running || state.session == null) return@Runnable
        if (topAppPackage() != IgSignatures.PACKAGE || autoScroll.sheetOpen() || !isAdOnScreen()) return@Runnable
        val pager = runCatching { windows }.getOrNull().orEmpty().mapNotNull { it.root }
            .filter { it.packageName?.toString() == IgSignatures.PACKAGE }
            .flatMap { r -> IgSignatures.REELS_ID_HINTS.flatMap { r.findAccessibilityNodeInfosByViewId("${IgSignatures.PACKAGE}:id/$it") } }
            .firstOrNull { it.isVisibleToUser && it.isScrollable }
        val ok = pager?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
        debug { "skip ad: ${if (pager == null) "no pager" else if (ok) "moved on" else "pager refused"}" }
        Usage.count("ad_auto_skip", props = mapOf("result" to if (pager == null) "no_pager" else if (ok) "ok" else "refused"))
        if (ok) {
            stats.addAdSkipped()
            overlays.flashPill("Ad skipped")
            // An ad gone in half a second wasn't a reel watched: take it back off the counts.
            state.session?.let { s -> if (s.reels > 0) { s.reels--; stats.addReels(-1) } }
            refreshHud()
        }
    }
    private var lastAdLabel = ""

    private val adLabels by lazy { IgSignatures.AD_LABELS.map { it.lowercase() }.toSet() }

    /**
     * Walks Instagram's windows for an exact ad label on screen. A tree walk, not
     * findAccessibilityNodeInfosByText: that search doesn't return Instagram's "Ad" label.
     */
    private fun isAdOnScreen(): Boolean {
        val roots = runCatching { windows }.getOrNull().orEmpty().mapNotNull { it.root }
            .filter { it.packageName?.toString() == IgSignatures.PACKAGE }
            .ifEmpty { listOfNotNull(rootInActiveWindow) }
        val h = screenHeight()
        val r = Rect()
        for (root in roots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty()) {
                if (visited >= AD_WALK_MAX) { // couldn't look everywhere: not safe to press
                    debug { "ad check: gave up after $visited nodes, treating as an ad" }
                    return true
                }
                val n = queue.removeFirst()
                visited++
                if (!n.isVisibleToUser) continue // the reels above/below and hidden subtrees
                val t = (n.text ?: n.contentDescription)?.toString()?.trim()
                if (t != null && t.length <= 16 && t.lowercase() in adLabels) {
                    n.getBoundsInScreen(r)
                    if (r.top >= 0 && r.bottom <= h && r.height() > 0) { lastAdLabel = "$t@${r.left},${r.top}"; return true }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
            }
        }
        return false
    }

    /**
     * Instagram's speed hint under a held finger: "Slide down to lock 2x speed" or
     * "Slide down for normal speed". It has no view ID, so it's found by those words.
     * This and the "Ad"/"Sponsored" label are the only on-screen text ReelRein looks at, and
     * nothing is stored.
     */
    private fun readSpeedHint(): SpeedLock.Hint {
        val root = rootInActiveWindow ?: return SpeedLock.Hint.NONE
        if (root.packageName?.toString() != IgSignatures.PACKAGE) return SpeedLock.Hint.NONE
        // Only labels actually on screen: a hidden leftover from the previous reel must not count.
        if (visibleText(IgSignatures.HINT_LOCKED)) return SpeedLock.Hint.LOCKED
        if (visibleText(IgSignatures.HINT_CAN_LOCK)) return SpeedLock.Hint.CAN_LOCK
        return SpeedLock.Hint.NONE
    }

    private fun scheduleEngage(delayMs: Long) {
        handler.removeCallbacks(engage)
        handler.postDelayed(engage, delayMs)
    }

    private fun onHoldLost() {
        debug { "hold lost (real touch)" }
        lostAt = now()
        waitingForNextReel = true
        refreshHud()
    }

    // ---------------- counter pill ----------------

    private val hudActions = object : HudActions {
        override fun onSpeedLock(on: Boolean) {
            Usage.event("pill_action", mapOf("action" to if (on) "speed_on" else "speed_off"))
            prefs.edit().putBoolean(Keys.SPEED_LOCK, on).apply() // the listener does the rest
            refreshHud()
        }

        override fun onAutoScroll(on: Boolean) {
            Usage.event("pill_action", mapOf("action" to if (on) "auto_scroll_on" else "auto_scroll_off"))
            prefs.edit().putBoolean(Keys.AUTO_SCROLL, on).apply()
            overlays.closeHudPanel()
            runAutoScroll(on)
        }

        override fun onChangeLimit() {
            val s = state.session ?: return
            Usage.event("pill_action", mapOf("action" to "change_limit"))
            overlays.closeHudPanel()
            speed.forget()
            overlays.showChangeLimit(
                sessionInfo(s),
                initialMinutes = lastMinutes(),
                onStart = { minutes ->
                    rememberMinutes(minutes)
                    Usage.count("change_limit_result", props = mapOf("choice" to "changed", "minutes" to Buckets.limitMinutes(minutes)))
                    s.limitMs = s.usedMs + minutes * 60_000L
                    s.timesUpShown = false
                    overlays.hideFull()
                    refreshHud()
                    waitingForNextReel = false
                    scheduleEngage(SETTLE_MS)
                },
                onCancel = {
                    Usage.count("change_limit_result", props = mapOf("choice" to "kept"))
                    overlays.hideFull()
                    refreshHud()
                    waitingForNextReel = false
                    scheduleEngage(SETTLE_MS)
                },
            )
            refreshHud()
        }

        override fun onHide() {
            Usage.event("pill_action", mapOf("action" to "hide"))
            state.hudHidden = true
            overlays.hideHud()
        }

        override fun onEndSession() {
            Usage.event("pill_action", mapOf("action" to "end_session"))
            closeInstagram("end_session")
        }

        override fun onMoved(x: Int, y: Int) {
            Usage.count("pill_moved")
            prefs.edit().putInt(Keys.HUD_X, x).putInt(Keys.HUD_Y, y).apply()
        }

        override fun onPanel(open: Boolean) {
            if (open) Usage.count("pill_panel_opened")
        }
    }

    private fun sessionInfo(s: Session) = TimesUpInfo(
        sessionReelTime = formatDuration(s.reelMs),
        sessionReels = s.reels,
        sessionTime = formatDuration(s.usedMs),
        reelTimeToday = formatDuration(stats.day().reelMs + pendingReelMs),
    )

    private fun refreshHud() {
        val s = state.session
        // Never over the lock screen: the pill would show your Reels stats to anyone.
        val locked = screenLocked || awaySince > 0 || keyguardLocked()
        val want = igInFront && s != null && !overlays.fullShowing && !state.hudHidden && !locked &&
            prefs.getBoolean(Keys.HUD, true) &&
            (onReels || !prefs.getBoolean(Keys.HUD_REELS_ONLY, false))
        if (!want || s == null) {
            overlays.hideHud()
            return
        }
        if (!overlays.hudShowing) {
            overlays.showHud(prefs.getInt(Keys.HUD_X, 0), prefs.getInt(Keys.HUD_Y, -1), HudConfig.from(prefs), hudActions)
        }
        val limit = s.limitMs
        val left = limit?.let { (it - s.usedMs).coerceAtLeast(0) }
        val day = stats.day()
        overlays.updateHud(
            HudState(
                reelTime = formatDuration(s.reelMs),
                sessionReels = s.reels,
                usedFraction = if (limit != null && limit > 0) (s.usedMs.toFloat() / limit).coerceIn(0f, 1f) else null,
                timeLeft = left?.let { formatDuration(it) },
                warning = left != null && left < 60_000,
                todayReelTime = formatDuration(day.reelMs + pendingReelMs),
                todayReels = day.reels,
                todayOpens = day.opens,
                speed2x = if (speedOn()) speed.active else null,
                speedLockOn = speedOn(),
                autoScroll = prefs.getBoolean(Keys.AUTO_SCROLL, false),
                adsSkipped = stats.adsSkippedToday(),
                savedByFast = (stats.fastMsToday() + pending2xMs).let { if (it >= 60_000) formatDuration(it) else null },
                mood = brainMood(),
            ),
        )
    }

    // ---------------- auto scroll ----------------

    private val autoScrollWhenSettled = Runnable { maybeSetAutoScroll() }

    /** First time on Reels this session: switch on Instagram's Auto scroll. True if it started. */
    private fun maybeSetAutoScroll(): Boolean {
        if (!prefs.getBoolean(Keys.AUTO_SCROLL, false) || state.autoScrollDone || autoScroll.running) return false
        if (state.session == null || overlays.fullShowing || isAdOnScreen()) return false
        // A retry only on a later reel than the one where it failed (menus closing make scroll
        // events of their own, which must not set off another round of menus).
        if (state.autoScrollTries > 0 && (state.session?.reels ?: 0) <= state.autoScrollFailedAtReel) return false
        runAutoScroll(true)
        return true
    }

    private fun runAutoScroll(want: Boolean) {
        if (!igInFront || !onReels) return
        handler.removeCallbacks(engage)
        speed.forget()
        autoScroll.apply(want) { result ->
            Usage.count("auto_scroll_result", props = mapOf("want" to if (want) "on" else "off", "result" to autoScroll.outcome))
            // Done once it worked; a failure (menu not where expected, user swiped away mid-way)
            // gets one more try on a later reel, never more, so menus don't keep popping open.
            state.autoScrollTries++
            state.autoScrollDone = result != null || state.autoScrollTries >= 2
            if (result == null) state.autoScrollFailedAtReel = state.session?.reels ?: 0
            refreshHud()
            scheduleEngage(SETTLE_MS) // 2x after the menus are closed
        }
    }

    // ---------------- previews (from the settings screen) ----------------

    private fun previewPause() {
        if (igInFront) return
        val day = stats.day()
        overlays.showPause(
            seconds = prefs.getInt(Keys.PAUSE_SECONDS, 5),
            info = PauseInfo(day.opens + 1, stats.opensLast24h() + 1, formatDuration(day.ms), formatDuration(day.reelMs), day.reels),
            initialMinutes = lastMinutes(),
            onStart = { overlays.hideFull() },
            onClose = { overlays.hideFull() },
        )
    }

    private fun previewTimesUp() {
        if (igInFront) return
        val day = stats.day()
        overlays.showTimesUp(
            TimesUpInfo("8:12", 37, "10m", formatDuration(day.reelMs)),
            initialMinutes = lastMinutes(),
            onStart = { overlays.hideFull() },
            onClose = { overlays.hideFull() },
        )
    }

    private fun previewHud() {
        if (igInFront) return
        val preview = object : HudActions {
            override fun onSpeedLock(on: Boolean) = Unit
            override fun onAutoScroll(on: Boolean) = Unit
            override fun onChangeLimit() = Unit
            override fun onHide() = overlays.hideHud()
            override fun onEndSession() = overlays.hideHud()
            override fun onMoved(x: Int, y: Int) {
                prefs.edit().putInt(Keys.HUD_X, x).putInt(Keys.HUD_Y, y).apply()
            }
        }
        overlays.hideHud()
        overlays.showHud(prefs.getInt(Keys.HUD_X, 0), prefs.getInt(Keys.HUD_Y, -1), HudConfig.from(prefs), preview)
        val day = stats.day()
        overlays.updateHud(
            HudState(
                reelTime = "7:42", sessionReels = 12, usedFraction = 0.6f, timeLeft = "5:18", warning = false,
                todayReelTime = formatDuration(day.reelMs), todayReels = day.reels, todayOpens = day.opens,
                speed2x = if (speedOn()) true else null, speedLockOn = speedOn(), autoScroll = prefs.getBoolean(Keys.AUTO_SCROLL, false),
            ),
        )
        handler.postDelayed({ if (!igInFront) overlays.hideHud() }, 10_000)
    }

    override fun onSharedPreferenceChanged(p: SharedPreferences, key: String?) {
        // (Usage reports settings changes itself, also while this service is off.)
        if (key == Keys.TIME_SECONDS) showSeconds = p.getBoolean(key, true)
        if (key in Keys.HUD_LAYOUT_KEYS || key == Keys.HUD_X || key == Keys.HUD_Y) {
            // Rebuild the pill with the new layout (a pill dragged on screen is already there).
            if (overlays.hudShowing && key != Keys.HUD_X && key != Keys.HUD_Y) {
                overlays.hideHud()
                if (igInFront) refreshHud() else previewHud() // live preview over the settings screen
            }
        }
        if (!igInFront) return
        when (key) {
            Keys.SPEED_LOCK -> if (p.getBoolean(key, false)) {
                waitingForNextReel = false
                scheduleEngage(SETTLE_MS)
            } else {
                speed.disengage(speedMethod(), holdX(), holdY(), slideDy())
            }
            Keys.HUD, Keys.HUD_REELS_ONLY -> refreshHud()
        }
    }

    // ---------------- helpers ----------------

    private fun imePackage(): String? =
        Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')

    private fun screenHeight() = resources.displayMetrics.heightPixels

    private fun now() = SystemClock.elapsedRealtime()

    private inline fun debug(msg: () -> String) {
        if (!prefs.getBoolean(Keys.DEBUG_LOG, false)) return
        val m = msg()
        Log.i(TAG, m) // vivo hides Log.d from apps, and sometimes Log.i too...
        DebugFile.append(this, m) // ...so also keep a small file: adb shell run-as com.naman.reelrein cat files/debug.log
    }

    companion object {
        private var instanceRef = WeakReference<ReelReinService>(null)

        /** Will opening Instagram right now show the pause screen? (Shared with the watcher.) */
        fun pauseNeeded(ctx: android.content.Context): Boolean {
            val p = Keys.prefs(ctx)
            if (!p.getBoolean(Keys.INTERCEPT, true)) return false
            val relock = p.getInt(Keys.RELOCK_SECONDS, DEFAULT_RELOCK_S) * 1_000L
            // The watcher may ask before the service is up in a freshly restarted process.
            if (SessionState.restoreOnce(ctx)) debugLog(ctx, "session restored after a restart (asked by the watcher)")
            return !SessionState.stillSameSession(relock)
        }

        /** Debug-log line from outside the service (the watcher, the watchdog). */
        fun debugLog(ctx: android.content.Context, msg: String) {
            if (!Keys.prefs(ctx).getBoolean(Keys.DEBUG_LOG, false)) return
            Log.i(TAG, msg)
            DebugFile.append(ctx, msg)
        }

        enum class Preview { PAUSE, TIMES_UP, HUD }

        /** Shows an overlay over the settings screen. False when the service isn't running. */
        fun preview(which: Preview): Boolean {
            val s = instanceRef.get() ?: return false
            when (which) {
                Preview.PAUSE -> s.previewPause()
                Preview.TIMES_UP -> s.previewTimesUp()
                Preview.HUD -> s.previewHud()
            }
            return true
        }

        private const val TAG = "ReelRein"
        private const val RT_ALIVE = "service_alive"
        const val DEFAULT_RELOCK_S = 10               // leave and come back within this = same session
        private const val SLEEP_AFTER_MS = 5_000L     // bank-safe: switch off this long after leaving
        private const val IDLE_SLEEP_MS = 20_000L
        private const val FLUSH_MS = 10_000L
        private const val SETTLE_MS = 300L            // quiet time after the last scroll before 2x
        private const val AD_SKIP_DELAY_MS = 500L     // a beat on the ad before moving past it
        private const val RETRY_MS = 400L
        private const val KILL_DELAY_MS = 1_200L
        private const val CAP_REMIND_EVERY = 25
        private const val COVER_SETTLE_MS = 80L // after the pause screen's first frame
        private const val RECONCILE_MS = 250L
        private const val GATE_REOPEN_MS = 500L
        private const val KILL_RETRY_MS = 60_000L
        private const val LOCK_SLIDE_FRACTION = 0.14f // how far the lock gesture slides
        private const val ESCALATE_STEP_S = 3
        private const val MAX_PAUSE_S = 30
        private const val MAX_NODES = 800
    }
}

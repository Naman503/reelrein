package com.naman.reelrein.overlay

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import java.lang.ref.WeakReference

/**
 * The pause / time's-up / change-limit screens live in this ordinary full-screen activity,
 * opened on top of Instagram (One Sec does the same). Being a real screen, not a window above
 * everything, means the phone keeps working: Home, Back and the notification shade behave
 * normally. And Instagram, now behind another app, pauses itself, so the reel stops.
 *
 * The content is built by [Overlays]; this activity just hosts it and reports Back and
 * leaving (Home, switching apps) through [Gate].
 */
class GateActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val root = Gate.pendingRoot
        if (root == null) {
            finish()
            return
        }
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
        show(root)
        Gate.current = WeakReference(this)
        onBackPressedDispatcher.addCallback(this) { back() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) setShowWhenLocked(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private var shown: View? = null

    fun show(root: View) {
        if (shown === root) return
        (root.parent as? ViewGroup)?.removeView(root)
        setContentView(root)
        shown = root
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        Gate.pendingRoot?.let { show(it) }
    }

    override fun onResume() {
        super.onResume()
        Gate.resumed = true
        // Tell the service once this screen has really drawn, so the cover can lift right away.
        val decor = window.decorView
        decor.post { decor.postOnAnimation { if (Gate.resumed) Gate.onResumed?.invoke() } }
    }

    override fun onPause() {
        Gate.resumed = false
        super.onPause()
    }

    /** Back = "I don't want to open Instagram". Hooked both ways, as some phones skip one. */
    private fun back() {
        Gate.log("back")
        val handled = Gate.onBack
        if (handled != null && !Gate.splash) return handled()
        // The early screen from bank-safe mode, before ReelRein is awake: Back = leave Instagram.
        Gate.splash = false
        startActivity(android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        close()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            if (event.action == android.view.KeyEvent.ACTION_UP) back()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** Home or recents. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        Gate.log("leave hint (finishing=$isFinishing)")
        Gate.lastLeaveHintAt = android.os.SystemClock.elapsedRealtime()
        if (!isFinishing) Gate.onLeave?.invoke()
    }

    /**
     * Covered by something (another app, control centre, the lock screen). The screen stays
     * open; the service checks what's really in front and decides.
     */
    override fun onStop() {
        super.onStop()
        Gate.log("stop (finishing=$isFinishing)")
        if (!isFinishing) Gate.onLeave?.invoke()
    }

    override fun onDestroy() {
        if (Gate.current?.get() === this) Gate.current = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    fun close() {
        // No slide back to Instagram: it should simply be there.
        if (Build.VERSION.SDK_INT >= 34) overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        finish()
        overridePendingTransition(0, 0)
    }
}

/** Glue between [Overlays] (builds the screens) and [GateActivity] (shows them). */
object Gate {
    var pendingRoot: View? = null
    var current: WeakReference<GateActivity>? = null
    var onBack: (() -> Unit)? = null
    var onLeave: (() -> Unit)? = null
    var onResumed: (() -> Unit)? = null
    @Volatile var resumed = false
    /** When Home/recents was last pressed on this screen (elapsedRealtime). */
    @Volatile var lastLeaveHintAt = 0L
    var log: (String) -> Unit = {}

    /** The empty early screen the bank-safe watcher puts up while ReelRein wakes. */
    @Volatile var splash = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val splashTimeout = Runnable { if (splash) close() }

    /**
     * Instagram just opened and ReelRein is still asleep (bank-safe mode): put the pause
     * screen's background up now, so Instagram pauses at once. ReelRein fills it in when it
     * wakes a moment later; if it never does, the screen gives up after a few seconds.
     */
    fun showSplash(ctx: android.content.Context) {
        if (current?.get() != null) return
        pendingRoot = View(ctx)
        splash = true
        open(ctx)
        main.removeCallbacks(splashTimeout)
        main.postDelayed(splashTimeout, SPLASH_TIMEOUT_MS)
    }

    /** ReelRein is awake and has taken over the screen. */
    fun splashTaken() {
        splash = false
        main.removeCallbacks(splashTimeout)
    }

    private const val SPLASH_TIMEOUT_MS = 6_000L

    val showing get() = current?.get() != null

    fun close() {
        splashTaken()
        pendingRoot = null
        current?.get()?.close()
        current = null
        resumed = false
    }

    /**
     * Bring Instagram to the front from this screen, like a tap on its icon: same place, no
     * restart. Needed after a cold start: Instagram's first screen hands over to its main one,
     * and Android blocks that while this screen is in front, so closing this screen alone
     * could land on the home screen. False if the screen isn't up or the launch failed.
     */
    fun bringInstagramForward(): Boolean {
        val act = current?.get() ?: return false
        val intent = act.packageManager.getLaunchIntentForPackage(com.naman.reelrein.IgSignatures.PACKAGE) ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)
        val opts = android.app.ActivityOptions.makeCustomAnimation(act, 0, 0).toBundle()
        return runCatching { act.startActivity(intent, opts) }
            .onFailure { com.naman.reelrein.telemetry.Usage.nonFatal("ig_forward", it) }.isSuccess
    }

    /** Open (or bring back to the front) the gate screen with [pendingRoot]. */
    fun open(ctx: android.content.Context) {
        val intent = android.content.Intent(ctx, GateActivity::class.java).addFlags(
            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION or
                android.content.Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
        )
        runCatching { ctx.startActivity(intent) }
            .onFailure { com.naman.reelrein.telemetry.Usage.nonFatal("gate_open", it) }
    }
}


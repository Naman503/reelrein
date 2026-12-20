package com.naman.reelrein

/**
 * Session state lives in the process, not in the service object. In bank-safe mode the
 * accessibility service is switched off and on around Instagram, which creates a new service
 * instance each time; keeping this here means a quick trip out and back stays one session.
 */
object SessionState {
    class Session(var limitMs: Long?) {
        var usedMs = 0L     // Instagram in front
        var reelMs = 0L     // of which on Reels
        var reels = 0
        var timesUpShown = false
        val limited = limitMs != null
        var reported = false // its "session_end" usage count is done
    }

    var session: Session? = null
    var lastLeftAt = 0L

    /**
     * Left for a phone call. While it lasts, and for a short while after it ends (lastLeftAt
     * moves to the call's end), coming back continues the session. "Always pause" (re-lock 0)
     * still pauses. Cleared as soon as another app takes over after the call.
     */
    var leftForCall = false

    /** Back soon enough after leaving that it's still the same session. */
    fun stillSameSession(relockMs: Long): Boolean {
        if (session == null) return false
        val grace = if (leftForCall && relockMs > 0) maxOf(relockMs, CALL_GRACE_MS) else relockMs
        return android.os.SystemClock.elapsedRealtime() - lastLeftAt < grace
    }

    private const val CALL_GRACE_MS = 2 * 60_000L
    var knownReelsId: String? = null

    /** Instagram's Auto scroll was set this session (Instagram forgets it between sessions). */
    var autoScrollDone = false

    /** Auto scroll attempts this session (a failed one gets one more go on a later reel). */
    var autoScrollTries = 0

    /** Session reel count when auto scroll last failed: the retry waits for a new reel. */
    var autoScrollFailedAtReel = -1

    /** The pill was hidden from its panel; it comes back next session. */
    var hudHidden = false
    val counter = ReelCounter()

    // ---------------- surviving a process restart ----------------
    // Android can kill ReelRein mid-session (low memory). Without this, it would come back to a
    // fresh pause screen and a fresh limit: an annoyance, and a way around the limit.

    private var restored = false

    /**
     * Save the session. [inInstagram]: Instagram is in front now, so if the process dies before
     * the next save, count it as left at this moment.
     */
    fun save(ctx: android.content.Context, inInstagram: Boolean) {
        val s = session
        val e = ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit()
        if (s == null) {
            e.clear().apply()
            return
        }
        val wallNow = System.currentTimeMillis()
        val leftWall = if (inInstagram) wallNow
            else wallNow - (android.os.SystemClock.elapsedRealtime() - lastLeftAt).coerceAtLeast(0)
        e.putBoolean("has", true)
            .putLong("limit", s.limitMs ?: -1L)
            .putLong("used", s.usedMs)
            .putLong("reel", s.reelMs)
            .putInt("reels", s.reels)
            .putBoolean("times_up", s.timesUpShown)
            .putBoolean("auto_done", autoScrollDone)
            .putBoolean("hud_hidden", hudHidden)
            .putLong("left_wall", leftWall)
            .apply()
    }

    /** Once per process: bring back a session saved before Android killed it. True if one came back. */
    fun restoreOnce(ctx: android.content.Context): Boolean {
        if (restored) return false
        restored = true
        if (session != null) return false
        val p = ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        if (!p.getBoolean("has", false)) return false
        val ago = System.currentTimeMillis() - p.getLong("left_wall", 0)
        if (ago < 0 || ago > MAX_RESTORE_MS) return false // clock changed, or long gone anyway
        session = Session(p.getLong("limit", -1L).takeIf { it >= 0 }).apply {
            usedMs = p.getLong("used", 0)
            reelMs = p.getLong("reel", 0)
            reels = p.getInt("reels", 0)
            // Died on the time's-up screen: it shows again, the limit still applies.
            timesUpShown = false
        }
        autoScrollDone = p.getBoolean("auto_done", false)
        hudHidden = p.getBoolean("hud_hidden", false)
        lastLeftAt = android.os.SystemClock.elapsedRealtime() - ago
        return true
    }

    private const val PREFS = "session"
    private const val MAX_RESTORE_MS = 60 * 60_000L
}

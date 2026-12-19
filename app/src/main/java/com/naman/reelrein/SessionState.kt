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
}

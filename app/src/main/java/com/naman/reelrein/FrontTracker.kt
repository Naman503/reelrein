package com.naman.reelrein

/**
 * Works out from Android's usage events whether [target] is in front right now.
 *
 * Bank-safe mode used to react only to the moment Instagram opened. If that moment was missed
 * (the watcher was killed, frozen, or the event was written late) Instagram stayed unguarded
 * until it was opened again. Knowing the state means a late look still catches it.
 *
 * Events may be fed more than once and out of order: reads overlap on purpose.
 */
class FrontTracker(private val target: String) {
    private var topPkg: String? = null
    private var topCls: String? = null
    private var topAt = 0L
    private var topPaused = false
    private var newestTargetResume = 0L

    val inFront get() = topPkg == target && !topPaused

    /** @return true if this is a resume of [target] that hadn't been seen before. */
    fun resumed(pkg: String, cls: String?, at: Long): Boolean {
        if (at > topAt || (at == topAt && (pkg != topPkg || cls != topCls))) {
            topPkg = pkg
            topCls = cls
            topAt = at
            topPaused = false
        }
        if (pkg != target || at <= newestTargetResume) return false
        newestTargetResume = at
        return true
    }

    /** Only the screen on top matters: the one underneath pauses late when a new one opens. */
    fun paused(pkg: String, cls: String?, at: Long) {
        if (pkg == topPkg && cls == topCls && at >= topAt) topPaused = true
    }
}

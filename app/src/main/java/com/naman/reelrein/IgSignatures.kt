package com.naman.reelrein

/**
 * Everything that depends on Instagram's (undocumented) UI lives here, so an Instagram
 * update means editing this one file. To re-check after an update, turn on
 * "Debug log" in the app and run:  adb logcat -s ReelRein
 */
object IgSignatures {
    const val PACKAGE = "com.instagram.android"

    /** Resource-id fragments of the full-screen Reels pager (Reels tab, and reels opened from DMs/feed). */
    val REELS_ID_HINTS = listOf("clips_viewer_view_pager", "clips_viewer")

    fun isReelsId(viewId: String?): Boolean =
        viewId != null && REELS_ID_HINTS.any { viewId.contains(it) }

    /**
     * Windows from these packages can appear on top of Instagram (notification shade,
     * system dialogs) without the user leaving Instagram. The keyboard is handled separately.
     */
    val TRANSIENT_PACKAGES = setOf("com.android.systemui", "android")

    /**
     * Windows that show up with the home screen (Google Discover feed, vivo's control centre).
     * While Instagram is parked behind the pause screen, these don't mean you left.
     */
    /**
     * System sheets that slide over Instagram without replacing it: notification shade,
     * control centre, volume, fingerprint, vivo's animations. Not "leaving Instagram".
     */
    val SYSTEM_SHEETS = setOf(
        "com.android.systemui", "com.vivo.systemuiplugin", "com.vivo.upslide", "com.vivo.globalanimation",
        "com.vivo.fingerprintui", "com.vivo.nightpearl", "android",
    )

    /** A phone call took over: coming back afterwards continues the session. */
    val CALL_APPS = setOf(
        "com.android.incallui", "com.google.android.dialer", "com.android.dialer", "com.samsung.android.incallui",
    )

    val LAUNCHER_COMPANIONS = setOf(
        "com.google.android.googlequicksearchbox", "com.google.android.apps.nexuslauncher",
        "com.vivo.upslide", "com.bbk.launcher2", "com.android.launcher3", "com.miui.home", "com.sec.android.app.launcher",
    )

    /**
     * Instagram's speed hint while a finger is held on a reel (no view ID, so matched by text,
     * case-insensitive). Seen on Instagram 450 in English:
     *   "Slide down to lock 2x speed"  -> not locked yet
     *   "Slide down for normal speed"  -> already locked (the same slide would unlock)
     */
    const val HINT_CAN_LOCK = "lock 2x"
    const val HINT_LOCKED = "for normal speed"

    /** Toast Instagram shows once the slide has locked 2x ("Locked at 2x speed"). */
    const val TOAST_LOCKED = "Locked at 2x"

    /** Menu items on the way to Instagram's Auto scroll switch: More (⋯) -> Playback -> Auto scroll. */
    const val MENU_PLAYBACK = "Playback"
    const val MENU_AUTO_SCROLL = "Auto scroll"

    /** Labels that only show while the reel's More menu (or its Playback page) is open. */
    val MENU_MARKERS = listOf(MENU_PLAYBACK, MENU_AUTO_SCROLL, "Remix and sequence", "About this reel", "Closed Captions")

    /**
     * Any Instagram sheet, menu or dialog over the reel: its drag handle ("Dismiss"), the More
     * menu, the report flow. ReelRein never presses while one is open: a held press would land
     * on a menu item instead of the video.
     */
    // Not "Not interested" / "Interested": Instagram also shows those as a small inline
    // feedback bar under ordinary reels, which isn't a sheet (the real menu has "Report" too).
    val SHEET_MARKERS = MENU_MARKERS + listOf("Dismiss", "Report", "Why you're seeing this post", "Copy link")

    /** Exact labels and call-to-action buttons on ad reels. ReelRein never presses on these. */
    val AD_LABELS = listOf(
        "Ad", "Sponsored",
        "Install now", "Install", "Learn more", "Shop now", "Sign up", "Book now", "Order now",
        "Watch more", "Get offer", "Download", "Apply now", "Contact us", "Subscribe", "Get quote",
    )

    /**
     * Where the held press goes, as a fraction of the screen. Instagram plays 2x while you hold
     * the left or right edge; the right edge, above the like/comment column, is the default.
     * Both are adjustable in the app in case they land on a button.
     */
    const val DEFAULT_HOLD_X = 0.90f
    const val DEFAULT_HOLD_Y = 0.35f
}

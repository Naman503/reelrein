package com.naman.reelrein

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrontTrackerTest {
    private val ig = "ig"
    private val t = FrontTracker(ig)

    @Test fun openIsSeenOnceEvenWhenReadTwice() {
        assertTrue(t.resumed(ig, "Main", 100))
        assertFalse(t.resumed(ig, "Main", 100))
        assertTrue(t.inFront)
    }

    @Test fun replayedPauseAndResumeKeepTheState() {
        t.resumed(ig, "Main", 100); t.paused(ig, "Main", 150); t.resumed(ig, "Main", 200)
        t.resumed(ig, "Main", 100); t.paused(ig, "Main", 150); t.resumed(ig, "Main", 200)
        assertTrue(t.inFront)
    }

    @Test fun leavingForAnotherApp() {
        t.resumed(ig, "Main", 100); t.paused(ig, "Main", 200); t.resumed("home", "L", 201)
        assertFalse(t.inFront)
        t.resumed(ig, "Main", 100) // read again
        assertFalse(t.inFront)
    }

    @Test fun innerScreenChangeStaysInFront() {
        t.resumed(ig, "Main", 100); t.resumed(ig, "Modal", 200); t.paused(ig, "Main", 201)
        assertTrue(t.inFront)
    }

    @Test fun lockedScreenIsNotInFront() {
        t.resumed(ig, "Main", 100); t.paused(ig, "Main", 200)
        assertFalse(t.inFront)
    }

    @Test fun lateOpenEventIsStillAnOpen() {
        t.resumed("home", "L", 100)
        assertTrue(t.resumed(ig, "Main", 150))
        assertTrue(t.inFront)
    }

    @Test fun pauseScreenOnTop() {
        t.resumed(ig, "Main", 100); t.paused(ig, "Main", 110); t.resumed("reelrein", "Gate", 111)
        assertFalse(t.inFront)
    }
}

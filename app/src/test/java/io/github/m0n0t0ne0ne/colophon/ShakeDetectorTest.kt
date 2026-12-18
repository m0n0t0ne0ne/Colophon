package io.github.m0n0t0ne0ne.colophon

import io.github.m0n0t0ne0ne.colophon.playback.ShakeDetector
import io.github.m0n0t0ne0ne.colophon.playback.ShakeStrength
import io.github.m0n0t0ne0ne.colophon.playback.ShakeTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ShakeDetectorTest {
    private var strength = ShakeStrength.Medium
    private var shakes = 0
    private val detector = ShakeDetector({ strength }) { shakes++ }

    @Test fun eachStrengthNeedsMoreThanItsForce() {
        ShakeStrength.entries.forEachIndexed { i, s ->
            strength = s
            shakes = 0
            detector.onForce(s.g - 0.1f, i * 10_000L)
            assertEquals(s.label, 0, shakes)
            detector.onForce(s.g + 0.1f, i * 10_000L + 100)
            assertEquals(s.label, 1, shakes)
        }
    }

    @Test fun oneShakeFiresOnce() {
        listOf(0L, 100L, 900L).forEach { detector.onForce(5f, it) }
        assertEquals(1, shakes)
        detector.onForce(5f, 1001L)
        assertEquals(2, shakes)
    }

    @Test fun strengthChangeAppliesToARunningDetector() {
        strength = ShakeStrength.Hard
        detector.onForce(3f, 0)
        strength = ShakeStrength.Light
        detector.onForce(3f, 100)
        assertEquals(1, shakes)
    }

    @Test fun testReportsWeakMovementButNotTheTailOfAShake() {
        assertEquals(null, ShakeTest().next(1.1f, settling = false).counted)
        assertEquals(false, ShakeTest().next(2f, settling = false).counted)
        assertEquals(true, ShakeTest(4f, true).next(2f, settling = true).counted)
    }
}

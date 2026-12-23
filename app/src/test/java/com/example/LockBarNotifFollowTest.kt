package com.example

import com.example.hook.LockBarNotifFollowCalculator
import com.example.hook.LockBarNotifFollowCalculator.BarFollowInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockBarNotifFollowTest {

    private val density = 3f // 1dp = 3px; 14dp gap = 42px; shelf = 108px

    private fun baseInput(
        clockTop: Float = 200f,
        clockBottom: Float = 360f,
        rows: List<Float> = listOf(240f, 240f, 240f, 240f),
        nativeMax: Int = 4,
        previouslyIconOnly: Boolean = false,
        active: Boolean = true,
    ) = BarFollowInput(
        active = active,
        clockBlockTopOnScreen = clockTop,
        clockBlockBottomOnScreen = clockBottom,
        nativeNotifTopOnScreen = 420f,
        bottomLimitOnScreen = 2000f,
        minSafeTopOnScreen = 180f,
        nsslTopOnScreen = 0f,
        rowHeightsPx = rows,
        gapPx = 24f,
        shelfHeightPx = 108f,
        density = density,
        nativeMaxCards = nativeMax,
        previouslyIconOnly = previouslyIconOnly,
    )

    @Test
    fun clockAtDefaultTopDoesNotShiftOrCollapse() {
        val plan = LockBarNotifFollowCalculator.compute(baseInput(clockBottom = 360f))
        assertTrue(plan.active)
        assertFalse(plan.iconOnly)
        assertEquals(0f, plan.shiftY, 0.01f)
        assertEquals(4, plan.targetMaxCards)
    }

    @Test
    fun draggingClockDownShiftsNotificationsAndReducesVisibleBarsBeforeBottom() {
        // Clock dragged down so desiredTop = 1000 + 42 = 1042px; available = 2000 - 1042 = 958px
        // 3 rows + 3*24 + 108 = 720 + 72 + 108 = 900 <= 958 -> fits 3 bars + overflow shelf
        val planMid = LockBarNotifFollowCalculator.compute(baseInput(clockTop = 840f, clockBottom = 1000f))
        assertFalse(planMid.iconOnly)
        assertEquals(1042f - 420f, planMid.shiftY, 0.01f)
        assertEquals(3, planMid.targetMaxCards)
        assertEquals(1042f, planMid.desiredNotifTopInNssl, 0.01f)

        // Drag further so desiredTop = 1480 + 42 = 1522px; available = 478px
        // 1 row (240) + gap (24) + shelf (108) = 372 <= 478, 2 rows + shelf = 636 > 478 -> 1 bar + shelf
        val planLow = LockBarNotifFollowCalculator.compute(baseInput(clockTop = 1320f, clockBottom = 1480f))
        assertFalse(planLow.iconOnly)
        assertEquals(1522f - 420f, planLow.shiftY, 0.01f)
        assertEquals(1, planLow.targetMaxCards)
    }

    @Test
    fun draggingClockTooLowSwitchesToIconOnlyBelowClock() {
        // desiredTop = 1600 + 42 = 1642px; available = 358px < 240 + 24 + 108 (372px)
        val plan = LockBarNotifFollowCalculator.compute(baseInput(clockTop = 1440f, clockBottom = 1600f))
        assertTrue(plan.iconOnly)
        assertEquals(0, plan.targetMaxCards)
        // Fits cleanly below clock: 1642 + 108 = 1750 <= 2000
        assertEquals(1642f, plan.targetShelfTopInNssl, 0.01f)
    }

    @Test
    fun draggingClockToVeryBottomSwitchesToIconOnlyAtBottomWithoutFlippingAboveClock() {
        // Clock dragged all the way to bottomLimit (2000px) -> 2000 + 42 + 108 > 2000
        val plan = LockBarNotifFollowCalculator.compute(baseInput(clockTop = 1840f, clockBottom = 2000f))
        assertTrue(plan.iconOnly)
        assertEquals(0, plan.targetMaxCards)
        // Stays at bottom (2000 - 108 = 1892px), never pushed above clock (1840px)
        assertEquals(1892f, plan.targetShelfTopInNssl, 0.01f)
    }

    @Test
    fun draggingClockBackUpRestoresBarNotificationsWithHysteresis() {
        // Hysteresis = 18dp * 3 = 54px; minBarSpace = 372px -> exit threshold = 426px
        // At available = 400px (desiredTop = 1600): stays iconOnly when previouslyIconOnly = true
        val stillIcon = LockBarNotifFollowCalculator.compute(
            baseInput(clockTop = 1398f, clockBottom = 1558f, previouslyIconOnly = true),
        )
        assertTrue(stillIcon.iconOnly)

        // Drag up further -> available = 480px (desiredTop = 1520, clockBottom = 1478) >= 426px -> restores bar mode
        val restoredBar = LockBarNotifFollowCalculator.compute(
            baseInput(clockTop = 1318f, clockBottom = 1478f, previouslyIconOnly = true),
        )
        assertFalse(restoredBar.iconOnly)
        assertEquals(1, restoredBar.targetMaxCards)

        // Drag all the way back to top -> returns to native position with zero shift
        val backToTop = LockBarNotifFollowCalculator.compute(
            baseInput(clockTop = 200f, clockBottom = 360f, previouslyIconOnly = false),
        )
        assertFalse(backToTop.iconOnly)
        assertEquals(0f, backToTop.shiftY, 0.01f)
        assertEquals(4, backToTop.targetMaxCards)
    }

    @Test
    fun singleNotificationDoesNotRequireOverflowShelfSpace() {
        // 1 notification (height 240px): fits down to available = 240px (desiredTop = 1760)
        val fitsBar = LockBarNotifFollowCalculator.compute(
            baseInput(clockBottom = 1700f, rows = listOf(240f), nativeMax = 3),
        )
        assertFalse(fitsBar.iconOnly)
        assertEquals(1, fitsBar.targetMaxCards)

        // Push slightly lower: available = 200px < 240px -> switches to iconOnly
        val tooLow = LockBarNotifFollowCalculator.compute(
            baseInput(clockBottom = 1758f, rows = listOf(240f), nativeMax = 3),
        )
        assertTrue(tooLow.iconOnly)
        assertEquals(0, tooLow.targetMaxCards)
    }

    @Test
    fun inactiveStateRestoresNativeMaxAndZeroShift() {
        val plan = LockBarNotifFollowCalculator.compute(
            baseInput(clockTop = 1800f, clockBottom = 1960f, active = false),
        )
        assertFalse(plan.active)
        assertFalse(plan.iconOnly)
        assertEquals(0f, plan.shiftY, 0.01f)
        assertEquals(4, plan.targetMaxCards)
    }
}

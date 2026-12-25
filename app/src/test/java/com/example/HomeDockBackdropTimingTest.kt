package com.example

import com.example.hook.HomeDockBackdropController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeDockBackdropTimingTest {

    @Test
    fun blockedStateAlpha_holdsDuringDelayThenFadesSmoothlyToZero() {
        val delay = HomeDockBackdropController.BLOCKED_FADE_DELAY_MS
        val duration = HomeDockBackdropController.BLOCKED_FADE_DURATION_MS

        assertEquals(1f, HomeDockBackdropController.computeBlockedStateAlpha(0L), 0.0001f)
        assertEquals(1f, HomeDockBackdropController.computeBlockedStateAlpha(delay), 0.0001f)

        val quarter = HomeDockBackdropController.computeBlockedStateAlpha(delay + duration / 4L)
        val half = HomeDockBackdropController.computeBlockedStateAlpha(delay + duration / 2L)
        val end = HomeDockBackdropController.computeBlockedStateAlpha(delay + duration)
        val after = HomeDockBackdropController.computeBlockedStateAlpha(delay + duration + 100L)

        assertTrue("Expected smooth decrease at quarter fade: $quarter", quarter in 0.4f..0.99f)
        assertTrue("Expected smooth decrease at half fade: $half", half in 0.1f..quarter)
        assertEquals(0f, end, 0.0001f)
        assertEquals(0f, after, 0.0001f)
    }

    @Test
    fun blockedHoneyStateName_blocksOverlaysButAllowsHomeAndPopupFolder() {
        assertTrue(HomeDockBackdropController.isBlockedHoneyStateName("com.honeyspace.sdk.AppScreen\$Normal"))
        assertTrue(HomeDockBackdropController.isBlockedHoneyStateName("com.honeyspace.sdk.HomeScreen\$Folder"))
        assertTrue(HomeDockBackdropController.isBlockedHoneyStateName("com.honeyspace.sdk.FinderScreen\$Normal"))
        assertTrue(HomeDockBackdropController.isBlockedHoneyStateName("com.honeyspace.sdk.RecentsScreen"))
        assertTrue(HomeDockBackdropController.isBlockedHoneyStateName("com.honeyspace.sdk.Overview"))

        assertFalse(HomeDockBackdropController.isBlockedHoneyStateName("com.honeyspace.sdk.HomeScreen\$Normal"))
        assertFalse(HomeDockBackdropController.isBlockedHoneyStateName("com.honeyspace.sdk.HomeScreen\$PopupFolderMode"))
    }
}

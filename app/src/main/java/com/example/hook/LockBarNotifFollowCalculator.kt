package com.example.hook

import kotlin.math.max
import kotlin.math.min

/**
 * Pure geometry and threshold calculator for Lock Screen bar notification positioning when
 * Stack notifications are disabled (`lockNotifStackEnabled == false`) and custom clock
 * positioning is active (`clockPosEnabled || isEditing`).
 *
 * Keeps notifications cleanly below the clock + widgets, limits visible bar count so they
 * never collide with the bottom area / owner info, automatically collapses to icon-only mode
 * when space drops below one bar (+ overflow shelf if >1 notification), and restores bar mode
 * with hysteresis when the clock is dragged back up.
 */
internal object LockBarNotifFollowCalculator {

    const val CLOCK_TO_NOTIF_GAP_DP = 14f
    const val MIN_CARD_HEIGHT_DP = 64f
    const val DEFAULT_SHELF_HEIGHT_DP = 36f
    const val HYSTERESIS_DP = 18f

    data class BarFollowInput(
        val active: Boolean,
        val clockBlockTopOnScreen: Float,
        val clockBlockBottomOnScreen: Float,
        val nativeNotifTopOnScreen: Float,
        val bottomLimitOnScreen: Float,
        val minSafeTopOnScreen: Float,
        val nsslTopOnScreen: Float,
        val rowHeightsPx: List<Float>,
        val gapPx: Float,
        val shelfHeightPx: Float,
        val density: Float,
        val nativeMaxCards: Int,
        val previouslyIconOnly: Boolean,
    )

    data class BarFollowPlan(
        val active: Boolean,
        val iconOnly: Boolean,
        val targetMaxCards: Int,
        val shiftY: Float,
        val desiredNotifTopInNssl: Float,
        val targetShelfTopInNssl: Float,
    )

    fun compute(input: BarFollowInput): BarFollowPlan {
        if (!input.active || input.rowHeightsPx.isEmpty() || input.nativeMaxCards <= 0) {
            return BarFollowPlan(
                active = false,
                iconOnly = false,
                targetMaxCards = input.nativeMaxCards,
                shiftY = 0f,
                desiredNotifTopInNssl = input.nativeNotifTopOnScreen - input.nsslTopOnScreen,
                targetShelfTopInNssl = input.nativeNotifTopOnScreen - input.nsslTopOnScreen,
            )
        }

        val density = input.density.coerceAtLeast(1f)
        val gapFromClock = CLOCK_TO_NOTIF_GAP_DP * density
        val minCardH = MIN_CARD_HEIGHT_DP * density
        val gapPx = input.gapPx.coerceAtLeast(0f)
        val shelfH = input.shelfHeightPx.coerceAtLeast(DEFAULT_SHELF_HEIGHT_DP * density)
        val hysteresisPx = HYSTERESIS_DP * density

        val desiredTopScreen = max(
            input.nativeNotifTopOnScreen,
            input.clockBlockBottomOnScreen + gapFromClock,
        )
        val shiftY = (desiredTopScreen - input.nativeNotifTopOnScreen).coerceAtLeast(0f)
        val availableHeight = input.bottomLimitOnScreen - desiredTopScreen

        val cappedCount = min(input.rowHeightsPx.size, input.nativeMaxCards)
        val firstRowH = max(input.rowHeightsPx[0], minCardH)
        val needsShelfForSingleBar = input.rowHeightsPx.size > 1
        val minBarSpace = if (needsShelfForSingleBar) {
            firstRowH + gapPx + shelfH
        } else {
            firstRowH
        }

        val switchThreshold = if (input.previouslyIconOnly) {
            minBarSpace + hysteresisPx
        } else {
            minBarSpace
        }

        val iconOnly = availableHeight < switchThreshold

        val targetMaxCards = if (iconOnly) {
            0
        } else {
            computeFittingCardCount(
                rowHeightsPx = input.rowHeightsPx,
                cappedCount = cappedCount,
                availableHeight = availableHeight,
                gapPx = gapPx,
                shelfH = shelfH,
                minCardH = minCardH,
            )
        }

        val desiredNotifTopInNssl = desiredTopScreen - input.nsslTopOnScreen
        val targetShelfTopInNssl = if (iconOnly) {
            val maxShelfTopScreen = max(input.minSafeTopOnScreen, input.bottomLimitOnScreen - shelfH)
            val shelfTopScreen = min(desiredTopScreen, maxShelfTopScreen)
            shelfTopScreen - input.nsslTopOnScreen
        } else {
            desiredNotifTopInNssl
        }

        return BarFollowPlan(
            active = true,
            iconOnly = iconOnly,
            targetMaxCards = targetMaxCards,
            shiftY = shiftY,
            desiredNotifTopInNssl = desiredNotifTopInNssl,
            targetShelfTopInNssl = targetShelfTopInNssl,
        )
    }

    private fun computeFittingCardCount(
        rowHeightsPx: List<Float>,
        cappedCount: Int,
        availableHeight: Float,
        gapPx: Float,
        shelfH: Float,
        minCardH: Float,
    ): Int {
        // Check if all native-allowed rows fit cleanly without needing an overflow shelf.
        if (rowHeightsPx.size <= cappedCount) {
            var allHeight = 0f
            for (i in 0 until rowHeightsPx.size) {
                if (i > 0) allHeight += gapPx
                allHeight += max(rowHeightsPx[i], minCardH)
            }
            if (allHeight <= availableHeight) {
                return cappedCount
            }
        }

        // Otherwise reserve room for the overflow NotificationShelf below k visible bar cards.
        val maxWithShelf = min(cappedCount, rowHeightsPx.size - 1).coerceAtLeast(1)
        for (k in maxWithShelf downTo 1) {
            var total = 0f
            for (i in 0 until k) {
                total += max(rowHeightsPx[i], minCardH) + gapPx
            }
            total += shelfH
            if (total <= availableHeight) {
                return k
            }
        }
        return 1
    }
}

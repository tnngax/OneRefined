package com.example.hook

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Coordinates Lock Screen bar ("Chi tiết") notifications when Stack mode is disabled
 * (`lockNotifStackEnabled == false`) and custom clock positioning is enabled or being edited.
 *
 * - Moves bar notifications down smoothly below the repositioned clock (+ widgets).
 * - Updates both ViewState (in `NotificationShelf.updateState`) and live Views so SystemUI's
 *   `StackStateAnimator` never animates `NotificationShelf` back to its original top position.
 * - Automatically switches to icon-only mode (`NotificationShelf` with `maxDisplayedNotifications = 0`)
 *   when remaining space drops below one bar (+ overflow shelf if multiple notifications exist),
 *   and restores bar mode cleanly when dragged back up, reset, cancelled, or expanding the shade.
 */
internal class LockBarNotifFollowController {

    var readClockBlockGeometry: (() -> LockClockPositionController.ClockBlockGeometry?)? = null

    data class ViewStateAccess(
        val inShelf: Field?,
        val hidden: Field?,
        val alpha: Field?,
        val yTranslation: Field?,
        val tagAnimatorTranslationY: Int = 0,
    )

    private val nativeRowTranslationY = WeakHashMap<View, Float>()
    private val shiftedRows = WeakHashMap<View, Float>()
    private val savedRowAlphas = WeakHashMap<View, Float>()
    private var nativeShelfTranslationY: Float? = null
    private var shiftedShelfRef: WeakReference<View>? = null
    private var savedShelfAlpha: Float? = null
    private var lastAppliedPlan: LockBarNotifFollowCalculator.BarFollowPlan? = null

    private val nsslScreenLoc = IntArray(2)

    private var lastNativeMaxKeyguardNotifications: Int = DEFAULT_MAX_NOTIFS
    private var savedRawMaxBeforeOverride: Int? = null
    private var overriddenMaxDisplayed: Int? = null
    private var lastKnownNativeNotifTopInNssl: Float = Float.NaN
    private var isCurrentlyIconOnly: Boolean = false
    private var inInternalMaxWrite: Boolean = false
    private var pendingChildrenUpdate: Boolean = false

    private var cachedNativeIconOnlyAtMs: Long = 0L
    private var cachedNativeIconOnly: Boolean = false

    fun isInternalWrite(): Boolean = inInternalMaxWrite

    fun isIconOnlyActive(): Boolean = isCurrentlyIconOnly

    fun shouldHandleBarFollow(
        stackEnabled: Boolean,
        nssl: ViewGroup?,
    ): Boolean {
        if (stackEnabled) return false
        val geo = readClockBlockGeometry?.invoke() ?: return false
        if (!geo.active) return false
        val ctx = nssl?.context
        if (ctx != null && isNativelyIconOnlyOrHidden(ctx)) {
            return false
        }
        return true
    }

    fun recordNativeMax(rawValue: Int) {
        if (inInternalMaxWrite) return
        if (rawValue > 0 && rawValue < UNLIMITED_CAP) {
            lastNativeMaxKeyguardNotifications = rawValue
        } else if (rawValue == -1 || rawValue >= UNLIMITED_CAP) {
            lastNativeMaxKeyguardNotifications = UNLIMITED_CAP
        }
    }

    fun clampMaxForHook(
        rawValue: Int,
        fallbackResult: Int,
    ): Int {
        if (inInternalMaxWrite) return fallbackResult
        val target = overriddenMaxDisplayed ?: return fallbackResult
        if (rawValue < 0) return target
        return min(rawValue, target)
    }

    fun onShelfUpdateStateAfter(
        shelf: View,
        host: ViewGroup?,
        stackScrollState: Any?,
        stackEnabled: Boolean,
        keyguardActive: Boolean,
        ownScrollY: Int,
        rowClass: Class<*>?,
        topPaddingPx: Int,
        gapPx: Float,
        maxDisplayedField: Field?,
        ambientStateObj: Any?,
        ambientMaxAllowedField: Field?,
        readRowHeight: (View) -> Float,
        isRowExcluded: (View) -> Boolean,
        readViewStateInShelf: (View) -> Boolean,
        readViewStateAccess: (Any) -> ViewStateAccess?,
    ) {
        if (host == null || !keyguardActive || ownScrollY > 2 || !shouldHandleBarFollow(stackEnabled, host)) {
            return
        }
        val geo = readClockBlockGeometry?.invoke() ?: return
        val rows = collectActiveRows(
            nssl = host,
            rowClass = rowClass,
            shelf = shelf,
            isRowExcluded = isRowExcluded,
            readRowHeight = readRowHeight,
            readViewStateInShelf = readViewStateInShelf,
        )
        if (rows.isEmpty()) return

        val prevPlan = lastAppliedPlan
        // Capture SystemUI's fresh StackScrollAlgorithm ViewState positions BEFORE we shift them.
        var minNativeVsTop = Float.MAX_VALUE
        for (row in rows) {
            val rowVs = resolvePrimaryViewState(row, stackScrollState) ?: continue
            val vsf = readViewStateAccess(rowVs) ?: continue
            val yTrans = runCatching { vsf.yTranslation?.getFloat(rowVs) }.getOrNull() ?: continue
            val looksAlreadyShifted = prevPlan != null && (
                (prevPlan.iconOnly && abs(yTrans - (prevPlan.targetShelfTopInNssl - row.top.toFloat())) < 2f) ||
                    (!prevPlan.iconOnly && prevPlan.shiftY > 0.5f &&
                        nativeRowTranslationY[row]?.let { abs(yTrans - (it + prevPlan.shiftY)) < 2f } == true)
                )
            if (!looksAlreadyShifted) {
                nativeRowTranslationY[row] = yTrans - row.top.toFloat()
            }
            val inShelf = runCatching { vsf.inShelf?.getBoolean(rowVs) == true }.getOrDefault(false)
            if (!inShelf && yTrans < minNativeVsTop) {
                minNativeVsTop = yTrans
            }
        }
        if (minNativeVsTop != Float.MAX_VALUE) {
            lastKnownNativeNotifTopInNssl = minNativeVsTop
        } else if (lastKnownNativeNotifTopInNssl.isNaN() && topPaddingPx > 0) {
            lastKnownNativeNotifTopInNssl = topPaddingPx.toFloat()
        }

        val shelfStates = resolveAllViewStates(shelf, stackScrollState)
        val primaryShelfVs = shelfStates.firstOrNull()
        val primaryShelfVsf = primaryShelfVs?.let(readViewStateAccess)
        val nativeShelfVsY = if (primaryShelfVs != null && primaryShelfVsf != null) {
            runCatching { primaryShelfVsf.yTranslation?.getFloat(primaryShelfVs) }.getOrNull()
        } else {
            null
        }
        if (nativeShelfVsY != null) {
            val looksAlreadyShifted = prevPlan != null && (
                (prevPlan.iconOnly && abs(nativeShelfVsY - (prevPlan.targetShelfTopInNssl - shelf.top.toFloat())) < 2f) ||
                    (!prevPlan.iconOnly && prevPlan.shiftY > 0.5f &&
                        nativeShelfTranslationY?.let { abs(nativeShelfVsY - (it + prevPlan.shiftY)) < 2f } == true)
                )
            if (!looksAlreadyShifted) {
                nativeShelfTranslationY = nativeShelfVsY - shelf.top.toFloat()
            }
        }

        val plan = computeCurrentPlan(
            nssl = host,
            geo = geo,
            rows = rows,
            shelf = shelf,
            topPaddingPx = topPaddingPx,
            gapPx = gapPx,
            readRowHeight = readRowHeight,
        )
        lastAppliedPlan = plan
        isCurrentlyIconOnly = plan.iconOnly

        // Ensure ViewStates themselves carry our target positions so StackStateAnimator never
        // animates NotificationShelf back up to topPadding.
        if (plan.iconOnly) {
            val targetShelfTransY = plan.targetShelfTopInNssl - shelf.top.toFloat()
            for (svs in shelfStates) {
                val svsf = readViewStateAccess(svs) ?: continue
                runCatching { svsf.hidden?.setBoolean(svs, false) }
                runCatching { svsf.alpha?.setFloat(svs, 1f) }
                runCatching { svsf.yTranslation?.setFloat(svs, targetShelfTransY) }
            }
            cancelViewYAnimators(shelf, primaryShelfVsf?.tagAnimatorTranslationY ?: 0)
            if (shelf.visibility == View.INVISIBLE) {
                shelf.visibility = View.VISIBLE
            }
            if (abs(shelf.translationY - targetShelfTransY) > 0.25f) {
                shelf.translationY = targetShelfTransY
            }
            for (row in rows) {
                val targetRowTransY = plan.targetShelfTopInNssl - row.top.toFloat()
                val rowStates = resolveAllViewStates(row, stackScrollState)
                for (rvs in rowStates) {
                    val vsf = readViewStateAccess(rvs) ?: continue
                    runCatching { vsf.inShelf?.setBoolean(rvs, true) }
                    runCatching { vsf.hidden?.setBoolean(rvs, true) }
                    runCatching { vsf.alpha?.setFloat(rvs, 0f) }
                    runCatching { vsf.yTranslation?.setFloat(rvs, targetRowTransY) }
                }
            }
        } else if (plan.shiftY > 0.5f) {
            for (index in rows.indices) {
                val row = rows[index]
                val rowStates = resolveAllViewStates(row, stackScrollState)
                val primaryRowVs = rowStates.firstOrNull() ?: continue
                val primaryRowVsf = readViewStateAccess(primaryRowVs) ?: continue
                val baseY = nativeRowTranslationY[row]?.let { it + row.top.toFloat() }
                    ?: runCatching { primaryRowVsf.yTranslation?.getFloat(primaryRowVs) }.getOrNull()
                    ?: continue
                for (rvs in rowStates) {
                    val vsf = readViewStateAccess(rvs) ?: continue
                    runCatching { vsf.yTranslation?.setFloat(rvs, baseY + plan.shiftY) }
                    if (index >= plan.targetMaxCards) {
                        runCatching { vsf.inShelf?.setBoolean(rvs, true) }
                        runCatching { vsf.hidden?.setBoolean(rvs, true) }
                        runCatching { vsf.alpha?.setFloat(rvs, 0f) }
                    }
                }
            }
            val baseShelfTransY = nativeShelfTranslationY
            if (baseShelfTransY != null) {
                for (svs in shelfStates) {
                    val svsf = readViewStateAccess(svs) ?: continue
                    runCatching { svsf.yTranslation?.setFloat(svs, baseShelfTransY + plan.shiftY) }
                }
            }
        }

        syncTargetMaxIfNeeded(
            nssl = host,
            plan = plan,
            rowCount = rows.size,
            maxDisplayedField = maxDisplayedField,
            ambientStateObj = ambientStateObj,
            ambientMaxAllowedField = ambientMaxAllowedField,
            deferLayout = true,
        )
    }

    fun onShelfUpdateAppearanceAfter(
        shelf: View,
        host: ViewGroup?,
        rowClass: Class<*>?,
        isRowExcluded: (View) -> Boolean,
        readRowHeight: (View) -> Float,
        readViewStateInShelf: (View) -> Boolean,
    ) {
        if (!isCurrentlyIconOnly || host == null) return
        val rows = collectActiveRows(
            nssl = host,
            rowClass = rowClass,
            shelf = shelf,
            isRowExcluded = isRowExcluded,
            readRowHeight = readRowHeight,
            readViewStateInShelf = readViewStateInShelf,
        )
        if (rows.isEmpty()) return
        if (shelf.visibility == View.INVISIBLE) {
            shelf.visibility = View.VISIBLE
        }
        if (shelf.alpha < 0.99f) {
            if (savedShelfAlpha == null) savedShelfAlpha = shelf.alpha
            shelf.alpha = 1f
        }
        val plan = lastAppliedPlan
        if (plan != null && plan.iconOnly) {
            val targetShelfTransY = plan.targetShelfTopInNssl - shelf.top.toFloat()
            if (abs(shelf.translationY - targetShelfTransY) > 0.25f) {
                shelf.translationY = targetShelfTransY
            }
        }
        runCatching {
            XposedHelpers.callMethod(shelf, "setHasItemsInStableState", true)
        }
    }

    fun captureNativeStateIfIdle(
        nssl: ViewGroup,
        stackEnabled: Boolean,
        rowClass: Class<*>?,
        shelf: View?,
        topPaddingPx: Int,
        isRowExcluded: (View) -> Boolean,
    ) {
        // When bar-follow isn't actively shifting views, record untouched native positions.
        if (stackEnabled || !shouldHandleBarFollow(stackEnabled, nssl) ||
            (lastAppliedPlan?.shiftY ?: 0f) <= 0.5f && !isCurrentlyIconOnly
        ) {
            if (rowClass != null) {
                var minNativeTop = Float.MAX_VALUE
                for (i in 0 until nssl.childCount) {
                    val child = nssl.getChildAt(i) ?: continue
                    if (child === shelf || !rowClass.isInstance(child)) continue
                    nativeRowTranslationY[child] = child.translationY
                    if (child.visibility == View.VISIBLE && child.height > 0 && !isRowExcluded(child)) {
                        val rowTop = child.top.toFloat() + child.translationY
                        if (rowTop < minNativeTop) {
                            minNativeTop = rowTop
                        }
                    }
                }
                if (!isCurrentlyIconOnly && minNativeTop != Float.MAX_VALUE) {
                    lastKnownNativeNotifTopInNssl = minNativeTop
                } else if (lastKnownNativeNotifTopInNssl.isNaN() && topPaddingPx > 0) {
                    lastKnownNativeNotifTopInNssl = topPaddingPx.toFloat()
                }
            }
            if (shelf != null) {
                nativeShelfTranslationY = shelf.translationY
            }
        }
    }

    fun applyOrRestore(
        nssl: ViewGroup,
        stackEnabled: Boolean,
        keyguardActive: Boolean,
        ownScrollY: Int,
        rowClass: Class<*>?,
        shelf: View?,
        topPaddingPx: Int,
        gapPx: Float,
        maxDisplayedField: Field?,
        ambientStateObj: Any?,
        ambientMaxAllowedField: Field?,
        readRowHeight: (View) -> Float,
        isRowExcluded: (View) -> Boolean,
        readViewStateInShelf: (View) -> Boolean,
        readViewStateAccess: (Any) -> ViewStateAccess?,
        inDraw: Boolean,
    ) {
        if (!keyguardActive || ownScrollY > 2 || !shouldHandleBarFollow(stackEnabled, nssl)) {
            restoreAll(
                nssl = nssl,
                shelf = shelf,
                maxDisplayedField = maxDisplayedField,
                ambientStateObj = ambientStateObj,
                ambientMaxAllowedField = ambientMaxAllowedField,
                deferLayout = inDraw,
            )
            return
        }

        val geo = readClockBlockGeometry?.invoke() ?: return
        val rows = collectActiveRows(
            nssl = nssl,
            rowClass = rowClass,
            shelf = shelf,
            isRowExcluded = isRowExcluded,
            readRowHeight = readRowHeight,
            readViewStateInShelf = readViewStateInShelf,
        )
        if (rows.isEmpty()) {
            isCurrentlyIconOnly = false
            lastAppliedPlan = null
            restoreRowTranslations()
            restoreRowAlphas()
            restoreShelfTransform(shelf)
            restoreMaxDisplayedIfNeeded(
                nssl = nssl,
                maxDisplayedField = maxDisplayedField,
                ambientStateObj = ambientStateObj,
                ambientMaxAllowedField = ambientMaxAllowedField,
                deferLayout = inDraw,
            )
            return
        }

        val plan = computeCurrentPlan(
            nssl = nssl,
            geo = geo,
            rows = rows,
            shelf = shelf,
            topPaddingPx = topPaddingPx,
            gapPx = gapPx,
            readRowHeight = readRowHeight,
        )
        lastAppliedPlan = plan
        isCurrentlyIconOnly = plan.iconOnly

        syncTargetMaxIfNeeded(
            nssl = nssl,
            plan = plan,
            rowCount = rows.size,
            maxDisplayedField = maxDisplayedField,
            ambientStateObj = ambientStateObj,
            ambientMaxAllowedField = ambientMaxAllowedField,
            deferLayout = inDraw,
        )

        if (plan.iconOnly) {
            applyIconOnlyVisuals(
                rows = rows,
                shelf = shelf,
                targetShelfTopInNssl = plan.targetShelfTopInNssl,
                readViewStateAccess = readViewStateAccess,
            )
        } else {
            applyBarFollowVisuals(
                rows = rows,
                shelf = shelf,
                targetMaxCards = plan.targetMaxCards,
                shiftY = plan.shiftY,
                readViewStateAccess = readViewStateAccess,
            )
        }
    }

    private fun computeCurrentPlan(
        nssl: ViewGroup,
        geo: LockClockPositionController.ClockBlockGeometry,
        rows: List<View>,
        shelf: View?,
        topPaddingPx: Int,
        gapPx: Float,
        readRowHeight: (View) -> Float,
    ): LockBarNotifFollowCalculator.BarFollowPlan {
        nssl.getLocationOnScreen(nsslScreenLoc)
        val nsslTopOnScreen = nsslScreenLoc[1].toFloat()

        val nativeTopInNssl = when {
            !lastKnownNativeNotifTopInNssl.isNaN() -> lastKnownNativeNotifTopInNssl
            topPaddingPx > 0 -> topPaddingPx.toFloat()
            else -> {
                val r0 = rows[0]
                r0.top.toFloat() + (nativeRowTranslationY[r0] ?: r0.translationY)
            }
        }
        val nativeTopOnScreen = nsslTopOnScreen + nativeTopInNssl

        val density = nssl.resources.displayMetrics.density
        val shelfHeightPx = shelf?.height?.takeIf { it > 0 }?.toFloat()
            ?: (LockBarNotifFollowCalculator.DEFAULT_SHELF_HEIGHT_DP * density)
        val rowHeights = rows.map { max(readRowHeight(it), 0f) }

        return LockBarNotifFollowCalculator.compute(
            LockBarNotifFollowCalculator.BarFollowInput(
                active = true,
                clockBlockTopOnScreen = geo.blockTopOnScreen,
                clockBlockBottomOnScreen = geo.blockBottomOnScreen,
                nativeNotifTopOnScreen = nativeTopOnScreen,
                bottomLimitOnScreen = geo.bottomLimitOnScreen,
                minSafeTopOnScreen = geo.minSafeTopOnScreen,
                nsslTopOnScreen = nsslTopOnScreen,
                rowHeightsPx = rowHeights,
                gapPx = gapPx,
                shelfHeightPx = shelfHeightPx,
                density = density,
                nativeMaxCards = lastNativeMaxKeyguardNotifications.coerceAtLeast(1),
                previouslyIconOnly = isCurrentlyIconOnly,
            ),
        )
    }

    private fun syncTargetMaxIfNeeded(
        nssl: ViewGroup,
        plan: LockBarNotifFollowCalculator.BarFollowPlan,
        rowCount: Int,
        maxDisplayedField: Field?,
        ambientStateObj: Any?,
        ambientMaxAllowedField: Field?,
        deferLayout: Boolean,
    ) {
        val needsCap = plan.iconOnly ||
            (plan.shiftY > 0.5f && plan.targetMaxCards < min(rowCount, lastNativeMaxKeyguardNotifications))
        if (needsCap) {
            if (overriddenMaxDisplayed != plan.targetMaxCards) {
                applyTargetMaxDisplayed(
                    nssl = nssl,
                    targetMax = plan.targetMaxCards,
                    maxDisplayedField = maxDisplayedField,
                    ambientStateObj = ambientStateObj,
                    ambientMaxAllowedField = ambientMaxAllowedField,
                    deferLayout = deferLayout,
                )
            }
        } else if (overriddenMaxDisplayed != null) {
            restoreMaxDisplayedIfNeeded(
                nssl = nssl,
                maxDisplayedField = maxDisplayedField,
                ambientStateObj = ambientStateObj,
                ambientMaxAllowedField = ambientMaxAllowedField,
                deferLayout = deferLayout,
            )
        }
    }

    private fun applyIconOnlyVisuals(
        rows: List<View>,
        shelf: View?,
        targetShelfTopInNssl: Float,
        readViewStateAccess: (Any) -> ViewStateAccess?,
    ) {
        for (row in rows) {
            if (row.alpha > 0.01f && savedRowAlphas[row] == null) {
                savedRowAlphas[row] = row.alpha
            }
            if (row.alpha != 0f) {
                row.alpha = 0f
            }
            val prevBase = nativeRowTranslationY[row] ?: row.translationY
            if (nativeRowTranslationY[row] == null) {
                nativeRowTranslationY[row] = prevBase
            }
            val targetTransY = targetShelfTopInNssl - row.top.toFloat()
            if (abs(row.translationY - targetTransY) > 0.25f) {
                row.translationY = targetTransY
            }
            shiftedRows[row] = targetTransY - prevBase

            val rowVs = runCatching { XposedHelpers.callMethod(row, "getViewState") }.getOrNull()
            if (rowVs != null) {
                val vsf = readViewStateAccess(rowVs)
                cancelViewYAnimators(row, vsf?.tagAnimatorTranslationY ?: 0)
                runCatching { vsf?.inShelf?.setBoolean(rowVs, true) }
                runCatching { vsf?.hidden?.setBoolean(rowVs, true) }
                runCatching { vsf?.alpha?.setFloat(rowVs, 0f) }
                runCatching { vsf?.yTranslation?.setFloat(rowVs, targetTransY) }
            }
        }

        if (shelf != null) {
            if (nativeShelfTranslationY == null) {
                nativeShelfTranslationY = shelf.translationY
            }
            if (savedShelfAlpha == null) {
                savedShelfAlpha = shelf.alpha
            }
            if (shelf.visibility == View.INVISIBLE) {
                shelf.visibility = View.VISIBLE
            }
            if (abs(shelf.alpha - 1f) > 0.005f) {
                shelf.alpha = 1f
            }
            val targetShelfTransY = targetShelfTopInNssl - shelf.top.toFloat()
            val shelfVs = runCatching { XposedHelpers.callMethod(shelf, "getViewState") }.getOrNull()
            val vsf = shelfVs?.let(readViewStateAccess)
            cancelViewYAnimators(shelf, vsf?.tagAnimatorTranslationY ?: 0)
            if (abs(shelf.translationY - targetShelfTransY) > 0.25f) {
                shelf.translationY = targetShelfTransY
            }
            if (shelfVs != null && vsf != null) {
                runCatching { vsf.hidden?.setBoolean(shelfVs, false) }
                runCatching { vsf.alpha?.setFloat(shelfVs, 1f) }
                runCatching { vsf.yTranslation?.setFloat(shelfVs, targetShelfTransY) }
            }
            shiftedShelfRef = WeakReference(shelf)
        }
    }

    private fun applyBarFollowVisuals(
        rows: List<View>,
        shelf: View?,
        targetMaxCards: Int,
        shiftY: Float,
        readViewStateAccess: (Any) -> ViewStateAccess?,
    ) {
        for (index in rows.indices) {
            val row = rows[index]
            if (index < targetMaxCards) {
                savedRowAlphas.remove(row)?.let { savedAlpha ->
                    if (abs(row.alpha - savedAlpha) > 0.01f) {
                        row.alpha = savedAlpha
                    }
                }
            } else {
                if (row.alpha > 0.01f && savedRowAlphas[row] == null) {
                    savedRowAlphas[row] = row.alpha
                }
                if (row.alpha != 0f) {
                    row.alpha = 0f
                }
            }

            val baseTransY = nativeRowTranslationY[row] ?: row.translationY
            val targetTransY = baseTransY + shiftY
            if (shiftY > 0.5f) {
                val rowVs = runCatching { XposedHelpers.callMethod(row, "getViewState") }.getOrNull()
                val vsf = rowVs?.let(readViewStateAccess)
                cancelViewYAnimators(row, vsf?.tagAnimatorTranslationY ?: 0)
                if (abs(row.translationY - targetTransY) > 0.25f) {
                    row.translationY = targetTransY
                }
                shiftedRows[row] = shiftY
                if (rowVs != null && vsf != null) {
                    runCatching { vsf.yTranslation?.setFloat(rowVs, targetTransY) }
                }
            } else {
                if (shiftedRows.remove(row) != null && abs(row.translationY - baseTransY) > 0.25f) {
                    row.translationY = baseTransY
                }
            }
        }

        if (shelf != null) {
            val baseShelfTransY = nativeShelfTranslationY ?: shelf.translationY
            savedShelfAlpha?.let { origAlpha ->
                if (rows.size <= targetMaxCards && abs(shelf.alpha - origAlpha) > 0.01f) {
                    shelf.alpha = origAlpha
                }
            }
            savedShelfAlpha = null

            if (shiftY > 0.5f) {
                val targetShelfTransY = baseShelfTransY + shiftY
                val shelfVs = runCatching { XposedHelpers.callMethod(shelf, "getViewState") }.getOrNull()
                val vsf = shelfVs?.let(readViewStateAccess)
                cancelViewYAnimators(shelf, vsf?.tagAnimatorTranslationY ?: 0)
                if (abs(shelf.translationY - targetShelfTransY) > 0.25f) {
                    shelf.translationY = targetShelfTransY
                }
                if (shelfVs != null && vsf != null) {
                    runCatching { vsf.yTranslation?.setFloat(shelfVs, targetShelfTransY) }
                }
                shiftedShelfRef = WeakReference(shelf)
            } else {
                if (shiftedShelfRef?.get() === shelf && abs(shelf.translationY - baseShelfTransY) > 0.25f) {
                    shelf.translationY = baseShelfTransY
                }
                shiftedShelfRef = null
            }
        }
    }

    private fun resolvePrimaryViewState(view: View, stackScrollState: Any?): Any? {
        if (stackScrollState != null) {
            val fromStackState = runCatching {
                XposedHelpers.callMethod(stackScrollState, "getViewStateForView", view)
            }.getOrNull()
            if (fromStackState != null) return fromStackState
        }
        return runCatching { XposedHelpers.callMethod(view, "getViewState") }.getOrNull()
    }

    private fun resolveAllViewStates(view: View, stackScrollState: Any?): List<Any> {
        val fromStackState = if (stackScrollState != null) {
            runCatching {
                XposedHelpers.callMethod(stackScrollState, "getViewStateForView", view)
            }.getOrNull()
        } else {
            null
        }
        val ownState = runCatching { XposedHelpers.callMethod(view, "getViewState") }.getOrNull()
        return when {
            fromStackState != null && ownState != null && fromStackState !== ownState ->
                listOf(fromStackState, ownState)
            fromStackState != null -> listOf(fromStackState)
            ownState != null -> listOf(ownState)
            else -> emptyList()
        }
    }

    private fun cancelViewYAnimators(view: View, tagAnimatorTranslationY: Int) {
        view.animate().cancel()
        if (tagAnimatorTranslationY != 0) {
            val anim = view.getTag(tagAnimatorTranslationY) as? android.animation.Animator
            if (anim != null && anim.isRunning) {
                anim.cancel()
            }
        }
    }

    fun restoreAll(
        nssl: ViewGroup?,
        shelf: View?,
        maxDisplayedField: Field?,
        ambientStateObj: Any?,
        ambientMaxAllowedField: Field?,
        deferLayout: Boolean,
    ) {
        isCurrentlyIconOnly = false
        lastAppliedPlan = null
        restoreRowTranslations()
        restoreRowAlphas()
        restoreShelfTransform(shelf)
        restoreMaxDisplayedIfNeeded(
            nssl = nssl,
            maxDisplayedField = maxDisplayedField,
            ambientStateObj = ambientStateObj,
            ambientMaxAllowedField = ambientMaxAllowedField,
            deferLayout = deferLayout,
        )
    }

    private fun restoreRowTranslations() {
        if (shiftedRows.isEmpty()) return
        for ((row, appliedShift) in shiftedRows.entries.toList()) {
            val base = nativeRowTranslationY[row] ?: (row.translationY - appliedShift)
            if (abs(row.translationY - base) > 0.25f) {
                row.translationY = base
            }
        }
        shiftedRows.clear()
    }

    private fun restoreRowAlphas() {
        if (savedRowAlphas.isEmpty()) return
        for ((row, origAlpha) in savedRowAlphas.entries.toList()) {
            if (abs(row.alpha - origAlpha) > 0.01f) {
                row.alpha = origAlpha
            }
        }
        savedRowAlphas.clear()
    }

    private fun restoreShelfTransform(shelfArg: View?) {
        val shelf = shelfArg ?: shiftedShelfRef?.get()
        if (shelf != null) {
            val origTransY = nativeShelfTranslationY
            if (origTransY != null && abs(shelf.translationY - origTransY) > 0.25f) {
                shelf.translationY = origTransY
            }
            val origAlpha = savedShelfAlpha
            if (origAlpha != null && abs(shelf.alpha - origAlpha) > 0.01f) {
                shelf.alpha = origAlpha
            }
        }
        shiftedShelfRef = null
        savedShelfAlpha = null
    }

    private fun applyTargetMaxDisplayed(
        nssl: ViewGroup,
        targetMax: Int,
        maxDisplayedField: Field?,
        ambientStateObj: Any?,
        ambientMaxAllowedField: Field?,
        deferLayout: Boolean,
    ) {
        if (savedRawMaxBeforeOverride == null && maxDisplayedField != null) {
            val currentRaw = runCatching { maxDisplayedField.getInt(nssl) }.getOrNull()
            if (currentRaw != null) {
                savedRawMaxBeforeOverride = currentRaw
                recordNativeMax(currentRaw)
            }
        }
        overriddenMaxDisplayed = targetMax
        writeMaxToNsslAndAmbient(
            nssl = nssl,
            value = targetMax,
            maxDisplayedField = maxDisplayedField,
            ambientStateObj = ambientStateObj,
            ambientMaxAllowedField = ambientMaxAllowedField,
        )
        scheduleChildrenUpdate(nssl, deferLayout)
    }

    private fun restoreMaxDisplayedIfNeeded(
        nssl: ViewGroup?,
        maxDisplayedField: Field?,
        ambientStateObj: Any?,
        ambientMaxAllowedField: Field?,
        deferLayout: Boolean,
    ) {
        val savedRaw = savedRawMaxBeforeOverride
        if (overriddenMaxDisplayed == null && savedRaw == null) return
        overriddenMaxDisplayed = null
        savedRawMaxBeforeOverride = null
        if (nssl != null && savedRaw != null) {
            writeMaxToNsslAndAmbient(
                nssl = nssl,
                value = savedRaw,
                maxDisplayedField = maxDisplayedField,
                ambientStateObj = ambientStateObj,
                ambientMaxAllowedField = ambientMaxAllowedField,
            )
            scheduleChildrenUpdate(nssl, deferLayout)
        }
    }

    private fun writeMaxToNsslAndAmbient(
        nssl: ViewGroup,
        value: Int,
        maxDisplayedField: Field?,
        ambientStateObj: Any?,
        ambientMaxAllowedField: Field?,
    ) {
        inInternalMaxWrite = true
        try {
            if (maxDisplayedField != null) {
                runCatching {
                    if (maxDisplayedField.getInt(nssl) != value) {
                        maxDisplayedField.setInt(nssl, value)
                    }
                }
            }
            if (ambientStateObj != null && ambientMaxAllowedField != null) {
                runCatching {
                    if (ambientMaxAllowedField.getInt(ambientStateObj) != value) {
                        ambientMaxAllowedField.setInt(ambientStateObj, value)
                    }
                }
            }
        } finally {
            inInternalMaxWrite = false
        }
    }

    private fun scheduleChildrenUpdate(nssl: ViewGroup, deferLayout: Boolean) {
        if (deferLayout || nssl.isInLayout) {
            if (pendingChildrenUpdate) return
            pendingChildrenUpdate = true
            nssl.post {
                pendingChildrenUpdate = false
                if (nssl.isAttachedToWindow) {
                    runCatching { XposedHelpers.callMethod(nssl, "requestChildrenUpdate") }
                    nssl.requestLayout()
                    nssl.invalidate()
                }
            }
        } else {
            runCatching { XposedHelpers.callMethod(nssl, "requestChildrenUpdate") }
            nssl.requestLayout()
            nssl.invalidate()
        }
    }

    private fun collectActiveRows(
        nssl: ViewGroup,
        rowClass: Class<*>?,
        shelf: View?,
        isRowExcluded: (View) -> Boolean,
        readRowHeight: (View) -> Float,
        readViewStateInShelf: (View) -> Boolean,
    ): List<View> {
        if (rowClass == null) return emptyList()
        val out = ArrayList<View>(8)
        for (i in 0 until nssl.childCount) {
            val child = nssl.getChildAt(i) ?: continue
            if (child === shelf) continue
            if (child.visibility == View.GONE) continue
            if (!rowClass.isInstance(child)) continue
            if (isRowExcluded(child)) continue
            if (child.visibility != View.VISIBLE &&
                !savedRowAlphas.containsKey(child) &&
                !readViewStateInShelf(child)
            ) {
                continue
            }
            if (readRowHeight(child) <= 0f) continue
            out.add(child)
        }
        return out
    }

    private fun isNativelyIconOnlyOrHidden(context: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - cachedNativeIconOnlyAtMs < SETTINGS_CACHE_MS) {
            return cachedNativeIconOnly
        }
        cachedNativeIconOnlyAtMs = now
        val result = runCatching {
            val cr = context.contentResolver
            val minimizing = Settings.System.getInt(cr, "lockscreen_minimizing_notification", 0)
            if (minimizing == 1) return@runCatching true
            val showNotif = Settings.Secure.getInt(cr, "lock_screen_show_notifications", 1)
            showNotif == 0
        }.getOrDefault(false)
        cachedNativeIconOnly = result
        return result
    }

    companion object {
        private const val DEFAULT_MAX_NOTIFS = 3
        private const val UNLIMITED_CAP = 100
        private const val SETTINGS_CACHE_MS = 450L
    }
}

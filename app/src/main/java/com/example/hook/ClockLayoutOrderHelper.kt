package com.example.hook

import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Reorders the time and date blocks exclusively inside the default One UI 6.1 lockscreen clock
 * (`com.samsung.android.uniform.widget.clock.DigitalHorizontalClockView`, `clockType == 2`).
 *
 * Verified hierarchy:
 *  - DigitalHorizontalClockView (clockType = 2, field `g: Int` on AbsClockView)
 *    - LinearLayout#common_date_time_container (vertical, field `V0`)
 *      - child containing `common_time_area` / `common_time_area_hour_min`
 *      - child `common_date_container`
 *
 * Never calls setTag() on Samsung clock views and never touches subclasses such as
 * DigitalHorizontalSmallClockView (`clockType == 11`).
 */
internal object ClockLayoutOrderHelper {
    private const val LOG_TAG = "LockBlur"
    private const val TARGET_CLOCK_CLASS =
        "com.samsung.android.uniform.widget.clock.DigitalHorizontalClockView"
    private const val DEFAULT_CLOCK_TYPE = 2

    // Verified One UI 6.1 resource IDs used only as fallbacks when getIdentifier() returns 0.
    private const val FALLBACK_DATE_TIME_CONTAINER_ID = 0x7f0a0164
    private const val FALLBACK_TIME_AREA_ID = 0x7f0a01f8
    private const val FALLBACK_TIME_AREA_HOUR_MIN_ID = 0x7f0a01fa
    private const val FALLBACK_DATE_CONTAINER_ID = 0x7f0a0161

    private const val NAME_DATE_TIME_CONTAINER = "common_date_time_container"
    private const val NAME_TIME_AREA = "common_time_area"
    private const val NAME_TIME_AREA_HOUR_MIN = "common_time_area_hour_min"
    private const val NAME_DATE_CONTAINER = "common_date_container"

    private data class SavedMargins(
        val top: Int,
        val bottom: Int,
    )

    private class SavedLayout(
        val timeChildRef: WeakReference<View>,
        val dateChildRef: WeakReference<View>,
        val origTimeMargins: SavedMargins,
        val origDateMargins: SavedMargins,
    )

    private val savedLayouts = WeakHashMap<ViewGroup, SavedLayout>()
    private var loggedFirstSwap = false
    private var loggedError = false

    /**
     * Applies the requested vertical order to [clockView] if and only if it is the exact default
     * One UI 6.1 clock view (`DigitalHorizontalClockView` with `clockType == 2`).
     *
     * @return `true` if child indices or vertical margins were modified.
     */
    fun apply(clockView: View?, dateOnTop: Boolean): Boolean {
        if (clockView == null) return false
        if (clockView.javaClass.name != TARGET_CLOCK_CLASS) return false
        if (readClockType(clockView) != DEFAULT_CLOCK_TYPE) return false

        return runCatching {
            applyInternal(clockView, dateOnTop)
        }.onFailure { error ->
            if (!loggedError) {
                loggedError = true
                XposedBridge.log(
                    "$LOG_TAG: ClockLayoutOrderHelper failed: ${error.javaClass.simpleName}: ${error.message}",
                )
            }
        }.getOrDefault(false)
    }

    private fun readClockType(clockView: View): Int? {
        runCatching {
            return XposedHelpers.getIntField(clockView, "g")
        }
        return runCatching {
            XposedHelpers.callMethod(clockView, "getClockType") as? Int
        }.getOrNull()
    }

    private fun applyInternal(clockView: View, dateOnTop: Boolean): Boolean {
        val container = findViewByNameOrFallback(
            root = clockView,
            name = NAME_DATE_TIME_CONTAINER,
            fallbackId = FALLBACK_DATE_TIME_CONTAINER_ID,
        ) as? LinearLayout ?: return false

        if (container.orientation != LinearLayout.VERTICAL || container.childCount < 2) {
            return false
        }

        val timeMarker = findViewByNameOrFallback(
            root = container,
            name = NAME_TIME_AREA,
            fallbackId = FALLBACK_TIME_AREA_ID,
        ) ?: findViewByNameOrFallback(
            root = container,
            name = NAME_TIME_AREA_HOUR_MIN,
            fallbackId = FALLBACK_TIME_AREA_HOUR_MIN_ID,
        ) ?: return false

        val dateMarker = findViewByNameOrFallback(
            root = container,
            name = NAME_DATE_CONTAINER,
            fallbackId = FALLBACK_DATE_CONTAINER_ID,
        ) ?: return false

        val timeChild = findDirectChildContaining(container, timeMarker) ?: return false
        val dateChild = findDirectChildContaining(container, dateMarker) ?: return false
        if (timeChild === dateChild) return false

        val timeIdx = container.indexOfChild(timeChild)
        val dateIdx = container.indexOfChild(dateChild)
        if (timeIdx < 0 || dateIdx < 0) return false

        val saved = getOrSaveLayout(container, timeChild, dateChild)
        val targetTimeMargins = if (dateOnTop) saved.origDateMargins else saved.origTimeMargins
        val targetDateMargins = if (dateOnTop) saved.origTimeMargins else saved.origDateMargins

        var changed = false

        val needsSwap = if (dateOnTop) dateIdx > timeIdx else timeIdx > dateIdx
        if (needsSwap) {
            val lowerIdx = minOf(timeIdx, dateIdx)
            val higherIdx = maxOf(timeIdx, dateIdx)
            val lowerView = container.getChildAt(lowerIdx)
            val higherView = container.getChildAt(higherIdx)
            container.removeViewAt(higherIdx)
            container.removeViewAt(lowerIdx)
            container.addView(higherView, lowerIdx)
            container.addView(lowerView, higherIdx)
            changed = true
        }

        if (applyVerticalMargins(timeChild, targetTimeMargins)) {
            changed = true
        }
        if (applyVerticalMargins(dateChild, targetDateMargins)) {
            changed = true
        }

        if (changed) {
            container.requestLayout()
            clockView.requestLayout()
            if (!loggedFirstSwap) {
                loggedFirstSwap = true
                XposedBridge.log(
                    "$LOG_TAG: Clock layout order updated (dateOnTop=$dateOnTop, " +
                        "origTimeTop=${saved.origTimeMargins.top}, origDateTop=${saved.origDateMargins.top})",
                )
            }
        }
        return changed
    }

    private fun getOrSaveLayout(
        container: ViewGroup,
        timeChild: View,
        dateChild: View,
    ): SavedLayout {
        val existing = savedLayouts[container]
        if (existing != null &&
            existing.timeChildRef.get() === timeChild &&
            existing.dateChildRef.get() === dateChild
        ) {
            return existing
        }
        val created = SavedLayout(
            timeChildRef = WeakReference(timeChild),
            dateChildRef = WeakReference(dateChild),
            origTimeMargins = readVerticalMargins(timeChild),
            origDateMargins = readVerticalMargins(dateChild),
        )
        savedLayouts[container] = created
        return created
    }

    private fun readVerticalMargins(view: View): SavedMargins {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
        return SavedMargins(
            top = lp?.topMargin ?: 0,
            bottom = lp?.bottomMargin ?: 0,
        )
    }

    private fun applyVerticalMargins(view: View, margins: SavedMargins): Boolean {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return false
        if (lp.topMargin == margins.top && lp.bottomMargin == margins.bottom) {
            return false
        }
        lp.topMargin = margins.top
        lp.bottomMargin = margins.bottom
        view.layoutParams = lp
        return true
    }

    private fun findDirectChildContaining(container: ViewGroup, target: View): View? {
        var current: View? = target
        while (current != null) {
            val parent = current.parent
            if (parent === container) {
                return current
            }
            current = parent as? View
        }
        return null
    }

    private fun findViewByNameOrFallback(
        root: View,
        name: String,
        fallbackId: Int,
    ): View? {
        val res = root.resources
        val resolvedId = resolveId(res, root.context.packageName, name)
        if (resolvedId != 0) {
            root.findViewById<View>(resolvedId)?.let { return it }
        }
        return root.findViewById(fallbackId)
    }

    private fun resolveId(res: Resources, contextPkg: String?, name: String): Int {
        if (!contextPkg.isNullOrEmpty()) {
            val id = runCatching { res.getIdentifier(name, "id", contextPkg) }.getOrDefault(0)
            if (id != 0) return id
        }
        val clockPackId = runCatching {
            res.getIdentifier(name, "id", PrefsContract.CLOCKPACK_PACKAGE)
        }.getOrDefault(0)
        if (clockPackId != 0) return clockPackId
        return runCatching {
            res.getIdentifier(name, "id", PrefsContract.SYSTEMUI_PACKAGE)
        }.getOrDefault(0)
    }
}

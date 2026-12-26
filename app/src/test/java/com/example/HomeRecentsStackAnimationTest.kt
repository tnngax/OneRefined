package com.example

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import com.example.hook.HomeDarkIconController
import com.example.hook.HomeRecentsStackController
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp-xhdpi")
class HomeRecentsStackAnimationTest {

    private class FakeTaskSceneView(context: Context) : View(context)
    private class FakeTaskIconView(context: Context) : ImageView(context)
    private class FakeTaskListContainerView(context: Context) : FrameLayout(context) {
        override fun getWindowVisibility(): Int = View.VISIBLE
    }

    private class FakeTaskCardView(context: Context) : FrameLayout(context)

    private fun createCard(context: Context, index: Int): FakeTaskCardView {
        return FakeTaskCardView(context).apply {
            contentDescription = "App $index"
            addView(FakeTaskIconView(context), FrameLayout.LayoutParams(96, 96))
            addView(FakeTaskSceneView(context), FrameLayout.LayoutParams(CARD_W, 900))
        }
    }

    private fun layoutCardsInRecents(
        listGroup: FrameLayout,
        cards: List<FakeTaskCardView>,
    ) {
        // Rightmost card sits at focused viewport center (110..610 on 720px width);
        // older tabs sit at negative left slots stacked to the left.
        val focusedLeft = (VIEWPORT_W - CARD_W) / 2
        val count = cards.size
        for (i in cards.indices) {
            val slotFromFront = count - 1 - i
            val left = focusedLeft - slotFromFront * CARD_W
            val card = cards[i]
            card.measure(
                View.MeasureSpec.makeMeasureSpec(CARD_W, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(CARD_H, View.MeasureSpec.EXACTLY),
            )
            card.layout(left, 120, left + CARD_W, 120 + CARD_H)
            card.getChildAt(0).layout(0, 0, 96, 96)
            card.getChildAt(1).layout(0, 100, CARD_W, 1000)
        }
        listGroup.invalidate()
    }

    private fun setupRecents(
        cardCount: Int,
    ): Triple<HomeRecentsStackController, FakeTaskListContainerView, MutableList<FakeTaskCardView>> {
        val activityController = Robolectric.buildActivity(Activity::class.java).create()
        val activity = activityController.get()
        val container = FakeTaskListContainerView(activity)
        val listGroup = FrameLayout(activity)
        container.addView(listGroup, FrameLayout.LayoutParams(VIEWPORT_W, VIEWPORT_H))

        val cards = ArrayList<FakeTaskCardView>(cardCount)
        for (i in 0 until cardCount) {
            val card = createCard(activity, i)
            cards.add(card)
            listGroup.addView(card, FrameLayout.LayoutParams(CARD_W, CARD_H))
        }

        activity.setContentView(container)
        activityController.start().resume().visible()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        container.measure(
            View.MeasureSpec.makeMeasureSpec(VIEWPORT_W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(VIEWPORT_H, View.MeasureSpec.EXACTLY),
        )
        container.layout(0, 0, VIEWPORT_W, VIEWPORT_H)
        listGroup.layout(0, 0, VIEWPORT_W, VIEWPORT_H)
        layoutCardsInRecents(listGroup, cards)

        val darkController = HomeDarkIconController().apply { updateSettings(enabled = false) }
        val controller = HomeRecentsStackController(darkController).apply {
            setTargetClasses(
                taskListContainerClass = FakeTaskListContainerView::class.java,
                taskSceneViewClass = FakeTaskSceneView::class.java,
                taskIconViewClass = FakeTaskIconView::class.java,
            )
            updateSettings(stackEnabled = true)
        }

        // First draw runs initial open fan-out; advance past 340ms to settle into resting stack.
        controller.onDispatchDraw(container)
        ShadowSystemClock.advanceBy(Duration.ofMillis(400L))
        controller.onDispatchDraw(container)
        return Triple(controller, container, cards)
    }

    @Test
    fun `swiping tabs sequentially with constant RecyclerView childCount compacts surviving tabs and backfills`() {
        val (controller, container, cards) = setupRecents(cardCount = 4)
        val listGroup = container.getChildAt(0) as FrameLayout

        // Card index 3 is focused in front; card index 2 is peek1 behind it.
        val tab0 = cards[3]
        val tab1 = cards[2]
        val tab1RestingCenterX = tab1.left + tab1.width * 0.5f + tab1.translationX

        // Swipe up Tab 0, then settle its dismissal.
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 360f, 640f, 0)
        val move = MotionEvent.obtain(now, now + 16L, MotionEvent.ACTION_MOVE, 360f, 520f, 0)
        controller.trackContainerTouchEvent(container, down)
        controller.trackContainerTouchEvent(container, move)
        down.recycle()
        move.recycle()

        tab0.translationY = -120f
        controller.onDispatchDraw(container)

        val up = MotionEvent.obtain(now, now + 32L, MotionEvent.ACTION_UP, 360f, 460f, 0)
        controller.trackContainerTouchEvent(container, up)
        up.recycle()

        // Tab 0 fades out for 1 frame BEFORE RecyclerView removes it & attaches a new back card (count stays 4 -> 4).
        tab0.alpha = 0.02f
        controller.onDispatchDraw(container)
        val tab1FrozenCenterX = tab1.left + tab1.width * 0.5f + tab1.translationX
        assertTrue(
            "Back card should remain frozen while faded dismissing card awaits removal",
            abs(tab1FrozenCenterX - tab1RestingCenterX) < 2f,
        )

        // Frame where RecyclerView removes Tab 0 AND attaches a back-filled Tab 5 so childCount remains 4!
        listGroup.removeView(tab0)
        cards.remove(tab0)
        val backfilledTab = createCard(container.context, 99)
        listGroup.addView(backfilledTab, 0, FrameLayout.LayoutParams(CARD_W, CARD_H))
        cards.add(0, backfilledTab)
        layoutCardsInRecents(listGroup, cards)

        controller.onDispatchDraw(container)
        assertFalse(
            "Sequential single-tab swipe must not falsely activate Clear All",
            controller.isClearAllDismissActiveForTests(),
        )
        assertTrue(
            "Removing Tab 0 with constant childCount (4 -> 4) must trigger compact animation",
            controller.isCompactAnimActiveForTests(),
        )

        val tab1MidAnimCenterX = tab1.left + tab1.width * 0.5f + tab1.translationX
        assertTrue(
            "Tab 1 should still be near its previous back position at anim start instead of snapping to front center ($tab1MidAnimCenterX vs ${VIEWPORT_W * 0.5f})",
            tab1MidAnimCenterX < VIEWPORT_W * 0.5f - 20f,
        )
        // Newly attached backfilled tab (norm = -3f) should synthesize smooth entry rather than popping at target.
        val backfilledScaleStart = backfilledTab.scaleX
        val backfilledAlphaStart = backfilledTab.alpha
        ShadowSystemClock.advanceBy(Duration.ofMillis(170L))
        controller.onDispatchDraw(container)
        assertTrue(
            "Tab 1 should advance smoothly forward halfway through compact animation",
            tab1.left + tab1.width * 0.5f + tab1.translationX > tab1MidAnimCenterX + 10f,
        )
        assertTrue(
            "Backfilled deep tab should smoothly scale and fade in from synthetic back entry",
            backfilledTab.scaleX > backfilledScaleStart + 0.005f &&
                backfilledTab.alpha > backfilledAlphaStart + 0.05f,
        )

        // Now immediately swipe Tab 1 BEFORE Tab 0's compact animation finishes (sequential fast swipe).
        val tab2 = cards[2]
        tab1.translationY = -110f
        controller.onDispatchDraw(container)
        assertFalse(
            "Fast second swipe mid-animation must not falsely trigger Clear All",
            controller.isClearAllDismissActiveForTests(),
        )

        val tab2LockedCenterX = tab2.left + tab2.width * 0.5f + tab2.translationX
        listGroup.removeView(tab1)
        cards.remove(tab1)
        val backfilledTab2 = createCard(container.context, 100)
        listGroup.addView(backfilledTab2, 0, FrameLayout.LayoutParams(CARD_W, CARD_H))
        cards.add(0, backfilledTab2)
        layoutCardsInRecents(listGroup, cards)

        controller.onDispatchDraw(container)
        assertTrue(
            "Dismissing Tab 1 while prior compact animation was interrupted must animate Tab 2 forward",
            controller.isCompactAnimActiveForTests(),
        )
        val tab2AfterDetachCenterX = tab2.left + tab2.width * 0.5f + tab2.translationX
        assertTrue(
            "Tab 2 must animate smoothly from its live visual position ($tab2LockedCenterX) rather than snapping to center",
            abs(tab2AfterDetachCenterX - tab2LockedCenterX) < 15f && tab2AfterDetachCenterX < VIEWPORT_W * 0.5f - 20f,
        )

        ShadowSystemClock.advanceBy(Duration.ofMillis(400L))
        controller.onDispatchDraw(container)
        val tab2FinalCenterX = tab2.left + tab2.width * 0.5f + tab2.translationX
        assertTrue(
            "Tab 2 should finish centered in front after compact animation completes",
            abs(tab2FinalCenterX - VIEWPORT_W * 0.5f) < 2f,
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `quick removal mid-compact animation re-triggers compact animation for remaining tabs`() {
        val (controller, container, cards) = setupRecents(cardCount = 5)
        val listGroup = container.getChildAt(0) as FrameLayout

        // Fling/remove Tab 0 directly.
        val tab0 = cards.removeAt(cards.lastIndex)
        listGroup.removeView(tab0)
        layoutCardsInRecents(listGroup, cards)
        controller.onDispatchDraw(container)
        assertTrue(
            "First tab removal should start compact animation",
            controller.isCompactAnimActiveForTests(),
        )

        // Advance halfway through the compact animation (140ms < 340ms) and immediately remove Tab 1.
        ShadowSystemClock.advanceBy(Duration.ofMillis(140L))
        controller.onDispatchDraw(container)
        val tab2 = cards[cards.lastIndex - 1]
        val tab2MidCenterX = tab2.left + tab2.width * 0.5f + tab2.translationX

        val tab1 = cards.removeAt(cards.lastIndex)
        listGroup.removeView(tab1)
        layoutCardsInRecents(listGroup, cards)
        controller.onDispatchDraw(container)

        assertTrue(
            "Second tab removal while first compact animation is still running must restart compact animation",
            controller.isCompactAnimActiveForTests(),
        )
        val tab2RestartCenterX = tab2.left + tab2.width * 0.5f + tab2.translationX
        assertTrue(
            "Tab 2 should re-anchor from its live mid-animation center instead of snapping to front",
            abs(tab2RestartCenterX - tab2MidCenterX) < 15f && tab2RestartCenterX < VIEWPORT_W * 0.5f - 15f,
        )

        ShadowSystemClock.advanceBy(Duration.ofMillis(400L))
        controller.onDispatchDraw(container)
        assertTrue(
            "Tab 2 should settle smoothly at front viewport center",
            abs((tab2.left + tab2.width * 0.5f + tab2.translationX) - VIEWPORT_W * 0.5f) < 2f,
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    companion object {
        private const val VIEWPORT_W = 720
        private const val VIEWPORT_H = 1280
        private const val CARD_W = 500
        private const val CARD_H = 1040
    }
}

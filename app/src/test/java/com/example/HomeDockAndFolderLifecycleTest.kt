package com.example

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.example.hook.BackdropGeometry
import com.example.hook.HomeDockBackdropController
import com.example.hook.HomeFolderBackdropController
import com.example.hook.WallpaperBlurProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

private class FakeHomeStateNormal
private class FakeHomeStateFolder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeDockAndFolderLifecycleTest {

    private class FakeHotseatViewModel(
        @JvmField var m0: Any = FakeHomeStateNormal(),
        @JvmField val W: Boolean = false,
    ) {
        @Suppress("unused")
        fun Q(): Boolean = false
    }

    private class FakeHotseatContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val e = FakeHotseatViewModel()
        var invalidateCount: Int = 0

        override fun invalidate() {
            invalidateCount += 1
            super.invalidate()
        }

        @Deprecated("Deprecated in Java")
        override fun invalidate(dirty: Rect) {
            invalidateCount += 1
            @Suppress("DEPRECATION")
            super.invalidate(dirty)
        }

        @Deprecated("Deprecated in Java")
        override fun invalidate(l: Int, t: Int, r: Int, b: Int) {
            invalidateCount += 1
            @Suppress("DEPRECATION")
            super.invalidate(l, t, r, b)
        }
    }

    private class FakeOpenFolderView(context: Context) : FrameLayout(context) {
        var invalidateCount: Int = 0

        override fun invalidate() {
            invalidateCount += 1
            super.invalidate()
        }

        @Deprecated("Deprecated in Java")
        override fun invalidate(dirty: Rect) {
            invalidateCount += 1
            @Suppress("DEPRECATION")
            super.invalidate(dirty)
        }

        @Deprecated("Deprecated in Java")
        override fun invalidate(l: Int, t: Int, r: Int, b: Int) {
            invalidateCount += 1
            @Suppress("DEPRECATION")
            super.invalidate(l, t, r, b)
        }
    }

    private class FakeFolderIconView(context: Context) : TextView(context) {
        var invalidateCount: Int = 0

        @Suppress("unused")
        fun iconSize(): Int = 100

        override fun invalidate() {
            invalidateCount += 1
            super.invalidate()
        }

        @Deprecated("Deprecated in Java")
        override fun invalidate(dirty: Rect) {
            invalidateCount += 1
            @Suppress("DEPRECATION")
            super.invalidate(dirty)
        }

        @Deprecated("Deprecated in Java")
        override fun invalidate(l: Int, t: Int, r: Int, b: Int) {
            invalidateCount += 1
            @Suppress("DEPRECATION")
            super.invalidate(l, t, r, b)
        }
    }

    private fun seedWallpaper(provider: WallpaperBlurProvider, context: Context, color: Int = Color.rgb(70, 130, 220)) {
        val (dw, dh) = BackdropGeometry.readDisplaySize(context)
        val bmp = Bitmap.createBitmap(240, 480, Bitmap.Config.ARGB_8888).apply {
            eraseColor(color)
        }
        provider.updateLiveSnapshot(
            WallpaperBlurProvider.WallpaperSnapshot(
                bitmap = bmp,
                displayWidth = dw,
                displayHeight = dh,
                fromKeyguardWallpaper = true,
                isPreBlurred = true,
                dominantColor = color,
            ),
        )
    }

    private fun hasNonZeroPixels(bmp: Bitmap): Boolean {
        for (y in 0 until bmp.height step 4) {
            for (x in 0 until bmp.width step 4) {
                if (bmp.getPixel(x, y) != Color.TRANSPARENT) return true
            }
        }
        return false
    }

    private fun flushFrameDraw(root: FrameLayout) {
        root.draw(Canvas(Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)))
    }

    @Test
    fun dockBackdrop_hidesDuringFolderAndRestoresViaPreDrawAndExternalTransition() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)

        val wallpaper = WallpaperBlurProvider(preferSystemWallpaper = true)
        seedWallpaper(wallpaper, activity)
        val controller = HomeDockBackdropController(wallpaper)
        controller.updateSettings(enabled = true, opacity = 0.5f)

        val hotseat = FakeHotseatContainer(activity)
        val iconChild = View(activity)
        hotseat.addView(iconChild, FrameLayout.LayoutParams(96, 96))
        root.addView(hotseat, FrameLayout.LayoutParams(680, 160))

        root.measure(
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 720, 1280)
        hotseat.layout(20, 1080, 700, 1240)
        iconChild.layout(292, 32, 388, 128)

        controller.attach(hotseat)
        flushFrameDraw(root)

        val normalBmp = Bitmap.createBitmap(680, 160, Bitmap.Config.ARGB_8888)
        hotseat.background.setBounds(0, 0, 680, 160)
        hotseat.background.draw(Canvas(normalBmp))
        assertTrue("Expected dock pill to draw in Normal state", hasNonZeroPixels(normalBmp))

        // Open a folder: HoneyState transitions to Folder -> dock fades out completely.
        hotseat.e.m0 = FakeHomeStateFolder()
        hotseat.background.draw(Canvas(Bitmap.createBitmap(680, 160, Bitmap.Config.ARGB_8888)))
        ShadowSystemClock.advanceBy(
            Duration.ofMillis(
                HomeDockBackdropController.BLOCKED_FADE_DELAY_MS +
                    HomeDockBackdropController.BLOCKED_FADE_DURATION_MS +
                    40L,
            ),
        )
        val hiddenBmp = Bitmap.createBitmap(680, 160, Bitmap.Config.ARGB_8888)
        hotseat.background.draw(Canvas(hiddenBmp))
        assertFalse("Expected dock pill to hide once folder fade completes", hasNonZeroPixels(hiddenBmp))

        // Settle View draw, then close the folder (Back key / scrim tap) without touching HotseatContainer.
        flushFrameDraw(root)
        hotseat.invalidateCount = 0
        hotseat.e.m0 = FakeHomeStateNormal()
        hotseat.viewTreeObserver.dispatchOnPreDraw()
        assertTrue(
            "Expected PreDraw to invalidate HotseatContainer when returning from Folder",
            hotseat.invalidateCount > 0,
        )

        hotseat.invalidateCount = 0
        controller.onExternalTransition()
        assertTrue(
            "Expected external transition hook to invalidate HotseatContainer",
            hotseat.invalidateCount > 0,
        )
        val restoredBmp = Bitmap.createBitmap(680, 160, Bitmap.Config.ARGB_8888)
        hotseat.background.draw(Canvas(restoredBmp))
        assertTrue("Expected dock pill to draw again after closing folder", hasNonZeroPixels(restoredBmp))

        shadowOf(Looper.getMainLooper()).idle()
        controller.detach(hotseat)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun openFolderBackdrop_reInvalidatesAfterFrameOneHiddenOrScaledAnimation() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)

        val wallpaper = WallpaperBlurProvider(preferSystemWallpaper = true)
        seedWallpaper(wallpaper, activity, Color.rgb(60, 120, 210))
        val controller = HomeFolderBackdropController(wallpaper)
        controller.updateSettings(enabled = true, opacity = 0.45f)

        val openFolder = FakeOpenFolderView(activity)
        val child = View(activity)
        openFolder.addView(child, FrameLayout.LayoutParams(200, 200))
        openFolder.background = ColorDrawable(Color.argb(60, 30, 30, 30))
        root.addView(openFolder, FrameLayout.LayoutParams(420, 420))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 720, 1280)
        openFolder.layout(150, 300, 570, 720)
        child.layout(20, 20, 220, 220)

        // Frame 1: animation starts with no visible children yet, so blur was skipped.
        child.visibility = View.INVISIBLE
        controller.attachOrRefreshOpenFolder(openFolder)
        val frame1Bmp = Bitmap.createBitmap(420, 420, Bitmap.Config.ARGB_8888)
        openFolder.background.setBounds(0, 0, 420, 420)
        openFolder.background.draw(Canvas(frame1Bmp))
        assertNotEquals(255, Color.alpha(frame1Bmp.getPixel(210, 210)))

        // Settle draw, show child, reset counter, then verify PreDraw explicitly invalidates OpenFolder.
        flushFrameDraw(root)
        child.visibility = View.VISIBLE
        openFolder.invalidateCount = 0
        openFolder.viewTreeObserver.dispatchOnPreDraw()
        assertTrue(
            "Expected OpenFolder PreDraw to invalidate once child becomes visible",
            openFolder.invalidateCount > 0,
        )

        val settledBmp = Bitmap.createBitmap(420, 420, Bitmap.Config.ARGB_8888)
        openFolder.background.draw(Canvas(settledBmp))
        assertEquals(255, Color.alpha(settledBmp.getPixel(210, 210)))

        // Shift position/scale -> PreDraw must invalidate so shader realigns.
        flushFrameDraw(root)
        openFolder.translationY = -120f
        openFolder.scaleX = 0.85f
        openFolder.scaleY = 0.85f
        openFolder.invalidateCount = 0
        openFolder.viewTreeObserver.dispatchOnPreDraw()
        assertTrue(
            "Expected OpenFolder to invalidate when animated window position/scale moves",
            openFolder.invalidateCount > 0,
        )

        shadowOf(Looper.getMainLooper()).idle()
        controller.detachOpenFolder(openFolder)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun closedFolderBackdrop_reInvalidatesWhenScrolledFromOffscreenIntoView() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)

        val wallpaper = WallpaperBlurProvider(preferSystemWallpaper = true)
        seedWallpaper(wallpaper, activity, Color.rgb(90, 150, 230))
        val controller = HomeFolderBackdropController(wallpaper)
        controller.updateSettings(enabled = true, opacity = 0.4f)

        val closedFolder = FakeFolderIconView(activity)
        root.addView(closedFolder, FrameLayout.LayoutParams(160, 180))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 720, 1280)
        closedFolder.layout(80, 300, 240, 480)

        // Draw while off-screen on Page 2 (translationX = 5000px).
        closedFolder.translationX = 5000f
        controller.drawClosedFolderBlur(closedFolder, Canvas(Bitmap.createBitmap(160, 180, Bitmap.Config.ARGB_8888)))
        flushFrameDraw(root)

        // Swipe onto Page 2: folder moves into visible viewport -> PreDraw must invalidate it.
        closedFolder.translationX = 0f
        closedFolder.invalidateCount = 0
        root.viewTreeObserver.dispatchOnPreDraw()
        assertTrue(
            "Expected closed folder scrolled from offscreen into view to invalidate",
            closedFolder.invalidateCount > 0,
        )

        shadowOf(Looper.getMainLooper()).idle()
        controller.detachClosedFolder(closedFolder)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun openFolderBackdrop_rejectsThreeButtonNavigationWorkspaceSizedHost() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)

        val wallpaper = WallpaperBlurProvider(preferSystemWallpaper = true)
        seedWallpaper(wallpaper, activity, Color.rgb(60, 120, 210))
        val controller = HomeFolderBackdropController(wallpaper)
        controller.updateSettings(enabled = true, opacity = 0.5f)

        // Mimic 3-button navigation Home workspace container (~83.4% of 1280px height = 1068px).
        val workspaceSizedHost = FakeOpenFolderView(activity)
        val child = View(activity)
        workspaceSizedHost.addView(child, FrameLayout.LayoutParams(680, 960))
        root.addView(workspaceSizedHost, FrameLayout.LayoutParams(720, 1068))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 720, 1280)
        workspaceSizedHost.layout(0, 0, 720, 1068)
        child.layout(20, 40, 700, 1000)

        controller.attachOrRefreshOpenFolder(workspaceSizedHost)
        val hostBmp = Bitmap.createBitmap(720, 1068, Bitmap.Config.ARGB_8888)
        workspaceSizedHost.background.setBounds(0, 0, 720, 1068)
        workspaceSizedHost.background.draw(Canvas(hostBmp))
        assertFalse(
            "Expected 3-button navigation workspace-sized OpenFolderFRView host to remain transparent",
            hasNonZeroPixels(hostBmp),
        )

        shadowOf(Looper.getMainLooper()).idle()
        controller.detachOpenFolder(workspaceSizedHost)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun openFolderBackdrop_allowsLargeAndFullWidthOpenFolders() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)

        val wallpaper = WallpaperBlurProvider(preferSystemWallpaper = true)
        seedWallpaper(wallpaper, activity, Color.rgb(60, 120, 210))
        val controller = HomeFolderBackdropController(wallpaper)
        controller.updateSettings(enabled = true, opacity = 0.5f)

        // Large One UI open folder (~94.4% width x ~81.3% height on 720x1280) must keep its blur.
        val largeFolder = FakeOpenFolderView(activity)
        val largeChild = View(activity)
        largeFolder.addView(largeChild, FrameLayout.LayoutParams(620, 960))
        root.addView(largeFolder, FrameLayout.LayoutParams(680, 1040))

        // Full-width moderately tall folder (100% width x 75% height) must also keep its blur.
        val fullWidthFolder = FakeOpenFolderView(activity)
        val wideChild = View(activity)
        fullWidthFolder.addView(wideChild, FrameLayout.LayoutParams(660, 880))
        root.addView(fullWidthFolder, FrameLayout.LayoutParams(720, 960))

        root.measure(
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 720, 1280)
        largeFolder.layout(20, 120, 700, 1160)
        largeChild.layout(30, 40, 650, 1000)
        fullWidthFolder.layout(0, 160, 720, 1120)
        wideChild.layout(30, 40, 690, 920)

        controller.attachOrRefreshOpenFolder(largeFolder)
        val largeBmp = Bitmap.createBitmap(680, 1040, Bitmap.Config.ARGB_8888)
        largeFolder.background.setBounds(0, 0, 680, 1040)
        largeFolder.background.draw(Canvas(largeBmp))
        assertTrue(
            "Expected large One UI open folder to render frosted blur backdrop",
            hasNonZeroPixels(largeBmp),
        )

        controller.attachOrRefreshOpenFolder(fullWidthFolder)
        val wideBmp = Bitmap.createBitmap(720, 960, Bitmap.Config.ARGB_8888)
        fullWidthFolder.background.setBounds(0, 0, 720, 960)
        fullWidthFolder.background.draw(Canvas(wideBmp))
        assertTrue(
            "Expected full-width open folder below workspace height to render frosted blur backdrop",
            hasNonZeroPixels(wideBmp),
        )

        shadowOf(Looper.getMainLooper()).idle()
        controller.detachOpenFolder(largeFolder)
        controller.detachOpenFolder(fullWidthFolder)
        shadowOf(Looper.getMainLooper()).idle()
    }
}

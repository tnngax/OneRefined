package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import com.example.hook.HomeDarkIconController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeDarkIconAdaptiveTest {

    private fun createForegroundBitmap(size: Int, color: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint().apply { this.color = color }
        // Standard adaptive icon inner safe logo centered inside 108dp canvas.
        val inset = (size * 0.25f).toInt()
        canvas.drawRect(inset.toFloat(), inset.toFloat(), (size - inset).toFloat(), (size - inset).toFloat(), paint)
        return bmp
    }

    private fun opaqueBounds(bmp: Bitmap): Rect {
        var minX = bmp.width
        var maxX = -1
        var minY = bmp.height
        var maxY = -1
        for (y in 0 until bmp.height) {
            for (x in 0 until bmp.width) {
                val px = bmp.getPixel(x, y)
                if (Color.red(px) > 150 && Color.green(px) < 80 && Color.blue(px) < 80) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return Rect(minX, minY, maxX + 1, maxY + 1)
    }

    @Test
    fun `adaptive icon foreground matches native bounds and keeps original color`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val size = 108
        val fgColor = Color.rgb(255, 40, 40)
        val fgBmp1 = createForegroundBitmap(size, fgColor)
        val fgBmp2 = createForegroundBitmap(size, fgColor)

        val incoming = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, fgBmp2),
        )
        val controller = HomeDarkIconController()
        controller.updateSettings(enabled = true)
        val view = ImageView(context)
        val resultDrawable = controller.transformDrawable(view, incoming) as? BitmapDrawable
        assertNotNull("Expected dark BitmapDrawable", resultDrawable)

        val controllerBmp = resultDrawable!!.bitmap
        val outSize = controllerBmp.width

        val fgProbe = ColorDrawable(Color.TRANSPARENT)
        val nativeDark = AdaptiveIconDrawable(
            ColorDrawable(HomeDarkIconController.DARK_PLATE_COLOR),
            BitmapDrawable(context.resources, fgBmp1),
        )
        val probeAdaptive = AdaptiveIconDrawable(ColorDrawable(Color.BLACK), fgProbe)
        probeAdaptive.setBounds(0, 0, outSize, outSize)
        println("NATIVE_FG_BOUNDS(outSize=$outSize)=${fgProbe.bounds}")

        nativeDark.setBounds(0, 0, outSize, outSize)
        val nativeRendered = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        nativeDark.draw(Canvas(nativeRendered))

        val expectedBounds = opaqueBounds(nativeRendered)
        val actualBounds = opaqueBounds(controllerBmp)

        assertEquals("Foreground bounds must match native AdaptiveIconDrawable", expectedBounds, actualBounds)
        assertEquals("Foreground color must remain untouched", fgColor, controllerBmp.getPixel(outSize / 2, outSize / 2))
        assertEquals(
            "Background plate must be #151515",
            HomeDarkIconController.DARK_PLATE_COLOR,
            controllerBmp.getPixel(outSize / 2, 10),
        )
    }

    @Test
    fun `non-adaptive bitmap and adaptive icon without foreground remain untouched at default`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = HomeDarkIconController()
        controller.updateSettings(enabled = true)
        val whiteBmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        whiteBmp.eraseColor(Color.WHITE)

        val bitmapResult = controller.transformBitmapIfNeeded(whiteBmp)
        assertSame("Non-adaptive bitmap must remain untouched", whiteBmp, bitmapResult)
        assertEquals(Color.WHITE, bitmapResult!!.getPixel(48, 48))

        val view = ImageView(context)
        val nonAdaptiveDrawable = BitmapDrawable(context.resources, whiteBmp)
        val drawableResult = controller.transformDrawable(view, nonAdaptiveDrawable)
        assertSame("Non-adaptive drawable must remain untouched", nonAdaptiveDrawable, drawableResult)

        val noForegroundAdaptive = AdaptiveIconDrawable(ColorDrawable(Color.WHITE), null)
        val noFgResult = controller.transformDrawable(view, noForegroundAdaptive)
        assertSame("Adaptive icon without foreground must remain untouched", noForegroundAdaptive, noFgResult)
    }

    @Test
    fun `doesBitmapMatchSample16 accepts same icon and rejects mismatched icon`() {
        val controller = HomeDarkIconController()
        val redBmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(240, 20, 20))
        }
        val blueBmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(20, 80, 240))
        }
        val redSample = IntArray(256) { Color.rgb(235, 25, 25) }
        assertTrue(controller.doesBitmapMatchSample16(redBmp, redSample))
        assertFalse(controller.doesBitmapMatchSample16(blueBmp, redSample))
    }

    @Test
    fun `darkenFolderPreviewBitmapIfLight leaves non-adaptive mini-icons untouched at default`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = HomeDarkIconController()
        val folderBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(folderBmp)
        val paint = Paint()
        // Unmatched non-adaptive white mini-icons and one already-dark mini-icon on transparent background.
        paint.color = Color.WHITE
        canvas.drawRect(10f, 10f, 40f, 40f, paint)
        canvas.drawRect(55f, 10f, 85f, 40f, paint)
        paint.color = HomeDarkIconController.DARK_PLATE_COLOR
        canvas.drawRect(10f, 55f, 40f, 85f, paint)

        assertNull(controller.darkenFolderPreviewBitmapIfLight(folderBmp))
        assertNull(controller.darkenFolderPreviewBitmapIfLight(folderBmp, context))

        // Single full-size icon must not be treated as a folder composite.
        val singleIcon = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        assertNull(controller.darkenFolderPreviewBitmapIfLight(singleIcon, context))
    }

    @Test
    fun `visual sample matching distinguishes padded 109x109 white-plate adaptive icons`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = HomeDarkIconController()
        controller.updateSettings(enabled = true)

        val redFg = createForegroundBitmap(108, Color.rgb(230, 30, 30))
        val blueFg = createForegroundBitmap(108, Color.rgb(30, 90, 235))
        val redApp = AdaptiveIconDrawable(ColorDrawable(Color.WHITE), BitmapDrawable(context.resources, redFg))
        val blueApp = AdaptiveIconDrawable(ColorDrawable(Color.WHITE), BitmapDrawable(context.resources, blueFg))

        val cnRed = android.content.ComponentName("com.example.red", "com.example.red.MainActivity")
        val cnBlue = android.content.ComponentName("com.example.blue", "com.example.blue.MainActivity")
        controller.registerVisualSampleForTests(HomeDarkIconController.ComponentEntry(cnRed, null), redApp)
        controller.registerVisualSampleForTests(HomeDarkIconController.ComponentEntry(cnBlue, null), blueApp)

        // Render a 109x109 FolderChild bitmap with 6px transparent padding for cnBlue.
        val paddedFolderChild = Bitmap.createBitmap(109, 109, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(paddedFolderChild)
        blueApp.setBounds(6, 6, 103, 103)
        blueApp.draw(canvas)

        val matched = controller.findAdaptiveEntryByVisualSample(context, paddedFolderChild)
        assertNotNull("Expected visual match for padded FolderChild icon", matched)
        assertEquals(cnBlue, matched!!.componentName)
    }

    @Test
    fun `finder converts adaptive suggestion icon to #151515 plate while leaving non-adaptive shortcuts and monochrome chrome untouched`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val darkController = HomeDarkIconController().apply { updateSettings(enabled = true) }
        val finderController = com.example.hook.HomeFinderIconController(darkController)

        val gestureRoot = android.widget.FrameLayout(context)
        finderController.setTargetClasses(
            gestureControlClass = gestureRoot.javaClass,
            searchRecyclerClass = null,
        )

        fun makePlateCircleIcon(size: Int, plateColor: Int, fgColor: Int): Bitmap {
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val r = size * 0.46f
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = plateColor }
            c.drawCircle(size / 2f, size / 2f, r, p)
            p.color = fgColor
            val inset = size * 0.30f
            c.drawRect(inset, inset, size - inset, size - inset, p)
            return bmp
        }

        // Emulate "Tìm kiếm và đề xuất cài đặt" Settings suggestion card icon backed by an AdaptiveIconDrawable
        val settingsCard = android.widget.LinearLayout(context)
        val settingsIconView = ImageView(context).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(60, 60)
        }
        settingsCard.addView(settingsIconView)
        gestureRoot.addView(settingsCard)

        // Emulate non-adaptive directory shortcut icons ("Tải về", "Ảnh chụp màn hình") with no adaptive match
        val shortcutsCard = android.widget.LinearLayout(context)
        val downloadsIconView = ImageView(context).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(64, 64)
        }
        val screenshotsIconView = ImageView(context).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(64, 64)
        }
        shortcutsCard.addView(downloadsIconView)
        shortcutsCard.addView(screenshotsIconView)
        gestureRoot.addView(shortcutsCard)

        // Emulate monochrome outline UI chrome icon (thin grey stroke, mostly transparent)
        val chromeBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            val c = Canvas(this)
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(180, 180, 180)
                style = Paint.Style.STROKE
                strokeWidth = 3f
            }
            c.drawCircle(32f, 32f, 20f, strokePaint)
        }
        val chromeIconView = ImageView(context).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(64, 64)
        }
        gestureRoot.addView(chromeIconView)

        val settingsAdaptive = AdaptiveIconDrawable(
            ColorDrawable(Color.rgb(45, 110, 240)),
            BitmapDrawable(context.resources, createForegroundBitmap(108, Color.WHITE)),
        )
        val downloadsBmp = makePlateCircleIcon(64, Color.rgb(245, 170, 20), Color.WHITE)
        val screenshotsBmp = makePlateCircleIcon(64, Color.rgb(235, 55, 115), Color.WHITE)
        val rawDownloads = BitmapDrawable(context.resources, downloadsBmp)
        val rawScreenshots = BitmapDrawable(context.resources, screenshotsBmp)

        val darkSettings = finderController.onImageViewSetDrawable(
            settingsIconView,
            settingsAdaptive,
        ) as? BitmapDrawable
        val returnedDownloads = finderController.onImageViewSetDrawable(
            downloadsIconView,
            rawDownloads,
        )
        val returnedScreenshots = finderController.onImageViewSetDrawable(
            screenshotsIconView,
            rawScreenshots,
        )

        assertTrue("Adaptive Settings icon in Finder suggestion must be darkened", darkController.isDarkIconDrawable(darkSettings))
        val darkBmp = darkSettings!!.bitmap
        val platePx = darkBmp.getPixel(darkBmp.width / 2, 10)
        assertEquals("Settings outer plate must be #151515", HomeDarkIconController.DARK_PLATE_COLOR, platePx)
        val centerPx = darkBmp.getPixel(darkBmp.width / 2, darkBmp.height / 2)
        assertEquals("Settings foreground must stay bright white", Color.WHITE, centerPx)

        assertSame("Non-adaptive Downloads shortcut must remain untouched at default", rawDownloads, returnedDownloads)
        assertSame("Non-adaptive Screenshots shortcut must remain untouched at default", rawScreenshots, returnedScreenshots)

        val rawChrome = BitmapDrawable(context.resources, chromeBmp)
        val returnedChrome = finderController.onImageViewSetDrawable(chromeIconView, rawChrome)
        assertSame("Monochrome outline UI chrome must remain untouched", rawChrome, returnedChrome)
    }

    @Test
    fun `unmatched flattened icon stays untouched while matched adaptive visual entry converts plate to #151515`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = HomeDarkIconController().apply { updateSettings(enabled = true) }

        val unmatchedBmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
            val canvas = Canvas(this)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.color = Color.WHITE
            canvas.drawRoundRect(4f, 4f, 92f, 92f, 20f, 20f, p)
            p.color = Color.rgb(230, 35, 35)
            canvas.drawRoundRect(24f, 24f, 72f, 72f, 10f, 10f, p)
            p.color = Color.WHITE
            canvas.drawRect(40f, 40f, 56f, 56f, p)
        }

        // Without any matching AdaptiveIconDrawable, both direct bitmap and drawable paths stay untouched.
        assertSame(unmatchedBmp, controller.transformBitmapIfNeeded(unmatchedBmp, context))
        val rawUnmatched = BitmapDrawable(context.resources, unmatchedBmp)
        assertSame(rawUnmatched, controller.transformDrawable(ImageView(context), rawUnmatched))

        // Register a matching AdaptiveIconDrawable for an installed package; flattened copy now converts via adaptive layers.
        val fgBmp = Bitmap.createBitmap(108, 108, Bitmap.Config.ARGB_8888).apply {
            val c = Canvas(this)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.color = Color.rgb(230, 35, 35)
            c.drawRoundRect(27f, 27f, 81f, 81f, 10f, 10f, p)
            p.color = Color.WHITE
            c.drawRect(45f, 45f, 63f, 63f, p)
        }
        val adaptiveApp = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, fgBmp),
        )
        val cnApp = android.content.ComponentName("com.example.layered", "com.example.layered.Main")
        val pmShadow = org.robolectric.Shadows.shadowOf(context.packageManager)
        val appInfo = android.content.pm.ApplicationInfo().apply { packageName = cnApp.packageName }
        val actInfo = android.content.pm.ActivityInfo().apply {
            packageName = cnApp.packageName
            name = cnApp.className
            applicationInfo = appInfo
        }
        pmShadow.installPackage(android.content.pm.PackageInfo().apply {
            packageName = cnApp.packageName
            applicationInfo = appInfo
            activities = arrayOf(actInfo)
        })
        pmShadow.setApplicationIcon(cnApp.packageName, adaptiveApp)
        controller.registerVisualSampleForTests(HomeDarkIconController.ComponentEntry(cnApp, null), adaptiveApp)

        val flattened = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        adaptiveApp.setBounds(0, 0, 96, 96)
        adaptiveApp.draw(Canvas(flattened))

        val dark = controller.transformBitmapIfNeeded(flattened, context)
        assertNotNull(dark)
        assertTrue("Expected flattened adaptive icon to be converted", dark !== flattened)
        assertEquals(HomeDarkIconController.DARK_PLATE_COLOR, dark!!.getPixel(6, 48))
        val redPx = dark.getPixel(30, 48)
        assertTrue("Red foreground ring must stay red ($redPx)", Color.red(redPx) > 200 && Color.green(redPx) < 60)
        assertEquals("Enclosed white detail must stay white", Color.WHITE, dark.getPixel(48, 48))
    }

    @Test
    fun `visual sample matching recognizes 30x30 shifted white-plate mini-icons accurately`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = HomeDarkIconController().apply { updateSettings(enabled = true) }

        fun makeStrikeIcon(stripeColor: Int, horizontal: Boolean): AdaptiveIconDrawable {
            val fg = Bitmap.createBitmap(108, 108, Bitmap.Config.ARGB_8888)
            val c = Canvas(fg)
            val p = Paint().apply { color = stripeColor }
            if (horizontal) {
                c.drawRect(24f, 44f, 84f, 64f, p)
            } else {
                c.drawRect(44f, 24f, 64f, 84f, p)
            }
            return AdaptiveIconDrawable(ColorDrawable(Color.WHITE), BitmapDrawable(context.resources, fg))
        }

        val cnHorizGreen = android.content.ComponentName("com.example.horiz", "com.example.horiz.MainActivity")
        val cnVertRed = android.content.ComponentName("com.example.vert", "com.example.vert.MainActivity")
        val hIcon = makeStrikeIcon(Color.rgb(30, 175, 70), horizontal = true)
        val vIcon = makeStrikeIcon(Color.rgb(225, 45, 45), horizontal = false)
        controller.registerVisualSampleForTests(HomeDarkIconController.ComponentEntry(cnHorizGreen, null), hIcon)
        controller.registerVisualSampleForTests(HomeDarkIconController.ComponentEntry(cnVertRed, null), vIcon)

        // Render cnHorizGreen into a tiny 30x30 bitmap with 1px shift + 2px padding (simulating FolderChild).
        val mini = Bitmap.createBitmap(30, 30, Bitmap.Config.ARGB_8888)
        val c = Canvas(mini)
        hIcon.setBounds(3, 2, 29, 28)
        hIcon.draw(c)

        val matched = controller.findAdaptiveEntryByVisualSample(context, mini)
        assertNotNull("Expected visual match for 30x30 shifted mini-icon", matched)
        assertEquals(cnHorizGreen, matched!!.componentName)
    }

    @Test
    fun `closed folder composite converts white and colored adaptive mini-icons to #151515 plate while keeping dark icon`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = HomeDarkIconController().apply { updateSettings(enabled = true) }

        val whiteFg = Bitmap.createBitmap(108, 108, Bitmap.Config.ARGB_8888).apply {
            val c = Canvas(this)
            c.drawRect(36f, 36f, 72f, 72f, Paint().apply { color = Color.rgb(225, 40, 40) })
        }
        val whitePlateApp = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, whiteFg),
        )
        val purpleFg = Bitmap.createBitmap(108, 108, Bitmap.Config.ARGB_8888).apply {
            val c = Canvas(this)
            c.drawRect(36f, 36f, 72f, 72f, Paint().apply { color = Color.WHITE })
        }
        val purplePlateApp = AdaptiveIconDrawable(
            ColorDrawable(Color.rgb(90, 45, 140)),
            BitmapDrawable(context.resources, purpleFg),
        )

        val cnWhite = android.content.ComponentName("com.example.yt", "com.example.yt.Main")
        val cnPurple = android.content.ComponentName("com.example.radio", "com.example.radio.Main")
        val pmShadow = org.robolectric.Shadows.shadowOf(context.packageManager)
        val appInfoWhite = android.content.pm.ApplicationInfo().apply {
            packageName = cnWhite.packageName
        }
        val appInfoPurple = android.content.pm.ApplicationInfo().apply {
            packageName = cnPurple.packageName
        }
        val aiWhite = android.content.pm.ActivityInfo().apply {
            packageName = cnWhite.packageName
            name = cnWhite.className
            applicationInfo = appInfoWhite
        }
        val aiPurple = android.content.pm.ActivityInfo().apply {
            packageName = cnPurple.packageName
            name = cnPurple.className
            applicationInfo = appInfoPurple
        }
        pmShadow.installPackage(android.content.pm.PackageInfo().apply {
            packageName = cnWhite.packageName
            applicationInfo = appInfoWhite
            activities = arrayOf(aiWhite)
        })
        pmShadow.installPackage(android.content.pm.PackageInfo().apply {
            packageName = cnPurple.packageName
            applicationInfo = appInfoPurple
            activities = arrayOf(aiPurple)
        })
        pmShadow.setApplicationIcon(cnWhite.packageName, whitePlateApp)
        pmShadow.setApplicationIcon(cnPurple.packageName, purplePlateApp)

        controller.registerVisualSampleForTests(HomeDarkIconController.ComponentEntry(cnWhite, null), whitePlateApp)
        controller.registerVisualSampleForTests(HomeDarkIconController.ComponentEntry(cnPurple, null), purplePlateApp)

        val composite = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(composite)
        // Top-left: white plate + red center mini-icon (40x40)
        whitePlateApp.setBounds(10, 10, 50, 50)
        whitePlateApp.draw(canvas)
        // Top-right: deep purple plate + white center mini-icon (40x40)
        purplePlateApp.setBounds(64, 10, 104, 50)
        purplePlateApp.draw(canvas)
        // Bottom-left: already-dark #151515 plate + white center mini-icon (40x40)
        val p = Paint()
        p.color = HomeDarkIconController.DARK_PLATE_COLOR
        canvas.drawRect(10f, 64f, 50f, 104f, p)
        p.color = Color.WHITE
        canvas.drawRect(24f, 78f, 36f, 90f, p)
        // Bottom-right: unmatched non-adaptive yellow mini-icon (40x40) must remain default
        val nonAdaptiveYellow = Color.rgb(255, 210, 40)
        p.color = nonAdaptiveYellow
        canvas.drawRect(64f, 64f, 104f, 104f, p)

        val darkened = controller.darkenFolderPreviewBitmapIfLight(composite, context)
        assertNotNull("Expected folder composite to convert light/colored adaptive islands", darkened)

        // Top-left adaptive replacement: outer border must be #151515 and red center preserved.
        assertEquals(HomeDarkIconController.DARK_PLATE_COLOR, darkened!!.getPixel(13, 30))
        val ytCenter = darkened.getPixel(30, 30)
        assertTrue("Center foreground should keep vivid red ($ytCenter)", Color.red(ytCenter) > 190 && Color.green(ytCenter) < 70)

        // Top-right deep purple replacement: outer border must be #151515 and center stays bright white.
        assertEquals(HomeDarkIconController.DARK_PLATE_COLOR, darkened.getPixel(67, 30))
        val radioCenter = darkened.getPixel(84, 30)
        assertTrue("Center foreground should stay bright white ($radioCenter)", Color.red(radioCenter) > 220 && Color.green(radioCenter) > 220 && Color.blue(radioCenter) > 220)

        // Bottom-left already-dark icon untouched.
        assertEquals(HomeDarkIconController.DARK_PLATE_COLOR, darkened.getPixel(12, 84))
        assertEquals(Color.WHITE, darkened.getPixel(30, 84))

        // Bottom-right non-adaptive mini-icon untouched at default.
        assertEquals(nonAdaptiveYellow, darkened.getPixel(84, 84))
    }

    @Test
    fun `finder skips AppWidgetHostView ImageViews even inside GestureControlView container`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val darkController = HomeDarkIconController().apply { updateSettings(enabled = true) }
        val finderController = com.example.hook.HomeFinderIconController(darkController)

        val gestureRoot = android.widget.FrameLayout(context)
        finderController.setTargetClasses(
            gestureControlClass = gestureRoot.javaClass,
            searchRecyclerClass = null,
        )

        val widgetHost = android.appwidget.AppWidgetHostView(context)
        val weatherIcon = ImageView(context).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(96, 96)
        }
        widgetHost.addView(weatherIcon)
        gestureRoot.addView(widgetHost)

        val suggestRow = android.widget.LinearLayout(context)
        val shortcutIcon = ImageView(context).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(96, 96)
        }
        suggestRow.addView(shortcutIcon)
        gestureRoot.addView(suggestRow)

        val weatherBmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(255, 210, 60))
        }
        val weatherDrawable = AdaptiveIconDrawable(
            ColorDrawable(Color.rgb(255, 210, 60)),
            BitmapDrawable(context.resources, createForegroundBitmap(108, Color.WHITE)),
        )
        val returnedWidgetDrawable = finderController.onImageViewSetDrawable(weatherIcon, weatherDrawable)
        assertSame("Widget ImageView drawable must never be darkened", weatherDrawable, returnedWidgetDrawable)

        val returnedWidgetBmp = finderController.onImageViewSetBitmap(weatherIcon, weatherBmp)
        assertSame("Widget ImageView bitmap must never be darkened", weatherBmp, returnedWidgetBmp)

        val shortcutDrawable = AdaptiveIconDrawable(
            ColorDrawable(Color.rgb(45, 110, 240)),
            BitmapDrawable(context.resources, createForegroundBitmap(108, Color.WHITE)),
        )
        val returnedShortcutDrawable = finderController.onImageViewSetDrawable(shortcutIcon, shortcutDrawable)
        assertTrue(
            "Genuine Finder adaptive shortcut icon inside GestureControlView should still be darkened",
            darkController.isDarkIconDrawable(returnedShortcutDrawable),
        )
    }

    @Test
    fun `work profile corner badge keeps original appearance on dark adaptive base and non-adaptive stays untouched`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = HomeDarkIconController().apply { updateSettings(enabled = true) }

        val size = 108
        val fgColor = Color.rgb(40, 130, 240)
        val adaptiveBase = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, createForegroundBitmap(size, fgColor)),
        )

        val badgeColor = Color.rgb(25, 118, 210)
        val workBadgeBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            val c = Canvas(this)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            // White circular badge in the bottom-right corner with a briefcase mark in the center.
            p.color = Color.WHITE
            c.drawCircle(84f, 84f, 18f, p)
            p.color = badgeColor
            c.drawRect(78f, 80f, 90f, 88f, p)
        }
        val badgedAdaptive = android.graphics.drawable.LayerDrawable(
            arrayOf(
                adaptiveBase,
                BitmapDrawable(context.resources, workBadgeBmp),
            ),
        )

        val view = ImageView(context)
        val result = controller.transformDrawable(view, badgedAdaptive) as? BitmapDrawable
        assertNotNull("Expected darkened base with preserved Work badge", result)
        val outBmp = result!!.bitmap
        val outSize = outBmp.width
        val scale = outSize.toFloat() / size.toFloat()

        assertEquals(
            "Base adaptive plate should still be darkened to #151515",
            HomeDarkIconController.DARK_PLATE_COLOR,
            outBmp.getPixel(outSize / 2, (10 * scale).toInt()),
        )
        assertEquals(
            "Base adaptive foreground should keep original color",
            fgColor,
            outBmp.getPixel(outSize / 2, outSize / 2),
        )
        assertEquals(
            "Work profile badge white ring must remain original white",
            Color.WHITE,
            outBmp.getPixel((72 * scale).toInt(), (84 * scale).toInt()),
        )
        assertEquals(
            "Work profile badge briefcase mark must keep original color",
            badgeColor,
            outBmp.getPixel((84 * scale).toInt(), (84 * scale).toInt()),
        )

        // Non-adaptive badged icon must remain completely untouched.
        val nonAdaptiveBase = BitmapDrawable(
            context.resources,
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) },
        )
        val badgedNonAdaptive = android.graphics.drawable.LayerDrawable(
            arrayOf(
                nonAdaptiveBase,
                BitmapDrawable(context.resources, workBadgeBmp),
            ),
        )
        val nonAdaptiveResult = controller.transformDrawable(view, badgedNonAdaptive)
        assertSame("Non-adaptive Work-badged shortcut must stay completely untouched", badgedNonAdaptive, nonAdaptiveResult)
    }
}

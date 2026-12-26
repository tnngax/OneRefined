package com.example

import android.app.Activity
import android.appwidget.AppWidgetHostView
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.example.hook.HomeDarkIconController
import com.example.hook.HomeDarkIconDiskCache
import com.example.hook.HomeWidgetPickerIconController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeDarkIconCacheAndWidgetPickerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HomeDarkIconDiskCache().clearAll(context)
    }

    @After
    fun tearDown() {
        HomeDarkIconDiskCache().clearAll(context)
    }

    private fun createForegroundBitmap(size: Int, color: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint().apply { this.color = color }
        val inset = (size * 0.25f).toInt()
        canvas.drawRect(
            inset.toFloat(),
            inset.toFloat(),
            (size - inset).toFloat(),
            (size - inset).toFloat(),
            paint,
        )
        return bmp
    }

    private fun createSquarePlateBitmap(size: Int, plateColor: Int, centerColor: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(plateColor)
        val paint = Paint().apply { this.color = centerColor }
        val inset = (size * 0.28f).toInt()
        canvas.drawRect(
            inset.toFloat(),
            inset.toFloat(),
            (size - inset).toFloat(),
            (size - inset).toFloat(),
            paint,
        )
        return bmp
    }

    private fun createSample16(color: Int): IntArray = IntArray(256) { color }

    private fun installFakeAdaptiveApp(
        pkg: String,
        cls: String,
        label: String,
        lastUpdateTime: Long,
        icon: AdaptiveIconDrawable,
    ): ComponentName {
        val cn = ComponentName(pkg, cls)
        val pm = shadowOf(context.packageManager)
        val pkgInfo = PackageInfo().apply {
            packageName = pkg
            this.lastUpdateTime = lastUpdateTime
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                name = label
            }
        }
        pm.installPackage(pkgInfo)
        val resolveInfo = ResolveInfo().apply {
            nonLocalizedLabel = label
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = cls
                nonLocalizedLabel = label
                applicationInfo = pkgInfo.applicationInfo
            }
        }
        pm.addResolveInfoForIntent(
            android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER),
            resolveInfo,
        )
        pm.setApplicationIcon(pkg, icon)
        return cn
    }

    private class FakeWidgetListContainer(context: Context) : LinearLayout(context)
    private class FakeListHeaderContainer(context: Context) : LinearLayout(context)

    @Test
    fun `disk cache persists darkened adaptive icon across fresh controller instances`() {
        val fgColor = Color.rgb(20, 180, 90)
        val incoming = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, createForegroundBitmap(108, fgColor)),
        )

        val controller1 = HomeDarkIconController()
        controller1.updateSettings(enabled = true)
        val firstResult = controller1.transformDrawable(ImageView(context), incoming) as? BitmapDrawable
        assertNotNull("Expected darkened bitmap drawable from controller 1", firstResult)
        assertEquals(
            HomeDarkIconController.DARK_PLATE_COLOR,
            firstResult!!.bitmap.getPixel(firstResult.bitmap.width / 2, 10),
        )
        controller1.flushDiskCacheForTests()

        val cacheDir = controller1.getDiskCacheDirForTests(context)
        assertNotNull("Cache directory should exist", cacheDir)
        val cacheFiles = cacheDir!!.listFiles()?.filter { it.isFile && it.name.endsWith(".png") }.orEmpty()
        assertTrue("Expected at least one persisted dark icon PNG file", cacheFiles.isNotEmpty())

        // Fresh controller with completely empty in-memory caches.
        val controller2 = HomeDarkIconController()
        controller2.updateSettings(enabled = true)
        val incoming2 = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, createForegroundBitmap(108, fgColor)),
        )
        val secondResult = controller2.transformDrawable(ImageView(context), incoming2) as? BitmapDrawable
        assertNotNull("Expected darkened bitmap drawable from controller 2", secondResult)
        assertEquals(
            "Disk-cached dark plate color must match #151515",
            HomeDarkIconController.DARK_PLATE_COLOR,
            secondResult!!.bitmap.getPixel(secondResult.bitmap.width / 2, 10),
        )
        assertEquals(
            "Disk-cached foreground color must remain intact",
            fgColor,
            secondResult.bitmap.getPixel(secondResult.bitmap.width / 2, secondResult.bitmap.height / 2),
        )
    }

    @Test
    fun `disk cache persists component entry and invalidates on update time change`() {
        val diskCache = HomeDarkIconDiskCache()
        val key = "com.example.demo/.Main@0#128"
        val sample = createSample16(Color.argb(255, 220, 40, 40))
        val darkBmp = createSquarePlateBitmap(128, HomeDarkIconController.DARK_PLATE_COLOR, Color.rgb(220, 40, 40))

        diskCache.writeComponentAsync(
            context = context,
            componentKey = key,
            lastUpdateTime = 1000L,
            bitmap = darkBmp,
            isAdaptive = true,
            sample16 = sample,
        )
        diskCache.flushForTests()

        val hit = diskCache.readComponent(context, key, expectedUpdateTime = 1000L)
        assertNotNull("Expected disk hit for matching lastUpdateTime", hit)
        assertTrue(hit!!.isAdaptive)
        assertNotNull(hit.bitmap)
        assertEquals(HomeDarkIconController.DARK_PLATE_COLOR, hit.bitmap!!.getPixel(10, 10))
        assertEquals(sample[0], hit.sample16!![0])

        val stale = diskCache.readComponent(context, key, expectedUpdateTime = 2000L)
        assertTrue("Expected cache miss when lastUpdateTime changed", stale == null)

        // Persist confirmed non-adaptive decision too.
        val nonAdaptiveKey = "com.example.legacy/.Main@0#128"
        diskCache.writeComponentAsync(
            context = context,
            componentKey = nonAdaptiveKey,
            lastUpdateTime = 500L,
            bitmap = null,
            isAdaptive = false,
            sample16 = null,
        )
        diskCache.flushForTests()
        val nonAdaptiveHit = diskCache.readComponent(context, nonAdaptiveKey, expectedUpdateTime = 500L)
        assertNotNull("Expected persisted non-adaptive decision", nonAdaptiveHit)
        assertFalse(nonAdaptiveHit!!.isAdaptive)
        assertTrue(nonAdaptiveHit.bitmap == null)
    }

    @Test
    fun `disk cache persists visual samples index across restart`() {
        val diskCache = HomeDarkIconDiskCache()
        val cn = ComponentName("com.example.visual", "com.example.visual.MainActivity")
        val sample = createSample16(Color.argb(255, 30, 120, 250))

        diskCache.writeVisualSamplesAsync(
            context = context,
            samples = listOf(
                HomeDarkIconDiskCache.PersistedVisualSample(cn, null, sample),
            ),
        )
        diskCache.flushForTests()

        val restored = diskCache.readVisualSamples(context)
        assertNotNull(restored)
        assertEquals(1, restored!!.size)
        assertEquals(cn, restored[0].componentName)
        assertEquals(sample[128], restored[0].sample16[128])
    }

    @Test
    fun `widget picker darkens only adaptive app header icons and restores on toggle off`() {
        val fgColor = Color.rgb(255, 90, 20)
        val adaptiveIcon = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, createForegroundBitmap(108, fgColor)),
        )
        val darkController = HomeDarkIconController().apply { updateSettings(enabled = true) }
        val pickerController = HomeWidgetPickerIconController(darkController).apply {
            setTargetClasses(
                widgetListContainerClass = FakeWidgetListContainer::class.java,
                listHeaderContainerClass = FakeListHeaderContainer::class.java,
            )
        }

        val listContainer = FakeWidgetListContainer(context)
        val headerRow = FakeListHeaderContainer(context)
        val appIconView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(48, 48)
        }
        val appTitle = TextView(context).apply { text = "Sample App" }
        val widgetCount = TextView(context).apply { text = "3" }
        val nonAdaptiveIconView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(48, 48)
        }
        val widePreviewView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(180, 96)
        }
        val tintedChromeView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(32, 32)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        }
        val hostView = AppWidgetHostView(context)
        val hostIconView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(48, 48)
        }
        hostView.addView(hostIconView)

        headerRow.addView(appIconView)
        headerRow.addView(appTitle)
        headerRow.addView(widgetCount)
        headerRow.addView(nonAdaptiveIconView)
        headerRow.addView(tintedChromeView)
        listContainer.addView(headerRow)
        listContainer.addView(widePreviewView)
        listContainer.addView(hostView)
        Robolectric.buildActivity(Activity::class.java).setup().get().setContentView(listContainer)

        // 1. Adaptive app header icon is darkened.
        val darkened = pickerController.onImageViewSetDrawable(appIconView, adaptiveIcon)
        assertNotNull(darkened)
        assertTrue("Expected DarkIconBitmapDrawable for widget picker header icon", darkController.isDarkIconDrawable(darkened))
        val darkBmp = (darkened as BitmapDrawable).bitmap
        assertEquals(HomeDarkIconController.DARK_PLATE_COLOR, darkBmp.getPixel(darkBmp.width / 2, 10))
        assertEquals(fgColor, darkBmp.getPixel(darkBmp.width / 2, darkBmp.height / 2))
        appIconView.setImageDrawable(darkened)

        // 2. Non-adaptive icon remains untouched.
        val nonAdaptive = BitmapDrawable(
            context.resources,
            createSquarePlateBitmap(48, Color.WHITE, Color.BLUE),
        )
        assertSame(nonAdaptive, pickerController.onImageViewSetDrawable(nonAdaptiveIconView, nonAdaptive))

        // 3. Wide widget preview thumbnail remains untouched.
        val widePreview = BitmapDrawable(
            context.resources,
            Bitmap.createBitmap(200, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) },
        )
        assertSame(widePreview, pickerController.onImageViewSetDrawable(widePreviewView, widePreview))

        // 4. Tinted chrome glyph remains untouched.
        val chromeAdaptive = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, createForegroundBitmap(108, Color.GRAY)),
        )
        assertSame(chromeAdaptive, pickerController.onImageViewSetDrawable(tintedChromeView, chromeAdaptive))

        // 5. ImageView inside AppWidgetHostView remains untouched.
        val hostAdaptive = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, createForegroundBitmap(108, Color.CYAN)),
        )
        assertSame(hostAdaptive, pickerController.onImageViewSetDrawable(hostIconView, hostAdaptive))

        // 6. Toggling dark icons off restores the original raw drawable.
        darkController.updateSettings(enabled = false)
        pickerController.onDarkIconsChanged()
        shadowOf(Looper.getMainLooper()).idle()
        assertSame("Expected original icon to be restored when dark icons are disabled", adaptiveIcon, appIconView.drawable)
    }

    @Test
    fun `widget picker dispatchDraw darkens pre-bound adaptive header icons`() {
        val fgColor = Color.rgb(30, 140, 255)
        val adaptiveIcon = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, createForegroundBitmap(108, fgColor)),
        )
        val darkController = HomeDarkIconController().apply { updateSettings(enabled = true) }
        val pickerController = HomeWidgetPickerIconController(darkController).apply {
            setTargetClasses(widgetListContainerClass = FakeWidgetListContainer::class.java)
        }

        val container = FakeWidgetListContainer(context)
        val headerRow = FakeListHeaderContainer(context)
        val appIconView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(48, 48)
            setImageDrawable(adaptiveIcon)
        }
        headerRow.addView(appIconView)
        container.addView(headerRow)
        Robolectric.buildActivity(Activity::class.java).setup().get().setContentView(container)

        assertTrue(pickerController.onDispatchDraw(container))
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(
            "Expected dispatchDraw scan to darken pre-bound adaptive icon",
            darkController.isDarkIconDrawable(appIconView.drawable),
        )
    }

    @Test
    fun `widget picker resolves flattened icon using sibling app name inside multi-view header row`() {
        val fgColor = Color.rgb(180, 40, 220)
        val adaptiveIcon = AdaptiveIconDrawable(
            ColorDrawable(Color.WHITE),
            BitmapDrawable(context.resources, createForegroundBitmap(108, fgColor)),
        )
        installFakeAdaptiveApp(
            pkg = "com.example.widgetrowapp",
            cls = "com.example.widgetrowapp.MainActivity",
            label = "WidgetRowApp",
            lastUpdateTime = 1234L,
            icon = adaptiveIcon,
        )
        val flattened = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        adaptiveIcon.setBounds(0, 0, 96, 96)
        adaptiveIcon.draw(Canvas(flattened))

        val darkController = HomeDarkIconController().apply { updateSettings(enabled = true) }
        val pickerController = HomeWidgetPickerIconController(darkController).apply {
            setTargetClasses(
                widgetListContainerClass = FakeWidgetListContainer::class.java,
                listHeaderContainerClass = FakeListHeaderContainer::class.java,
            )
        }

        val container = FakeWidgetListContainer(context)
        val headerRow = FakeListHeaderContainer(context)
        val iconView = ImageView(context).apply { layoutParams = LinearLayout.LayoutParams(48, 48) }
        val titleView = TextView(context).apply { text = "WidgetRowApp" }
        val countView = TextView(context).apply { text = "2" }
        val arrowView = ImageView(context).apply { layoutParams = LinearLayout.LayoutParams(24, 24) }
        headerRow.addView(iconView)
        headerRow.addView(titleView)
        headerRow.addView(countView)
        headerRow.addView(arrowView)
        container.addView(headerRow)

        val result = pickerController.onImageViewSetDrawable(iconView, BitmapDrawable(context.resources, flattened))
        assertTrue(
            "Expected flattened widget picker header icon to resolve via sibling app name",
            darkController.isDarkIconDrawable(result),
        )
    }
}

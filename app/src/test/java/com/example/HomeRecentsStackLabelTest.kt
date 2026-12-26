package com.example

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import com.example.hook.HomeDarkIconController
import com.example.hook.HomeRecentsStackController
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HomeRecentsStackLabelTest {

    private class FakeTaskSceneView(context: Context) : View(context)
    private class FakeTaskIconView(context: Context) : ImageView(context)
    private class FakeTaskListContainerView(context: Context) : FrameLayout(context) {
        override fun getWindowVisibility(): Int = View.VISIBLE
    }

    private class FakeTaskKey(
        @Suppress("unused") val baseIntent: Intent,
    )

    private class FakeTask(
        @Suppress("unused") val key: FakeTaskKey,
    )

    private class FakeTaskData(
        @Suppress("unused") val tasks: List<FakeTask>,
    )

    private class FakeTaskCardView(
        context: Context,
        @Suppress("unused") var taskData: FakeTaskData? = null,
    ) : FrameLayout(context)

    private class FakeLiveData<T>(private val value: T) {
        @Suppress("unused")
        fun getValue(): T = value
    }

    private fun installFakeApp(context: Context, pkg: String, label: String) {
        val pmShadow = Shadows.shadowOf(context.packageManager)
        val appInfo = ApplicationInfo().apply {
            packageName = pkg
            nonLocalizedLabel = label
        }
        pmShadow.installPackage(
            PackageInfo().apply {
                packageName = pkg
                applicationInfo = appInfo
            },
        )
    }

    private fun attachCardIntoRecents(
        context: Context,
        controller: HomeRecentsStackController,
        card: FakeTaskCardView,
        iconView: FakeTaskIconView,
    ): FakeTaskListContainerView {
        val activityController = Robolectric.buildActivity(android.app.Activity::class.java).create()
        val activity = activityController.get()

        val container = FakeTaskListContainerView(context)
        val listGroup = FrameLayout(context)
        container.addView(listGroup, FrameLayout.LayoutParams(1080, 2200))

        val sceneView = FakeTaskSceneView(context)
        card.addView(iconView, FrameLayout.LayoutParams(120, 120))
        card.addView(sceneView, FrameLayout.LayoutParams(720, 1400))
        listGroup.addView(card, FrameLayout.LayoutParams(720, 1600))

        activity.setContentView(container)
        activityController.start().resume().visible()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2200, View.MeasureSpec.EXACTLY),
        )
        container.layout(0, 0, 1080, 2200)
        listGroup.layout(0, 0, 1080, 2200)
        card.layout(180, 200, 900, 1800)
        sceneView.layout(0, 160, 720, 1560)
        iconView.layout(0, 20, 120, 140)

        controller.setTargetClasses(
            taskListContainerClass = FakeTaskListContainerView::class.java,
            taskSceneViewClass = FakeTaskSceneView::class.java,
            taskIconViewClass = FakeTaskIconView::class.java,
        )
        controller.updateSettings(stackEnabled = true)
        return container
    }

    @Test
    fun `card with combined App Activity contentDescription resolves single PackageManager app label`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        installFakeApp(context, "com.android.settings", "Cài đặt")

        val darkController = HomeDarkIconController().apply { updateSettings(enabled = false) }
        val controller = HomeRecentsStackController(darkController)

        val taskData = FakeTaskData(
            tasks = listOf(
                FakeTask(
                    FakeTaskKey(
                        Intent().setComponent(
                            ComponentName(
                                "com.android.settings",
                                "com.android.settings.applications.InstalledAppDetails",
                            ),
                        ),
                    ),
                ),
            ),
        )
        val card = FakeTaskCardView(context, taskData).apply {
            contentDescription = "Cài đặt Thông tin ứng dụng"
        }
        val iconView = FakeTaskIconView(context).apply {
            setImageDrawable(ColorDrawable(Color.BLUE))
        }

        val container = attachCardIntoRecents(context, controller, card, iconView)
        org.junit.Assert.assertTrue("container.isShown", container.isShown)
        assertEquals("container.windowVisibility", View.VISIBLE, container.windowVisibility)
        assertEquals("com.android.settings", controller.extractPackageName(card))

        val handled = controller.onDispatchDraw(container)
        org.junit.Assert.assertTrue("onDispatchDraw handled", handled)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        controller.awaitLabelExecutorForTests()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Cài đặt", controller.getResolvedHeaderLabelForTests(card))
    }

    @Test
    fun `fallback label strips trailing activity name when package extraction is unavailable`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        installFakeApp(context, "com.android.settings", "Cài đặt")
        installFakeApp(context, "com.google.android.apps.maps", "Google Maps")
        installFakeApp(context, "com.google.android.googlequicksearchbox", "Google")

        val controller = HomeRecentsStackController(HomeDarkIconController())

        assertEquals(
            "Cài đặt",
            controller.sanitizeFallbackLabelForTests("Cài đặt Thông tin ứng dụng", context),
        )
        assertEquals(
            "Google Maps",
            controller.sanitizeFallbackLabelForTests("Google Maps", context),
        )
        assertEquals(
            "Google Maps",
            controller.sanitizeFallbackLabelForTests("Google Maps Chỉ đường", context),
        )
        assertEquals(
            "Cài đặt",
            controller.sanitizeFallbackLabelForTests("Cài đặt, Tùy chọn chuyên sâu", context),
        )
    }

    @Test
    fun `extractPackageName unwraps tag List LiveData and String package fields`() {
        val controller = HomeRecentsStackController(HomeDarkIconController())
        val context = ApplicationProvider.getApplicationContext<Context>()

        val taggedView = View(context).apply {
            tag = FakeLiveData(
                FakeTaskData(
                    listOf(
                        FakeTask(
                            FakeTaskKey(
                                Intent().setComponent(ComponentName("com.example.demo", "com.example.demo.Sub")),
                            ),
                        ),
                    ),
                ),
            )
        }
        assertEquals("com.example.demo", controller.extractPackageName(taggedView))

        val pkgFieldHolder = object {
            @Suppress("unused")
            val packageName: String = "com.example.notes"
        }
        assertEquals("com.example.notes", controller.extractPackageName(pkgFieldHolder))
    }

    @Test
    fun `recycled card with new task icon updates cached label cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        installFakeApp(context, "com.android.settings", "Cài đặt")
        installFakeApp(context, "com.zing.zalo", "Zalo")

        val darkController = HomeDarkIconController().apply { updateSettings(enabled = false) }
        val controller = HomeRecentsStackController(darkController)

        val settingsData = FakeTaskData(
            listOf(FakeTask(FakeTaskKey(Intent().setComponent(ComponentName("com.android.settings", "Sub"))))),
        )
        val card = FakeTaskCardView(context, settingsData).apply {
            contentDescription = "Cài đặt Thông tin ứng dụng"
        }
        val iconView = FakeTaskIconView(context).apply {
            setImageDrawable(ColorDrawable(Color.BLUE))
        }
        val container = attachCardIntoRecents(context, controller, card, iconView)

        controller.onDispatchDraw(container)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        controller.awaitLabelExecutorForTests()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Cài đặt", controller.getResolvedHeaderLabelForTests(card))

        // Recycle same card view for Zalo with a new icon drawable and combined description.
        card.taskData = FakeTaskData(
            listOf(FakeTask(FakeTaskKey(Intent().setComponent(ComponentName("com.zing.zalo", "Chat"))))),
        )
        card.contentDescription = "Zalo Trò chuyện"
        iconView.setImageDrawable(ColorDrawable(Color.CYAN))

        controller.onDispatchDraw(container)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        controller.awaitLabelExecutorForTests()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Zalo", controller.getResolvedHeaderLabelForTests(card))
    }
}

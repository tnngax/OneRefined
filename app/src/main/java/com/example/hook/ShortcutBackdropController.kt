package com.example.hook

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import androidx.annotation.RequiresApi
import com.example.data.BlurConfig
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Applies a zero-child circular RenderNode + RenderEffect blurred-wallpaper backdrop to
 * `left_shortcut_area` and `right_shortcut_area` inside `KeyguardSecBottomAreaView`, and draws
 * an aligned rounded-rect blur backdrop during `KeyguardSecAffordanceView` swipe-expand gestures
 * when `mBlurPanelView == null`.
 *
 * Verified against KeyguardSecBottomAreaView.smali, KeyguardSecBottomAreaViewController.smali,
 * KeyguardSecBottomAreaViewBinder.smali, KeyguardSecAffordanceView.smali,
 * KeyguardShortcutManager.smali, and the unfiltered `keyguard_bottom_shortcut_area` hierarchy dump:
 *  - Never adds child views or replaces `OnHierarchyChangeListener` / view tags.
 *  - Never hooks unverified inner classes or synthetic lambdas (e.g. `bind$disposableHandle$1`).
 *  - Multiplies user opacity by each button's live `alpha` and `imageAlpha` (treating `<= 1` as
 *    `0` because `KeyguardSecAffordanceView.setImageAlpha(0f, false)` clamps to `1`), and scales
 *    the backdrop circle around its center by `mImageScale`.
 *  - Exposes a thread-safe [shouldStripNativeIconBackground] flag for `KeyguardShortcutManager`
 *    (which executes `getBlendingFgIcon` on `mExecutor`) and hides immediately when disabled,
 *    entering AOD, dozing, in PluginLock overlay mode, or when a shortcut is hidden/empty.
 */
internal class ShortcutBackdropController(
    private val wallpaperProvider: WallpaperBlurProvider,
    private val onIconBackgroundStripChanged: (() -> Unit)? = null,
) {
    private var bottomViewRef: WeakReference<ViewGroup>? = null
    private var hostContextRef: WeakReference<Context>? = null
    private var preDrawAttachedTo: WeakReference<ViewTreeObserver>? = null

    private var cachedIdsResourcesRef: WeakReference<Resources>? = null
    private var resolvedIds: ShortcutViewIds? = null

    private val leftSlot = SlotState()
    private val rightSlot = SlotState()
    private var bottomDrawable: BottomAreaBackdropDrawable? = null
    private var savedBottomBackground: Drawable? = null

    private var config: BlurConfig = BlurConfig()
    private var isControllerDozing: Boolean = false
    private var isGlobalDozing: Boolean = false
    private var isAodOrHiddenState: Boolean = false
    private var isPluginLockOverlay: Boolean = false
    private var isAllShortcutsDisabled: Boolean = false
    private var isDisabledByController: Boolean = false
    private var isBlurReduced: Boolean = false
    private var isWhiteWallpaper: Boolean = false
    private var darkAmount: Float = 0f

    @Volatile
    private var stripNativeIconBg: Boolean = false

    private val scratchRect = RectF()
    private val winLoc = IntArray(2)
    private val expandMatrix = Matrix()
    private val expandRectF = RectF()
    private val expandBitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var imageScaleField: Field? = null
    private var imageScaleFieldResolvedFor: Class<*>? = null
    private var isSyncing: Boolean = false

    private data class ShortcutViewIds(
        val leftArea: Int,
        val rightArea: Int,
        val leftButton: Int,
        val rightButton: Int,
    )

    private class SlotState(
        var areaRef: WeakReference<ViewGroup>? = null,
        var buttonRef: WeakReference<ImageView>? = null,
        var layer: SlotBackdropLayer? = null,
        var expandRenderNodeHelper: Any? = null,
        var expandGlassPainter: BackdropGeometry.GlassRoundRectPainter? = null,
        var lastWinX: Int = Int.MIN_VALUE,
        var lastWinY: Int = Int.MIN_VALUE,
        var lastButtonAlpha: Float = -1f,
        var lastImageAlpha: Int = -1,
        var lastImageScale: Float = -1f,
        var lastButtonVisible: Boolean = false,
        var lastHasDrawable: Boolean = false,
        var lastAreaVisible: Boolean = false,
    )

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (!isSyncing) {
            sync(requestWallpaperIfMissing = false)
        }
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (v is ViewGroup && bottomViewRef?.get() === v) {
                ensurePreDraw(v)
                sync(requestWallpaperIfMissing = true)
            }
        }

        override fun onViewDetachedFromWindow(v: View) {
            if (bottomViewRef?.get() === v) {
                detachPreDraw()
                hideAll(restoreBackground = false)
            }
        }
    }

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        try {
            if (!isSyncing) {
                val bottomView = bottomViewRef?.get()
                if (bottomView != null && bottomView.isAttachedToWindow) {
                    syncPreDraw(bottomView)
                }
            }
        } catch (_: Throwable) {
            // Never disrupt SystemUI rendering.
        }
        true
    }

    fun isAttached(): Boolean = bottomViewRef?.get() != null

    fun isAttachedTo(view: ViewGroup): Boolean = bottomViewRef?.get() === view

    fun setHostContext(context: Context) {
        hostContextRef = WeakReference(context)
    }

    /** Thread-safe check invoked from `KeyguardShortcutManager.getBlendingFgIcon` on `mExecutor`. */
    fun shouldStripNativeIconBackground(): Boolean = stripNativeIconBg

    /** Fast main-thread check before reflecting `KeyguardSecAffordanceView` swipe-expand fields. */
    fun shouldDrawExpandPanel(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            stripNativeIconBg &&
            !isControllerDozing &&
            !isGlobalDozing &&
            !isAodOrHiddenState &&
            !isPluginLockOverlay &&
            !isAllShortcutsDisabled &&
            !isDisabledByController &&
            darkAmount <= BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
    }

    /**
     * Draws a blurred wallpaper round-rect aligned to `KeyguardSecAffordanceView.mRectangleBounds`
     * (screen coordinates) before Samsung draws `mRectanglePaint`. Returns true when drawn so the
     * caller can temporarily attenuate `mRectanglePaint.alpha` and restore it after `onDraw`.
     */
    fun drawExpandPanelBackdrop(
        button: View,
        canvas: Canvas,
        screenRect: Rect,
        cornerRadiusPx: Float,
        centerXOnScreen: Int,
        centerYOnScreen: Int,
        paintAlpha: Int,
        isRight: Boolean,
    ): Boolean {
        if (!shouldDrawExpandPanel() ||
            screenRect.isEmpty ||
            paintAlpha <= 0
        ) {
            return false
        }
        val baseOpacity = config.shortcutBlurOpacity.coerceIn(0f, 1f)
        val visibilityAlpha = (paintAlpha / 255f).coerceIn(0f, 1f)
        if (visibilityAlpha <= BackdropGeometry.MIN_VISIBLE_OPACITY) {
            return false
        }

        val hostCtx = hostContextRef?.get() ?: button.context
        val (displayW, displayH) = BackdropGeometry.readDisplaySize(hostCtx)
        val snapshot = wallpaperProvider.getCached(displayW, displayH) ?: return false
        val bmp = snapshot.bitmap.takeIf { !it.isRecycled } ?: return false
        val refW = snapshot.displayWidth.takeIf { it > 0 } ?: displayW
        val refH = snapshot.displayHeight.takeIf { it > 0 } ?: displayH

        val slot = resolveSlotForButton(button, isRight)
        val density = button.resources.displayMetrics.density
        val tint = BackdropGeometry.blurTintForMode(hostCtx)
        val stroke = BackdropGeometry.strokeForMode(hostCtx)
        val radius = cornerRadiusPx.coerceAtLeast(0f)

        if (snapshot.isPreBlurred) {
            if (!BackdropGeometry.computeCenterCropMatrix(
                    bitmapWidth = bmp.width,
                    bitmapHeight = bmp.height,
                    displayWidth = refW,
                    displayHeight = refH,
                    winX = 0f,
                    winY = 0f,
                    outMatrix = expandMatrix,
                )
            ) {
                return false
            }
            val painter = slot.expandGlassPainter
                ?: BackdropGeometry.GlassRoundRectPainter(max(1f, density))
                    .also { slot.expandGlassPainter = it }
            expandRectF.set(screenRect)
            canvas.save()
            try {
                canvas.translate(-centerXOnScreen.toFloat(), -centerYOnScreen.toFloat())
                painter.draw(
                    canvas = canvas,
                    rect = expandRectF,
                    cornerRadiusPx = radius,
                    blurredBitmap = bmp,
                    shaderMatrix = expandMatrix,
                    tintColor = tint,
                    strokeColor = stroke,
                    tintOpacity = baseOpacity,
                    visibilityAlpha = visibilityAlpha,
                )
            } finally {
                canvas.restore()
            }
            return true
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !canvas.isHardwareAccelerated) {
            return false
        }
        val winX = screenRect.left.toFloat()
        val winY = screenRect.top.toFloat()
        if (!BackdropGeometry.computeCenterCropMatrix(
                bitmapWidth = bmp.width,
                bitmapHeight = bmp.height,
                displayWidth = refW,
                displayHeight = refH,
                winX = winX,
                winY = winY,
                outMatrix = expandMatrix,
            )
        ) {
            return false
        }

        val helper = (slot.expandRenderNodeHelper as? ShortcutRenderNodeHelper)
            ?: ShortcutRenderNodeHelper(BackdropGeometry.BLUR_RADIUS_DP * density, "LockBlurShortcutExpand")
                .also { slot.expandRenderNodeHelper = it }
        canvas.save()
        try {
            canvas.translate(-centerXOnScreen.toFloat(), -centerYOnScreen.toFloat())
            helper.draw(
                canvas = canvas,
                left = winX,
                top = winY,
                width = screenRect.width(),
                height = screenRect.height(),
                cornerRadiusPx = radius,
                bitmap = bmp,
                matrix = expandMatrix,
                paint = expandBitmapPaint,
                tintColor = BackdropGeometry.scaleColorAlpha(tint, baseOpacity),
                alpha = visibilityAlpha,
            )
        } finally {
            canvas.restore()
        }
        return true
    }

    fun clearExpandPanelEffect(button: View, isRight: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val slot = resolveSlotForButton(button, isRight)
        (slot.expandRenderNodeHelper as? ShortcutRenderNodeHelper)?.clearEffect()
    }

    fun updateConfig(newConfig: BlurConfig) {
        config = newConfig
        refreshStripFlag()
        sync(requestWallpaperIfMissing = true)
    }

    fun updateControllerDozing(dozing: Boolean) {
        if (isControllerDozing != dozing) {
            isControllerDozing = dozing
            if (dozing) {
                hideAll(restoreBackground = false)
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updateGlobalDozing(dozing: Boolean) {
        if (isGlobalDozing != dozing) {
            isGlobalDozing = dozing
            if (dozing) {
                hideAll(restoreBackground = false)
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updateDarkAmount(amount: Float) {
        val wasAod = darkAmount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        val nowAod = amount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        darkAmount = amount
        if (wasAod != nowAod) {
            if (nowAod) {
                hideAll(restoreBackground = false)
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updatePageState(aodOrHidden: Boolean) {
        if (isAodOrHiddenState != aodOrHidden) {
            isAodOrHiddenState = aodOrHidden
            if (aodOrHidden) {
                hideAll(restoreBackground = false)
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updatePluginLockOverlay(isOverlay: Boolean) {
        if (isPluginLockOverlay != isOverlay) {
            isPluginLockOverlay = isOverlay
            if (isOverlay) {
                hideAll(restoreBackground = false)
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updateControllerFlags(
        dozing: Boolean?,
        allDisabled: Boolean?,
        shouldDisable: Boolean?,
        pluginLockOverlay: Boolean?,
    ) {
        var changed = false
        if (dozing != null && isControllerDozing != dozing) {
            isControllerDozing = dozing
            changed = true
        }
        if (allDisabled != null && isAllShortcutsDisabled != allDisabled) {
            isAllShortcutsDisabled = allDisabled
            changed = true
        }
        if (shouldDisable != null && isDisabledByController != shouldDisable) {
            isDisabledByController = shouldDisable
            changed = true
        }
        if (pluginLockOverlay != null && isPluginLockOverlay != pluginLockOverlay) {
            isPluginLockOverlay = pluginLockOverlay
            changed = true
        }
        if (changed) {
            sync(requestWallpaperIfMissing = !isControllerDozing)
        }
    }

    fun updateBlurReduced(reduced: Boolean) {
        if (isBlurReduced != reduced) {
            isBlurReduced = reduced
            refreshStripFlag()
            sync(requestWallpaperIfMissing = !reduced)
        }
    }

    fun updateWhiteWallpaper(whiteWallpaper: Boolean) {
        if (isWhiteWallpaper != whiteWallpaper) {
            isWhiteWallpaper = whiteWallpaper
            sync(requestWallpaperIfMissing = false)
        }
    }

    fun attach(bottomView: ViewGroup) {
        val previous = bottomViewRef?.get()
        if (previous !== bottomView) {
            previous?.removeOnLayoutChangeListener(layoutListener)
            previous?.removeOnAttachStateChangeListener(attachListener)
            detachPreDraw()
            restoreBottomDrawable(previous)
            bottomDrawable = null
            savedBottomBackground = null
            cleanupSlot(leftSlot)
            cleanupSlot(rightSlot)

            bottomViewRef = WeakReference(bottomView)
            bottomView.addOnLayoutChangeListener(layoutListener)
            bottomView.addOnAttachStateChangeListener(attachListener)
        }

        ensurePreDraw(bottomView)
        sync(requestWallpaperIfMissing = true)
    }

    fun detach() {
        val bottomView = bottomViewRef?.get()
        bottomView?.removeOnLayoutChangeListener(layoutListener)
        bottomView?.removeOnAttachStateChangeListener(attachListener)
        detachPreDraw()
        restoreBottomDrawable(bottomView)
        bottomDrawable = null
        savedBottomBackground = null
        cleanupSlot(leftSlot)
        cleanupSlot(rightSlot)
        bottomViewRef = null
    }

    private fun ensurePreDraw(view: View) {
        if (preDrawAttachedTo?.get()?.isAlive == true) return
        val vto = view.viewTreeObserver
        if (vto.isAlive) {
            vto.addOnPreDrawListener(preDrawListener)
            preDrawAttachedTo = WeakReference(vto)
        }
    }

    private fun detachPreDraw() {
        val vto = preDrawAttachedTo?.get()
        if (vto != null && vto.isAlive) {
            vto.removeOnPreDrawListener(preDrawListener)
        }
        preDrawAttachedTo = null
    }

    private fun ensureBottomDrawable(bottomView: ViewGroup): BottomAreaBackdropDrawable {
        val existing = bottomDrawable
        val drawable = if (existing != null && existing.matchesContainer(bottomView)) {
            existing
        } else {
            restoreBottomDrawable(bottomView)
            BottomAreaBackdropDrawable(
                containerRef = WeakReference(bottomView),
                leftLayerProvider = { leftSlot.layer },
                rightLayerProvider = { rightSlot.layer },
                beforeDraw = { container -> refreshLiveBoundsForDraw(container) },
            ).also { bottomDrawable = it }
        }
        if (bottomView.background !== drawable) {
            savedBottomBackground = bottomView.background
            drawable.setUnderlyingBackground(savedBottomBackground)
            bottomView.background = drawable
        }
        return drawable
    }

    private fun restoreBottomDrawable(bottomView: ViewGroup?) {
        val drawable = bottomDrawable
        if (drawable != null) {
            if (bottomView != null && bottomView.background === drawable) {
                bottomView.background = savedBottomBackground
            }
            drawable.setUnderlyingBackground(null)
        }
        savedBottomBackground = null
    }

    private fun cleanupSlot(slot: SlotState) {
        val area = slot.areaRef?.get()
        area?.removeOnLayoutChangeListener(layoutListener)
        slot.buttonRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        slot.layer?.release()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (slot.expandRenderNodeHelper as? ShortcutRenderNodeHelper)?.release()
            slot.expandRenderNodeHelper = null
        }
        slot.expandGlassPainter?.release()
        slot.expandGlassPainter = null
        slot.areaRef = null
        slot.buttonRef = null
        slot.layer = null
        slot.lastWinX = Int.MIN_VALUE
        slot.lastWinY = Int.MIN_VALUE
        slot.lastButtonAlpha = -1f
        slot.lastImageAlpha = -1
        slot.lastImageScale = -1f
        slot.lastButtonVisible = false
        slot.lastHasDrawable = false
        slot.lastAreaVisible = false
    }

    private fun hideAll(restoreBackground: Boolean) {
        val leftChanged = hideSlot(leftSlot)
        val rightChanged = hideSlot(rightSlot)
        val bottomView = bottomViewRef?.get()
        if (restoreBackground) {
            restoreBottomDrawable(bottomView)
            bottomView?.invalidate()
        } else if ((leftChanged || rightChanged) && bottomView != null) {
            bottomView.invalidate()
        }
    }

    private fun hideSlot(slot: SlotState): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (slot.expandRenderNodeHelper as? ShortcutRenderNodeHelper)?.clearEffect()
        }
        val changed = slot.layer?.setHidden() == true
        slot.lastButtonVisible = false
        return changed
    }

    private fun refreshStripFlag() {
        val next = config.shortcutBlurEnabled && !isBlurReduced
        if (next != stripNativeIconBg) {
            stripNativeIconBg = next
            onIconBackgroundStripChanged?.invoke()
        }
    }

    private fun resolveSlotForButton(button: View, isRight: Boolean): SlotState {
        return when {
            leftSlot.buttonRef?.get() === button -> leftSlot
            rightSlot.buttonRef?.get() === button -> rightSlot
            isRight -> rightSlot
            else -> leftSlot
        }
    }

    private fun readImageAlphaFactor(imageAlpha: Int): Float {
        // KeyguardSecAffordanceView.setImageAlpha(0f, false) clamps values <= 0 to 1.
        return if (imageAlpha <= 1) 0f else (imageAlpha / 255f).coerceIn(0f, 1f)
    }

    private fun readImageScale(button: ImageView): Float {
        val clazz = button.javaClass
        if (imageScaleFieldResolvedFor !== clazz) {
            imageScaleFieldResolvedFor = clazz
            imageScaleField = findFieldInHierarchy(clazz, "mImageScale")
        }
        val field = imageScaleField ?: return 1f
        val raw = runCatching { field.getFloat(button) }.getOrNull() ?: return 1f
        if (raw.isNaN() || raw.isInfinite()) return 1f
        return raw.coerceIn(0f, 4f)
    }

    private fun findFieldInHierarchy(startClass: Class<*>, name: String): Field? {
        var current: Class<*>? = startClass
        while (current != null && current != Any::class.java) {
            val found = runCatching {
                current.getDeclaredField(name).apply { isAccessible = true }
            }.getOrNull()
            if (found != null) return found
            current = current.superclass
        }
        return null
    }

    private fun isDisabledByUser(): Boolean {
        return !config.shortcutBlurEnabled
    }

    private fun shouldHideGlobally(bottomView: ViewGroup): Boolean {
        return isDisabledByUser() ||
            isControllerDozing ||
            isGlobalDozing ||
            isAodOrHiddenState ||
            isPluginLockOverlay ||
            isAllShortcutsDisabled ||
            isDisabledByController ||
            !bottomView.isAttachedToWindow ||
            bottomView.visibility != View.VISIBLE ||
            !bottomView.isShown ||
            darkAmount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
    }

    fun sync(requestWallpaperIfMissing: Boolean) {
        if (isSyncing) return
        val bottomView = bottomViewRef?.get() ?: return
        isSyncing = true
        try {
            if (isDisabledByUser()) {
                hideAll(restoreBackground = true)
                return
            }
            if (shouldHideGlobally(bottomView)) {
                hideAll(restoreBackground = false)
                return
            }

            val ids = resolveIds(bottomView.context)
            val density = bottomView.resources.displayMetrics.density
            val hostCtx = hostContextRef?.get() ?: bottomView.context
            val (displayW, displayH) = BackdropGeometry.readDisplaySize(hostCtx)
            val snapshot = if (isBlurReduced) null else wallpaperProvider.getCached(displayW, displayH)
            val baseOpacity = config.shortcutBlurOpacity.coerceIn(0f, 1f)

            val leftVisible = syncSlot(
                bottomView = bottomView,
                slot = leftSlot,
                areaId = ids.leftArea,
                buttonId = ids.leftButton,
                density = density,
                baseOpacity = baseOpacity,
                snapshot = snapshot,
                displayW = displayW,
                displayH = displayH,
            )
            val rightVisible = syncSlot(
                bottomView = bottomView,
                slot = rightSlot,
                areaId = ids.rightArea,
                buttonId = ids.rightButton,
                density = density,
                baseOpacity = baseOpacity,
                snapshot = snapshot,
                displayW = displayW,
                displayH = displayH,
            )

            if (leftVisible || rightVisible) {
                ensureBottomDrawable(bottomView)
            }

            if ((leftVisible || rightVisible) && snapshot == null && !isBlurReduced &&
                requestWallpaperIfMissing && displayW > 0 && displayH > 0
            ) {
                wallpaperProvider.loadAsync(hostCtx, displayW, displayH) { loaded ->
                    val current = bottomViewRef?.get() ?: return@loadAsync
                    if (loaded != null && !isBlurReduced && !shouldHideGlobally(current)) {
                        sync(requestWallpaperIfMissing = false)
                    }
                }
            }
        } finally {
            isSyncing = false
        }
    }

    private fun bindSlotViews(
        bottomView: ViewGroup,
        slot: SlotState,
        areaId: Int,
        buttonId: Int,
        density: Float,
    ): Pair<ViewGroup, ImageView>? {
        val currentArea = slot.areaRef?.get()
        val area = if (currentArea != null && currentArea.isAttachedToWindow) {
            currentArea
        } else {
            bottomView.findViewById<View>(areaId) as? ViewGroup
        } ?: return null

        val currentButton = slot.buttonRef?.get()
        val button = if (currentButton != null && currentButton.isAttachedToWindow) {
            currentButton
        } else {
            (area.findViewById<View>(buttonId) ?: bottomView.findViewById(buttonId)) as? ImageView
        } ?: return null

        if (currentArea !== area) {
            cleanupSlot(slot)
            slot.areaRef = WeakReference(area)
            area.addOnLayoutChangeListener(layoutListener)
            slot.layer = SlotBackdropLayer(
                blurRadiusPx = BackdropGeometry.BLUR_RADIUS_DP * density,
                strokeWidthPx = max(1f, density),
            )
        }
        if (slot.buttonRef?.get() !== button) {
            slot.buttonRef?.get()?.removeOnLayoutChangeListener(layoutListener)
            slot.buttonRef = WeakReference(button)
            button.addOnLayoutChangeListener(layoutListener)
        }
        return area to button
    }

    private fun syncSlot(
        bottomView: ViewGroup,
        slot: SlotState,
        areaId: Int,
        buttonId: Int,
        density: Float,
        baseOpacity: Float,
        snapshot: WallpaperBlurProvider.WallpaperSnapshot?,
        displayW: Int,
        displayH: Int,
    ): Boolean {
        val (area, button) = bindSlotViews(bottomView, slot, areaId, buttonId, density) ?: run {
            if (hideSlot(slot)) bottomView.invalidate()
            return false
        }

        val areaVisible = area.isAttachedToWindow && area.visibility == View.VISIBLE &&
            area.width > 0 && area.height > 0
        val buttonVisible = button.visibility == View.VISIBLE && button.width > 0 && button.height > 0
        val hasDrawable = button.drawable != null
        val buttonAlpha = button.alpha.coerceIn(0f, 1f)
        val imageAlpha = button.imageAlpha
        val imageScale = readImageScale(button)
        val visibilityAlpha = (buttonAlpha * readImageAlphaFactor(imageAlpha)).coerceIn(0f, 1f)

        slot.lastAreaVisible = areaVisible
        slot.lastButtonVisible = buttonVisible
        slot.lastHasDrawable = hasDrawable
        slot.lastButtonAlpha = buttonAlpha
        slot.lastImageAlpha = imageAlpha
        slot.lastImageScale = imageScale

        if (!areaVisible || !buttonVisible || !hasDrawable ||
            visibilityAlpha <= BackdropGeometry.MIN_VISIBLE_OPACITY
        ) {
            if (hideSlot(slot)) bottomView.invalidate()
            return false
        }

        if (!computeCircleBoundsInBottomView(bottomView, area, button, imageScale, scratchRect, density)) {
            if (hideSlot(slot)) bottomView.invalidate()
            return false
        }

        val layer = slot.layer ?: return false
        val radius = min(scratchRect.width(), scratchRect.height()) * 0.5f
        val changed = layer.updateState(
            left = scratchRect.left,
            top = scratchRect.top,
            right = scratchRect.right,
            bottom = scratchRect.bottom,
            cornerRadiusPx = radius,
            opacity = baseOpacity,
            visibilityAlpha = visibilityAlpha,
            whiteWallpaper = isWhiteWallpaper,
            blurReduced = isBlurReduced,
            snapshot = snapshot,
            displayWidth = displayW,
            displayHeight = displayH,
        )
        if (changed) {
            bottomView.getLocationInWindow(winLoc)
            slot.lastWinX = winLoc[0]
            slot.lastWinY = winLoc[1]
            bottomView.invalidate()
        }
        return true
    }

    /**
     * Computes the shortcut squircle bounds directly from [button]'s local coordinate space into
     * [bottomView] coordinates without clamping to `left_shortcut_area` / `right_shortcut_area`,
     * so swipe translations and scales stay locked to the actual icon position.
     */
    private fun computeCircleBoundsInBottomView(
        bottomView: ViewGroup,
        area: ViewGroup,
        button: ImageView,
        imageScale: Float,
        outRect: RectF,
        density: Float,
    ): Boolean {
        val btnW = button.width.toFloat()
        val btnH = button.height.toFloat()
        val areaMin = min(area.width.toFloat(), area.height.toFloat())
        val baseSide = min(min(btnW, btnH), areaMin)
        val minDim = BackdropGeometry.MIN_TARGET_DIM_DP * density
        if (baseSide < minDim) return false

        val btnCx = btnW * 0.5f
        val btnCy = btnH * 0.5f
        val baseHalf = baseSide * 0.5f
        outRect.set(btnCx - baseHalf, btnCy - baseHalf, btnCx + baseHalf, btnCy + baseHalf)

        if (!mapRectFromDescendant(bottomView, button, outRect)) {
            return false
        }

        val scaledW = outRect.width() * imageScale
        val scaledH = outRect.height() * imageScale
        if (scaledW < 2f || scaledH < 2f) return false
        val mappedCx = outRect.centerX()
        val mappedCy = outRect.centerY()
        val halfW = scaledW * 0.5f
        val halfH = scaledH * 0.5f
        outRect.set(mappedCx - halfW, mappedCy - halfH, mappedCx + halfW, mappedCy + halfH)
        return true
    }

    private fun refreshLiveBoundsForDraw(bottomView: ViewGroup) {
        val density = bottomView.resources.displayMetrics.density
        refreshSlotLiveBounds(bottomView, leftSlot, density)
        refreshSlotLiveBounds(bottomView, rightSlot, density)
    }

    private fun refreshSlotLiveBounds(bottomView: ViewGroup, slot: SlotState, density: Float) {
        val layer = slot.layer ?: return
        if (!layer.isVisibleToDraw) return
        val area = slot.areaRef?.get() ?: return
        val button = slot.buttonRef?.get() ?: return
        val imageScale = readImageScale(button)
        if (computeCircleBoundsInBottomView(bottomView, area, button, imageScale, scratchRect, density)) {
            val radius = min(scratchRect.width(), scratchRect.height()) * 0.5f
            layer.updateLiveBounds(
                left = scratchRect.left,
                top = scratchRect.top,
                right = scratchRect.right,
                bottom = scratchRect.bottom,
                cornerRadiusPx = radius,
            )
        }
    }

    private fun mapRectFromDescendant(ancestor: ViewGroup, descendant: View, outRect: RectF): Boolean {
        var current: View? = descendant
        var depth = 0
        while (current != null && current !== ancestor && depth < MAX_HIERARCHY_DEPTH) {
            val matrix = current.matrix
            if (!matrix.isIdentity) {
                matrix.mapRect(outRect)
            }
            val parent = current.parent as? View
            val scrollX = parent?.scrollX ?: 0
            val scrollY = parent?.scrollY ?: 0
            outRect.offset((current.left - scrollX).toFloat(), (current.top - scrollY).toFloat())
            current = parent
            depth += 1
        }
        return current === ancestor
    }

    private fun syncPreDraw(bottomView: ViewGroup) {
        if (shouldHideGlobally(bottomView)) {
            if (leftSlot.layer?.isVisibleToDraw == true || rightSlot.layer?.isVisibleToDraw == true) {
                hideAll(restoreBackground = false)
            }
            return
        }

        val density = bottomView.resources.displayMetrics.density
        if (checkSlotPreDraw(bottomView, leftSlot, density) ||
            checkSlotPreDraw(bottomView, rightSlot, density)
        ) {
            sync(requestWallpaperIfMissing = false)
        }
    }

    /** Returns true when a full [sync] is needed for this slot. */
    private fun checkSlotPreDraw(bottomView: ViewGroup, slot: SlotState, density: Float): Boolean {
        val area = slot.areaRef?.get() ?: return false
        val button = slot.buttonRef?.get() ?: return false
        val layer = slot.layer ?: return false

        val areaVisible = area.isAttachedToWindow && area.visibility == View.VISIBLE &&
            area.width > 0 && area.height > 0
        val buttonVisible = button.visibility == View.VISIBLE && button.width > 0 && button.height > 0
        val hasDrawable = button.drawable != null
        val buttonAlpha = button.alpha.coerceIn(0f, 1f)
        val imageAlpha = button.imageAlpha
        val imageScale = readImageScale(button)

        if (areaVisible != slot.lastAreaVisible ||
            buttonVisible != slot.lastButtonVisible ||
            hasDrawable != slot.lastHasDrawable ||
            abs(buttonAlpha - slot.lastButtonAlpha) > 0.005f ||
            imageAlpha != slot.lastImageAlpha ||
            abs(imageScale - slot.lastImageScale) > 0.005f
        ) {
            return true
        }

        if (!layer.isVisibleToDraw || !areaVisible || !buttonVisible) return false

        if (computeCircleBoundsInBottomView(bottomView, area, button, imageScale, scratchRect, density)) {
            if (layer.hasBoundsChanged(scratchRect.left, scratchRect.top, scratchRect.right, scratchRect.bottom)) {
                return true
            }
        }

        bottomView.getLocationInWindow(winLoc)
        if (winLoc[0] != slot.lastWinX || winLoc[1] != slot.lastWinY) {
            slot.lastWinX = winLoc[0]
            slot.lastWinY = winLoc[1]
            bottomView.invalidate()
        }
        return false
    }

    @SuppressLint("DiscouragedApi")
    private fun resolveIds(context: Context): ShortcutViewIds {
        val res = context.resources
        val cached = resolvedIds
        if (cached != null && cachedIdsResourcesRef?.get() === res) {
            return cached
        }
        fun lookup(name: String, fallback: Int): Int {
            val byCtx = res.getIdentifier(name, "id", context.packageName)
            if (byCtx != 0) return byCtx
            val bySysUi = res.getIdentifier(name, "id", PrefsContract.SYSTEMUI_PACKAGE)
            return if (bySysUi != 0) bySysUi else fallback
        }
        val ids = ShortcutViewIds(
            leftArea = lookup("left_shortcut_area", FALLBACK_ID_LEFT_AREA),
            rightArea = lookup("right_shortcut_area", FALLBACK_ID_RIGHT_AREA),
            leftButton = lookup("start_button", FALLBACK_ID_START_BUTTON),
            rightButton = lookup("end_button", FALLBACK_ID_END_BUTTON),
        )
        cachedIdsResourcesRef = WeakReference(res)
        resolvedIds = ids
        return ids
    }

    private class BottomAreaBackdropDrawable(
        private val containerRef: WeakReference<ViewGroup>,
        private val leftLayerProvider: () -> SlotBackdropLayer?,
        private val rightLayerProvider: () -> SlotBackdropLayer?,
        private val beforeDraw: (ViewGroup) -> Unit,
    ) : Drawable() {
        private var underlyingBackground: Drawable? = null

        fun matchesContainer(view: ViewGroup): Boolean = containerRef.get() === view

        fun setUnderlyingBackground(drawable: Drawable?) {
            underlyingBackground = if (drawable === this) null else drawable
            underlyingBackground?.let { bg ->
                if (!bounds.isEmpty) {
                    bg.bounds = bounds
                }
            }
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            underlyingBackground?.bounds = bounds
        }

        override fun draw(canvas: Canvas) {
            underlyingBackground?.draw(canvas)
            val container = containerRef.get() ?: return
            beforeDraw(container)
            leftLayerProvider()?.draw(canvas, container)
            rightLayerProvider()?.draw(canvas, container)
        }

        override fun setAlpha(alpha: Int) {
            underlyingBackground?.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            underlyingBackground?.colorFilter = colorFilter
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class SlotBackdropLayer(
        private val blurRadiusPx: Float,
        strokeWidthPx: Float,
    ) {

        var isVisibleToDraw: Boolean = false
            private set

        private val circleRect = RectF()
        private var cornerRadiusPx: Float = 0f
        private var opacity: Float = 0f
        private var visibilityAlpha: Float = 0f
        private var whiteWallpaper: Boolean = false
        private var blurReduced: Boolean = false
        private var snapshot: WallpaperBlurProvider.WallpaperSnapshot? = null
        private var displayWidth: Int = 0
        private var displayHeight: Int = 0

        private val winLoc = IntArray(2)
        private val matrix = Matrix()
        private val pathMatrix = Matrix()
        private val iconPath = Path()
        private val localIconPath = Path()
        private val localIconRect = RectF()
        private var pathBoundsValid: Boolean = false
        private val glassPainter = BackdropGeometry.GlassRoundRectPainter(strokeWidthPx)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private var renderNodeHelper: Any? = null

        fun setHidden(): Boolean {
            if (!isVisibleToDraw) return false
            isVisibleToDraw = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (renderNodeHelper as? ShortcutRenderNodeHelper)?.clearEffect()
            }
            return true
        }

        fun hasBoundsChanged(left: Float, top: Float, right: Float, bottom: Float): Boolean {
            return abs(circleRect.left - left) > 0.25f ||
                abs(circleRect.top - top) > 0.25f ||
                abs(circleRect.right - right) > 0.25f ||
                abs(circleRect.bottom - bottom) > 0.25f
        }

        fun updateLiveBounds(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            cornerRadiusPx: Float,
        ) {
            if (!hasBoundsChanged(left, top, right, bottom) && pathBoundsValid) return
            circleRect.set(left, top, right, bottom)
            val unitMask = BackdropGeometry.getOneUiIconMaskUnitPath()
            BackdropGeometry.mapUnitPathToRect(unitMask, circleRect, iconPath, pathMatrix)
            localIconRect.set(0f, 0f, circleRect.width(), circleRect.height())
            BackdropGeometry.mapUnitPathToRect(unitMask, localIconRect, localIconPath, pathMatrix)
            this.cornerRadiusPx = cornerRadiusPx
            pathBoundsValid = true
        }

        fun updateState(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            cornerRadiusPx: Float,
            opacity: Float,
            visibilityAlpha: Float,
            whiteWallpaper: Boolean,
            blurReduced: Boolean,
            snapshot: WallpaperBlurProvider.WallpaperSnapshot?,
            displayWidth: Int,
            displayHeight: Int,
        ): Boolean {
            val boundsChanged = hasBoundsChanged(left, top, right, bottom)
            val changed = !isVisibleToDraw ||
                boundsChanged ||
                abs(this.cornerRadiusPx - cornerRadiusPx) > 0.5f ||
                abs(this.opacity - opacity) > 0.005f ||
                abs(this.visibilityAlpha - visibilityAlpha) > 0.005f ||
                this.whiteWallpaper != whiteWallpaper ||
                this.blurReduced != blurReduced ||
                this.snapshot?.bitmap !== snapshot?.bitmap ||
                this.snapshot?.isPreBlurred != snapshot?.isPreBlurred ||
                this.displayWidth != displayWidth ||
                this.displayHeight != displayHeight

            if (((blurReduced && !this.blurReduced) ||
                    (snapshot?.isPreBlurred == true && this.snapshot?.isPreBlurred != true)) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ) {
                (renderNodeHelper as? ShortcutRenderNodeHelper)?.clearEffect()
            }

            isVisibleToDraw = true
            circleRect.set(left, top, right, bottom)
            if (boundsChanged || !pathBoundsValid) {
                val unitMask = BackdropGeometry.getOneUiIconMaskUnitPath()
                BackdropGeometry.mapUnitPathToRect(unitMask, circleRect, iconPath, pathMatrix)
                localIconRect.set(0f, 0f, circleRect.width(), circleRect.height())
                BackdropGeometry.mapUnitPathToRect(unitMask, localIconRect, localIconPath, pathMatrix)
                pathBoundsValid = true
            }
            this.cornerRadiusPx = cornerRadiusPx
            this.opacity = opacity
            this.visibilityAlpha = visibilityAlpha
            this.whiteWallpaper = whiteWallpaper
            this.blurReduced = blurReduced
            this.snapshot = snapshot
            this.displayWidth = displayWidth
            this.displayHeight = displayHeight
            return changed
        }

        fun release() {
            isVisibleToDraw = false
            pathBoundsValid = false
            snapshot = null
            glassPainter.release()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (renderNodeHelper as? ShortcutRenderNodeHelper)?.release()
                renderNodeHelper = null
            }
        }

        fun draw(canvas: Canvas, container: ViewGroup) {
            if (!isVisibleToDraw ||
                circleRect.isEmpty ||
                visibilityAlpha <= BackdropGeometry.MIN_VISIBLE_OPACITY
            ) {
                return
            }
            val snap = snapshot
            val bmp = snap?.bitmap?.takeIf { !it.isRecycled }
            if (!blurReduced && bmp != null) {
                container.getLocationInWindow(winLoc)
                val refW = snap.displayWidth.takeIf { it > 0 } ?: displayWidth
                val refH = snap.displayHeight.takeIf { it > 0 } ?: displayHeight
                val tint = BackdropGeometry.blurTintForMode(container.context)
                val stroke = BackdropGeometry.strokeForMode(container.context)

                if (snap.isPreBlurred) {
                    if (BackdropGeometry.computeCenterCropMatrix(
                            bmp.width,
                            bmp.height,
                            refW,
                            refH,
                            winLoc[0].toFloat(),
                            winLoc[1].toFloat(),
                            matrix,
                        )
                    ) {
                        glassPainter.drawPath(
                            canvas = canvas,
                            path = iconPath,
                            blurredBitmap = bmp,
                            shaderMatrix = matrix,
                            tintColor = tint,
                            strokeColor = stroke,
                            tintOpacity = opacity,
                            visibilityAlpha = visibilityAlpha,
                        )
                        return
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canvas.isHardwareAccelerated) {
                    val winX = winLoc[0] + circleRect.left
                    val winY = winLoc[1] + circleRect.top
                    if (BackdropGeometry.computeCenterCropMatrix(
                            bmp.width,
                            bmp.height,
                            refW,
                            refH,
                            winX,
                            winY,
                            matrix,
                        )
                    ) {
                        val helper = (renderNodeHelper as? ShortcutRenderNodeHelper)
                            ?: ShortcutRenderNodeHelper(blurRadiusPx).also { renderNodeHelper = it }
                        helper.draw(
                            canvas = canvas,
                            left = circleRect.left,
                            top = circleRect.top,
                            width = circleRect.width().roundToInt(),
                            height = circleRect.height().roundToInt(),
                            cornerRadiusPx = cornerRadiusPx,
                            bitmap = bmp,
                            matrix = matrix,
                            paint = bitmapPaint,
                            tintColor = BackdropGeometry.scaleColorAlpha(tint, opacity),
                            alpha = visibilityAlpha,
                            clipPath = localIconPath,
                        )
                        return
                    }
                }
            }

            val fill = BackdropGeometry.fallbackTintForMode(container.context)
            fillPaint.color = BackdropGeometry.scaleColorAlpha(fill, (0.28f + 0.55f * opacity) * visibilityAlpha)
            canvas.drawPath(iconPath, fillPaint)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private class ShortcutRenderNodeHelper(
        private val blurRadiusPx: Float,
        nodeName: String = "LockBlurShortcut",
    ) {
        private val node = RenderNode(nodeName)
        private val outline = Outline()
        private var hasEffect = false
        private var lastW = -1
        private var lastH = -1
        private var lastRadius = -1f
        private var lastHadClipPath = false

        fun draw(
            canvas: Canvas,
            left: Float,
            top: Float,
            width: Int,
            height: Int,
            cornerRadiusPx: Float,
            bitmap: Bitmap,
            matrix: Matrix,
            paint: Paint,
            tintColor: Int,
            alpha: Float,
            clipPath: Path? = null,
        ) {
            if (width <= 0 || height <= 0) return
            val hasClipPath = clipPath != null && !clipPath.isEmpty
            if (width != lastW || height != lastH || hasClipPath != lastHadClipPath ||
                (!hasClipPath && abs(cornerRadiusPx - lastRadius) > 0.5f)
            ) {
                lastW = width
                lastH = height
                lastRadius = cornerRadiusPx
                lastHadClipPath = hasClipPath
                node.setPosition(0, 0, width, height)
                if (hasClipPath && clipPath != null) {
                    outline.setPath(clipPath)
                } else {
                    outline.setRoundRect(0, 0, width, height, cornerRadiusPx)
                }
                outline.alpha = 1f
                node.setOutline(outline)
                node.setClipToOutline(true)
                node.setClipToBounds(true)
            }
            if (!hasEffect) {
                node.setRenderEffect(
                    RenderEffect.createBlurEffect(blurRadiusPx, blurRadiusPx, Shader.TileMode.CLAMP),
                )
                hasEffect = true
            }
            node.alpha = alpha.coerceIn(0f, 1f)

            val recording = node.beginRecording(width, height)
            try {
                recording.drawBitmap(bitmap, matrix, paint)
                recording.drawColor(tintColor)
            } finally {
                node.endRecording()
            }

            canvas.save()
            canvas.translate(left, top)
            canvas.drawRenderNode(node)
            canvas.restore()
        }

        fun clearEffect() {
            if (hasEffect) {
                node.setRenderEffect(null)
                hasEffect = false
            }
        }

        fun release() {
            clearEffect()
            node.discardDisplayList()
        }
    }

    companion object {
        private const val MAX_HIERARCHY_DEPTH = 14

        // Verified fallback IDs from unfiltered keyguard_bottom_shortcut_area dumpsys.
        private const val FALLBACK_ID_LEFT_AREA = 0x7f0a0598
        private const val FALLBACK_ID_RIGHT_AREA = 0x7f0a08ab
        private const val FALLBACK_ID_START_BUTTON = 0x7f0a0a71
        private const val FALLBACK_ID_END_BUTTON = 0x7f0a03a6
    }
}

package com.example.hook

import android.content.Context
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.RenderEffect
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.TextView
import com.example.data.BlurConfig
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Applies an iOS 16-style frosted-glass RenderEffect directly to the lockscreen clock glyphs
 * (FaceWidgetClockPage.H / AbsClockView) without inserting any background box or child view.
 *
 * Uses [RenderEffect.createBlendModeEffect] with [BlendMode.SRC_IN] to fill only the rendered
 * clock glyph alpha mask with the pixel-aligned, pre-blurred lockscreen wallpaper plus a luminous
 * light frosted tint.
 *
 * Verified against FaceWidgetClockPage.smali & FaceWidgetPage.smali:
 *  - Adds zero child views to FaceWidgetClockPage or holder D (preserves removeAllViews() and
 *    D.getChildAt(0)).
 *  - Never calls setTag() on FaceWidgetClockPage (it overrides getTag(): String).
 *  - Clears setRenderEffect(null) immediately on AOD, dozing, hide, disable, or when no static
 *    wallpaper snapshot is available so the native clock remains intact.
 */
internal class ClockBackdropController(
    private val wallpaperProvider: WallpaperBlurProvider,
) {
    private var clockPageRef: WeakReference<FrameLayout>? = null
    private var holderRef: WeakReference<ViewGroup>? = null
    private var clockViewRef: WeakReference<View>? = null
    private var activeEffectTargetRef: WeakReference<View>? = null
    private var hostContextRef: WeakReference<Context>? = null

    private var config: BlurConfig = BlurConfig()
    private var isAodOrHiddenState: Boolean = false
    private var isDozing: Boolean = false
    private var isFullscreenLocation: Boolean = false
    private var isStatusViewVisible: Boolean = true
    private var isClipLayoutVisible: Boolean = true
    private var isBlurReduced: Boolean = false
    private var isWhiteWallpaper: Boolean = false
    private var darkAmount: Float = 0f

    private var lastEffectBitmapHash: Int = 0
    private var lastEffectWasPreBlurred: Boolean? = null
    private var lastEffectOpacity: Float = -1f
    private var lastEffectWasWhiteBg: Boolean? = null
    private var lastEffectIsDarkMode: Boolean? = null
    private var lastEffectRefW: Int = -1
    private var lastEffectRefH: Int = -1
    private var lastEffectAlphaGain: Float = -1f
    private var hasLastTransform: Boolean = false
    private val lastTransformValues = FloatArray(9)
    private val currentTransformValues = FloatArray(9)
    private val loggedFirstEffect = AtomicBoolean(false)

    private val localToWindow = Matrix()
    private val windowToLocal = Matrix()
    private val bitmapToWindow = Matrix()
    private val shaderMatrix = Matrix()
    private var preDrawAttachedTo: WeakReference<ViewTreeObserver>? = null

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        updateBoundsAndVisibility(requestWallpaperIfMissing = false)
    }

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        try {
            if (!shouldHideBackdrop() && !isBlurReduced) {
                val target = activeEffectTargetRef?.get()
                if (target != null && target.isAttachedToWindow && target.visibility == View.VISIBLE) {
                    syncEffectIfTransformChanged(target)
                } else {
                    val page = clockPageRef?.get()
                    if (page != null && page.isAttachedToWindow && page.isShown) {
                        val candidate = resolveClockContentView(page)
                        if (candidate != null && candidate.width > 0 && candidate.height > 0) {
                            updateBoundsAndVisibility(requestWallpaperIfMissing = false)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Never disrupt SystemUI rendering.
        }
        true
    }

    fun setHostContext(context: Context) {
        hostContextRef = WeakReference(context)
    }

    fun updateConfig(newConfig: BlurConfig) {
        config = newConfig
        updateBoundsAndVisibility(requestWallpaperIfMissing = true)
    }

    fun updateDarkAmount(amount: Float) {
        val wasAod = darkAmount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        val nowAod = amount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        darkAmount = amount
        if (wasAod != nowAod) {
            updateBoundsAndVisibility(requestWallpaperIfMissing = !nowAod)
        } else if (!nowAod) {
            // FaceWidgetClockPage.setDarkAmount also updates AbsClockView scaleX/scaleY.
            updateBoundsAndVisibility(requestWallpaperIfMissing = false)
        }
    }

    fun updateDozing(dozing: Boolean) {
        if (isDozing != dozing) {
            isDozing = dozing
            updateBoundsAndVisibility(requestWallpaperIfMissing = !dozing)
        }
    }

    fun updatePageState(aodOrHidden: Boolean, fullscreen: Boolean) {
        val changed = (isAodOrHiddenState != aodOrHidden) || (isFullscreenLocation != fullscreen)
        isAodOrHiddenState = aodOrHidden
        isFullscreenLocation = fullscreen
        if (changed) {
            updateBoundsAndVisibility(requestWallpaperIfMissing = !aodOrHidden && !fullscreen)
        }
    }

    fun updateStatusViewVisible(visible: Boolean) {
        if (isStatusViewVisible != visible) {
            isStatusViewVisible = visible
            updateBoundsAndVisibility(requestWallpaperIfMissing = visible)
        }
    }

    fun updateClipLayoutVisible(visible: Boolean) {
        if (isClipLayoutVisible != visible) {
            isClipLayoutVisible = visible
            updateBoundsAndVisibility(requestWallpaperIfMissing = visible)
        }
    }

    fun updateBlurReduced(reduced: Boolean) {
        if (isBlurReduced != reduced) {
            isBlurReduced = reduced
            invalidateEffectCache()
            updateBoundsAndVisibility(requestWallpaperIfMissing = !reduced)
        }
    }

    fun updateWhiteWallpaper(whiteWallpaper: Boolean) {
        if (isWhiteWallpaper != whiteWallpaper) {
            isWhiteWallpaper = whiteWallpaper
            lastEffectWasWhiteBg = null
            updateBoundsAndVisibility(requestWallpaperIfMissing = false)
        }
    }

    fun requestGeometryRefresh() {
        hasLastTransform = false
        updateBoundsAndVisibility(requestWallpaperIfMissing = false)
    }

    fun attachClockPage(clockPage: FrameLayout, holder: ViewGroup?, clockView: View? = null) {
        val previousPage = clockPageRef?.get()
        val previousHolder = holderRef?.get()
        val previousClock = clockViewRef?.get()

        if (previousPage !== clockPage) {
            clearActiveEffect()
            detachListeners()
            clockPageRef = WeakReference(clockPage)
            clockPage.addOnLayoutChangeListener(layoutListener)
            val vto = clockPage.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnPreDrawListener(preDrawListener)
                preDrawAttachedTo = WeakReference(vto)
            }
            invalidateEffectCache()
        }

        if (previousHolder !== holder) {
            if (previousHolder != null && activeEffectTargetRef?.get() === previousHolder) {
                clearActiveEffect()
            }
            previousHolder?.removeOnLayoutChangeListener(layoutListener)
            holder?.addOnLayoutChangeListener(layoutListener)
            holderRef = holder?.let { WeakReference(it) }
            invalidateEffectCache()
        }

        if (previousClock !== clockView) {
            if (previousClock != null && activeEffectTargetRef?.get() === previousClock) {
                clearActiveEffect()
            }
            previousClock?.removeOnLayoutChangeListener(layoutListener)
            clockView?.addOnLayoutChangeListener(layoutListener)
            clockViewRef = clockView?.let { WeakReference(it) }
            invalidateEffectCache()
        }

        if (preDrawAttachedTo?.get()?.isAlive != true) {
            val vto = clockPage.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnPreDrawListener(preDrawListener)
                preDrawAttachedTo = WeakReference(vto)
            }
        }

        updateBoundsAndVisibility(requestWallpaperIfMissing = true)
    }

    fun isAttachedTo(clockPage: FrameLayout): Boolean = clockPageRef?.get() === clockPage

    fun getClockViewForPositioning(): View? {
        val page = clockPageRef?.get() ?: return null
        return resolveClockContentView(page)
    }

    fun detach() {
        clearActiveEffect()
        detachListeners()
        clockPageRef = null
        holderRef = null
        clockViewRef = null
        invalidateEffectCache()
    }

    private fun detachListeners() {
        clockPageRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        holderRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        clockViewRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        val vto = preDrawAttachedTo?.get()
        if (vto != null && vto.isAlive) {
            vto.removeOnPreDrawListener(preDrawListener)
        }
        preDrawAttachedTo = null
    }

    private fun invalidateEffectCache() {
        lastEffectBitmapHash = 0
        lastEffectWasPreBlurred = null
        lastEffectOpacity = -1f
        lastEffectWasWhiteBg = null
        lastEffectIsDarkMode = null
        lastEffectRefW = -1
        lastEffectRefH = -1
        lastEffectAlphaGain = -1f
        hasLastTransform = false
    }

    private fun clearActiveEffect() {
        activeEffectTargetRef?.get()?.let { target ->
            runCatching {
                target.setRenderEffect(null)
                target.invalidate()
            }
        }
        activeEffectTargetRef = null
        invalidateEffectCache()
    }

    private fun shouldHideBackdrop(): Boolean {
        return !config.clockBlurEnabled ||
            isAodOrHiddenState ||
            isDozing ||
            isFullscreenLocation ||
            !isStatusViewVisible ||
            !isClipLayoutVisible ||
            darkAmount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
    }

    fun updateBoundsAndVisibility(requestWallpaperIfMissing: Boolean) {
        val clockPage = clockPageRef?.get() ?: return

        val clockCandidate = clockViewRef?.get() ?: resolveClockContentView(clockPage)
        if (ClockLayoutOrderHelper.apply(clockCandidate, config.clockDateOnTop)) {
            hasLastTransform = false
        }

        if (shouldHideBackdrop() || isBlurReduced) {
            clearActiveEffect()
            return
        }

        val target = resolveClockContentView(clockPage)
        if (target == null || !target.isAttachedToWindow || target.visibility != View.VISIBLE ||
            target.width <= 0 || target.height <= 0
        ) {
            clearActiveEffect()
            return
        }

        if (activeEffectTargetRef?.get() !== target) {
            clearActiveEffect()
        }

        val hostCtx = hostContextRef?.get() ?: clockPage.context
        val (displayW, displayH) = BackdropGeometry.readDisplaySize(hostCtx)
        val snapshot = wallpaperProvider.getCached(displayW, displayH)
        if (snapshot == null) {
            clearActiveEffect()
            if (requestWallpaperIfMissing && displayW > 0 && displayH > 0) {
                wallpaperProvider.loadAsync(hostCtx, displayW, displayH) { loaded ->
                    if (loaded != null && !isBlurReduced && !shouldHideBackdrop()) {
                        updateBoundsAndVisibility(requestWallpaperIfMissing = false)
                    }
                }
            }
            return
        }

        applyGlassGlyphEffect(target, snapshot, displayW, displayH)
    }

    private fun syncEffectIfTransformChanged(target: View) {
        val hostCtx = hostContextRef?.get() ?: target.context
        val (displayW, displayH) = BackdropGeometry.readDisplaySize(hostCtx)
        val snapshot = wallpaperProvider.getCached(displayW, displayH) ?: return
        applyGlassGlyphEffect(target, snapshot, displayW, displayH)
    }

    private fun applyGlassGlyphEffect(
        target: View,
        snapshot: WallpaperBlurProvider.WallpaperSnapshot,
        displayW: Int,
        displayH: Int,
    ) {
        val bmp = snapshot.bitmap
        if (bmp.isRecycled) return
        val refW = snapshot.displayWidth.takeIf { it > 0 } ?: displayW
        val refH = snapshot.displayHeight.takeIf { it > 0 } ?: displayH
        if (refW <= 0 || refH <= 0) return

        localToWindow.reset()
        target.transformMatrixToGlobal(localToWindow)
        localToWindow.getValues(currentTransformValues)

        val bitmapHash = System.identityHashCode(bmp)
        val opacity = config.clockBlurOpacity.coerceIn(0f, 1f)
        val maxTextAlpha = findMaxEffectiveTextAlpha(target)
        val alphaGain = if (maxTextAlpha in MIN_BOOSTABLE_TEXT_ALPHA..MAX_BOOSTABLE_TEXT_ALPHA) {
            (1f / maxTextAlpha).coerceIn(1f, MAX_ALPHA_GAIN)
        } else {
            1f
        }
        val isDarkMode = BackdropGeometry.isDarkMode(target.context)
        val isSameTarget = activeEffectTargetRef?.get() === target
        if (isSameTarget &&
            lastEffectBitmapHash == bitmapHash &&
            lastEffectWasPreBlurred == snapshot.isPreBlurred &&
            abs(lastEffectOpacity - opacity) <= 0.005f &&
            lastEffectWasWhiteBg == isWhiteWallpaper &&
            lastEffectIsDarkMode == isDarkMode &&
            lastEffectRefW == refW &&
            lastEffectRefH == refH &&
            abs(lastEffectAlphaGain - alphaGain) <= 0.02f &&
            hasLastTransform &&
            transformsNearlyEqual(currentTransformValues, lastTransformValues)
        ) {
            return
        }

        if (!localToWindow.invert(windowToLocal)) return
        if (!BackdropGeometry.computeCenterCropMatrix(
                bitmapWidth = bmp.width,
                bitmapHeight = bmp.height,
                displayWidth = refW,
                displayHeight = refH,
                winX = 0f,
                winY = 0f,
                outMatrix = bitmapToWindow,
            )
        ) {
            return
        }

        shaderMatrix.set(bitmapToWindow)
        shaderMatrix.postConcat(windowToLocal)

        val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(shaderMatrix)
        val rawWallpaperEffect = RenderEffect.createShaderEffect(shader)
        val density = target.resources.displayMetrics.density
        val blurredWallpaperEffect = if (snapshot.isPreBlurred) {
            rawWallpaperEffect
        } else {
            val radiusPx = BackdropGeometry.BLUR_RADIUS_DP * density
            RenderEffect.createBlurEffect(radiusPx, radiusPx, rawWallpaperEffect, Shader.TileMode.CLAMP)
        }

        // Base blurred-wallpaper layer (vibrant saturation) + unified dark/light translucent tint overlay.
        val vibrancyMatrix = ColorMatrix().apply { setSaturation(CLOCK_VIBRANCY_SATURATION) }
        val vibrantWallpaper = RenderEffect.createColorFilterEffect(
            ColorMatrixColorFilter(vibrancyMatrix),
            blurredWallpaperEffect,
        )

        val tintAlpha = BackdropGeometry.opacityToAlpha(opacity)
        val tintColor = BackdropGeometry.scaleColorAlpha(
            BackdropGeometry.blurTintForMode(target.context),
            opacity,
        )
        val frostedWallpaper = if (tintAlpha > 0) {
            RenderEffect.createColorFilterEffect(
                BlendModeColorFilter(tintColor, BlendMode.SRC_OVER),
                vibrantWallpaper,
            )
        } else {
            vibrantWallpaper
        }

        // Normalize translucent native clock text alpha back to 1.0 so the blurred glyph layer
        // stays opaque while user opacity controls only the tint/base background overlay.
        val clockMask = if (alphaGain > 1.04f) {
            val bias = if (alphaGain > 1.25f) -16f else 0f
            val maskMatrix = ColorMatrix(
                floatArrayOf(
                    1f, 0f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f, 0f,
                    0f, 0f, 1f, 0f, 0f,
                    0f, 0f, 0f, alphaGain, bias,
                ),
            )
            RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(maskMatrix))
        } else {
            RenderEffect.createOffsetEffect(0f, 0f)
        }

        val glassGlyphs = RenderEffect.createBlendModeEffect(
            clockMask,
            frostedWallpaper,
            BlendMode.SRC_IN,
        )

        target.setRenderEffect(glassGlyphs)
        target.invalidate()
        if (loggedFirstEffect.compareAndSet(false, true)) {
            XposedBridge.log(
                "LockBlur: Clock RenderEffect applied to ${target.javaClass.name} " +
                    "(${target.width}x${target.height}, viewAlpha=${target.alpha}, " +
                    "maxTextAlpha=$maxTextAlpha, alphaGain=$alphaGain, " +
                    "hwAccel=${target.isHardwareAccelerated}, layerType=${target.layerType}, " +
                    "whiteBg=$isWhiteWallpaper, opacity=$opacity, tintAlpha=$tintAlpha, " +
                    "preBlurred=${snapshot.isPreBlurred})",
            )
        }
        activeEffectTargetRef = WeakReference(target)
        lastEffectBitmapHash = bitmapHash
        lastEffectWasPreBlurred = snapshot.isPreBlurred
        lastEffectOpacity = opacity
        lastEffectWasWhiteBg = isWhiteWallpaper
        lastEffectIsDarkMode = isDarkMode
        lastEffectRefW = refW
        lastEffectRefH = refH
        lastEffectAlphaGain = alphaGain
        System.arraycopy(currentTransformValues, 0, lastTransformValues, 0, 9)
        hasLastTransform = true
    }

    private fun findMaxEffectiveTextAlpha(root: View, inheritedAlpha: Float = 1f, depth: Int = 0): Float {
        if (depth >= 8 || root.visibility != View.VISIBLE) return 0f
        val effectiveViewAlpha = if (depth == 0) 1f else inheritedAlpha * root.alpha.coerceIn(0f, 1f)
        if (root is TextView) {
            if (root.text.isNullOrEmpty() &&
                root.compoundDrawablesRelative.all { it == null } &&
                root.compoundDrawables.all { it == null }
            ) {
                return 0f
            }
            return (Color.alpha(root.currentTextColor) / 255f) * effectiveViewAlpha
        }
        if (root is ViewGroup) {
            var best = 0f
            for (i in 0 until root.childCount) {
                best = max(best, findMaxEffectiveTextAlpha(root.getChildAt(i), effectiveViewAlpha, depth + 1))
            }
            return best
        }
        return 0f
    }

    private fun transformsNearlyEqual(a: FloatArray, b: FloatArray): Boolean {
        return abs(a[Matrix.MTRANS_X] - b[Matrix.MTRANS_X]) <= 0.5f &&
            abs(a[Matrix.MTRANS_Y] - b[Matrix.MTRANS_Y]) <= 0.5f &&
            abs(a[Matrix.MSCALE_X] - b[Matrix.MSCALE_X]) <= 0.002f &&
            abs(a[Matrix.MSCALE_Y] - b[Matrix.MSCALE_Y]) <= 0.002f &&
            abs(a[Matrix.MSKEW_X] - b[Matrix.MSKEW_X]) <= 0.002f &&
            abs(a[Matrix.MSKEW_Y] - b[Matrix.MSKEW_Y]) <= 0.002f
    }

    private fun resolveClockContentView(clockPage: FrameLayout): View? {
        val explicitClock = clockViewRef?.get()
        if (explicitClock != null) {
            // Respect Knox hiding both clock & date (INVISIBLE) in FaceWidgetClockPage.g().
            return if (explicitClock.visibility == View.VISIBLE && explicitClock.isAttachedToWindow) {
                explicitClock
            } else {
                null
            }
        }
        val holder = holderRef?.get()
        if (holder != null && holder.visibility == View.VISIBLE && holder.childCount > 0) {
            for (i in 0 until holder.childCount) {
                val child = holder.getChildAt(i)
                if (child.visibility == View.VISIBLE && child.width > 0 && child.height > 0) {
                    return child
                }
            }
            if (holder.width > 0 && holder.height > 0) return holder
        }
        for (i in 0 until clockPage.childCount) {
            val child = clockPage.getChildAt(i)
            if (child.visibility == View.VISIBLE && child.width > 0 && child.height > 0) {
                return child
            }
        }
        return null
    }

    companion object {
        private const val CLOCK_VIBRANCY_SATURATION = 1.65f
        private const val MIN_BOOSTABLE_TEXT_ALPHA = 0.25f
        private const val MAX_BOOSTABLE_TEXT_ALPHA = 0.96f
        private const val MAX_ALPHA_GAIN = 3.0f
    }
}

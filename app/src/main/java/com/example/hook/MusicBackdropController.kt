package com.example.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import com.example.data.BlurConfig
import com.example.data.PrefsContract
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Applies a zero-child RenderNode + RenderEffect blurred-wallpaper backdrop to each visible
 * music card (facewidget_music_page_container) inside FaceWidgetMusicPage's ViewPager2.
 *
 * Verified against FaceWidgetMusicPage.smali, pages/music/p.smali, and the unfiltered
 * keyguard_music_container hierarchy dump:
 *  - Never hooks pages/music/m or its ViewHolder (Smali not supplied).
 *  - Never calls setOnHierarchyChangeListener on ViewPager2's inner RecyclerView (to avoid
 *    clobbering internal listeners) and never calls setTag() on FaceWidgetMusicPage (which
 *    overrides getTag(): String).
 *  - Never adds child views to keyguard_music_container (p.t() calls removeAllViews()) or
 *    facewidget_music_page_container.
 *  - Temporarily suppresses alpha of both facewidget_music_background and
 *    facewidget_album_art_background while blur is active so native card backgrounds never
 *    obscure the unified frosted-glass backdrop. Restores saved alphas immediately when
 *    disabled, entering AOD, or when a card is detached/recycled.
 */
internal class MusicBackdropController(
    private val wallpaperProvider: WallpaperBlurProvider,
) {
    var readStackedNotifsTopOnScreen: (() -> Int?)? = null

    private var musicContainerRef: WeakReference<ViewGroup>? = null
    private var musicPageRef: WeakReference<FrameLayout>? = null
    private var holderRef: WeakReference<ViewGroup>? = null
    private var viewPagerRef: WeakReference<ViewGroup>? = null
    private var recyclerViewRef: WeakReference<ViewGroup>? = null
    private var hostContextRef: WeakReference<Context>? = null
    private var preDrawAttachedTo: WeakReference<ViewTreeObserver>? = null

    private var cachedIdsResourcesRef: WeakReference<Resources>? = null
    private var resolvedIds: MusicViewIds? = null

    private val trackedCards = WeakHashMap<ViewGroup, CardState>()

    private var config: BlurConfig = BlurConfig()
    private var isAodOrHiddenState: Boolean = false
    private var isDozing: Boolean = false
    private var isStatusViewVisible: Boolean = true
    private var isMusicContainerVisible: Boolean = true
    private var isKeyguardState: Boolean = true
    private var isBlurReduced: Boolean = false
    private var isWhiteWallpaper: Boolean = false
    private var isExpandedMode: Boolean = true
    private var isTransparencyDark: Boolean = false
    private var darkAmount: Float = 0f

    private var notifStackExpanded: Boolean = false
    private var shadeOrQsExpanded: Boolean = false
    private var savedNativeTranslationY: Float = 0f
    private var hasSavedNativeTranslationY: Boolean = false
    private var appliedBottomTranslationY: Float? = null
    private var isBottomPlaced: Boolean = false
    private var bottomMoveAnimator: ValueAnimator? = null
    private var bottomAnimTargetY: Float = Float.NaN
    private var groupTransitionActive: Boolean = false
    private var groupCollapsedY: Float = 0f
    private var groupExpandedY: Float = 0f
    private val parentScreenLoc = IntArray(2)

    private val scratchRect = RectF()
    private val winLoc = IntArray(2)
    private var isSyncing: Boolean = false

    private data class MusicViewIds(
        val pageContainer: Int,
        val musicBackground: Int,
        val albumArtBackground: Int,
        val smallExpandContainer: Int,
        val singleContainer: Int,
    )

    private class CardState(
        val containerRef: WeakReference<ViewGroup>,
        val musicBgRef: WeakReference<View>?,
        val albumArtBgRef: WeakReference<View>?,
        val smallExpandRef: WeakReference<View>?,
        val singleRef: WeakReference<View>?,
        val drawable: CardBackdropDrawable,
        var savedOriginalBackground: Drawable?,
        var savedMusicBgAlpha: Float = 1f,
        var savedAlbumArtBgAlpha: Float = 1f,
        var isOverridingMusicBg: Boolean = false,
        var isOverridingAlbumArt: Boolean = false,
        var lastWinX: Int = Int.MIN_VALUE,
        var lastWinY: Int = Int.MIN_VALUE,
    )

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (!isSyncing) {
            sync(requestWallpaperIfMissing = false)
        }
    }

    private val cardDetachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) {
            if (v is ViewGroup) {
                val state = trackedCards.remove(v)
                if (state != null) {
                    cleanupCard(v, state)
                }
            }
        }
    }

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        try {
            if (!isSyncing) {
                val page = musicPageRef?.get()
                if (page != null && page.isAttachedToWindow) {
                    syncPreDraw(page)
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

    fun attachMusicContainer(container: ViewGroup?) {
        if (container == null) return
        val prev = musicContainerRef?.get()
        if (prev !== container) {
            prev?.removeOnLayoutChangeListener(layoutListener)
            musicContainerRef = WeakReference(container)
            hasSavedNativeTranslationY = false
            appliedBottomTranslationY = null
            isBottomPlaced = false
            container.addOnLayoutChangeListener(layoutListener)
        }
        syncMusicBottomPlacement(animate = false)
    }

    fun updateKeyguardState(onKeyguard: Boolean) {
        if (isKeyguardState != onKeyguard) {
            isKeyguardState = onKeyguard
            if (!onKeyguard) {
                syncMusicBottomPlacement(animate = false)
            } else {
                sync(requestWallpaperIfMissing = false)
            }
        }
    }

    fun isPointInVisibleMusicContainer(panelView: View, x: Float, y: Float): Boolean {
        if (!isStatusViewVisible || !isMusicContainerVisible) return false
        val container = resolveMusicContainer() ?: return false
        if (!container.isAttachedToWindow ||
            container.visibility != View.VISIBLE ||
            container.alpha <= ALPHA_EPSILON ||
            container.width <= 0 ||
            container.height <= 0
        ) {
            return false
        }
        val page = musicPageRef?.get()
        if (page != null && page.visibility != View.VISIBLE) return false
        val holder = holderRef?.get()
        if (holder != null && holder.visibility != View.VISIBLE) return false

        panelView.getLocationOnScreen(parentScreenLoc)
        container.getLocationOnScreen(winLoc)
        val screenX = x + parentScreenLoc[0]
        val screenY = y + parentScreenLoc[1]
        return screenX >= winLoc[0] &&
            screenX <= winLoc[0] + container.width &&
            screenY >= winLoc[1] &&
            screenY <= winLoc[1] + container.height
    }

    fun onNotifStackLayoutChanged() {
        if (groupTransitionActive) return
        syncMusicBottomPlacement(animate = true, fromPreDraw = false)
    }

    fun updateStackInteractionState(stackExpanded: Boolean, shadeOrQs: Boolean) {
        val toggledExpanded = notifStackExpanded != stackExpanded
        val changed = toggledExpanded || shadeOrQsExpanded != shadeOrQs
        notifStackExpanded = stackExpanded
        shadeOrQsExpanded = shadeOrQs
        if (shadeOrQs && groupTransitionActive) {
            groupTransitionActive = false
        }
        if (changed && !groupTransitionActive) {
            syncMusicBottomPlacement(animate = toggledExpanded && !shadeOrQs, fromPreDraw = false)
        }
    }

    fun onGroupTransitionStart(expand: Boolean, finalStackedTopOnScreen: Int?) {
        notifStackExpanded = expand
        shadeOrQsExpanded = false
        val container = resolveMusicContainer() ?: return
        if (!container.isAttachedToWindow || !config.lockNotifStackEnabled) {
            groupTransitionActive = false
            return
        }
        bottomMoveAnimator?.cancel()
        bottomMoveAnimator = null
        bottomAnimTargetY = Float.NaN

        if (!hasSavedNativeTranslationY && appliedBottomTranslationY == null) {
            savedNativeTranslationY = container.translationY
            hasSavedNativeTranslationY = true
        }
        val parentView = container.parent as? View
        if (parentView is ViewGroup) {
            parentView.clipChildren = false
            parentView.clipToPadding = false
        }

        groupExpandedY = if (hasSavedNativeTranslationY) savedNativeTranslationY else 0f
        groupCollapsedY = computeBottomTargetTranslationY(container, finalStackedTopOnScreen)
        groupTransitionActive = true
    }

    fun onGroupTransitionTick(progress: Float) {
        if (!groupTransitionActive) return
        val container = resolveMusicContainer() ?: return
        if (!container.isAttachedToWindow) return
        val p = progress.coerceIn(0f, 1f)
        val value = groupCollapsedY + (groupExpandedY - groupCollapsedY) * p
        container.translationY = value
        appliedBottomTranslationY = value
        isBottomPlaced = p < 0.99f
        invalidateMusicCards()
    }

    fun onGroupTransitionEnd(expanded: Boolean) {
        if (!groupTransitionActive) return
        groupTransitionActive = false
        notifStackExpanded = expanded
        val container = resolveMusicContainer() ?: return
        if (!container.isAttachedToWindow) return
        if (expanded) {
            container.translationY = groupExpandedY
            appliedBottomTranslationY = null
            isBottomPlaced = false
        } else {
            container.translationY = groupCollapsedY
            appliedBottomTranslationY = groupCollapsedY
            isBottomPlaced = true
        }
        invalidateMusicCards()
    }

    fun updateConfig(newConfig: BlurConfig) {
        config = newConfig
        syncMusicBottomPlacement(animate = false)
        sync(requestWallpaperIfMissing = true)
    }

    fun updateDarkAmount(amount: Float) {
        val wasAod = darkAmount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        val nowAod = amount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        darkAmount = amount
        if (wasAod != nowAod) {
            syncMusicBottomPlacement(animate = false)
            if (nowAod) {
                hideAndRestoreAll()
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updateDozing(dozing: Boolean) {
        if (isDozing != dozing) {
            isDozing = dozing
            syncMusicBottomPlacement(animate = false)
            if (dozing) {
                hideAndRestoreAll()
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updatePageState(aodOrHidden: Boolean) {
        if (isAodOrHiddenState != aodOrHidden) {
            isAodOrHiddenState = aodOrHidden
            syncMusicBottomPlacement(animate = false)
            if (aodOrHidden) {
                hideAndRestoreAll()
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updateStatusViewVisible(visible: Boolean) {
        if (isStatusViewVisible != visible) {
            isStatusViewVisible = visible
            syncMusicBottomPlacement(animate = false)
            if (!visible) {
                hideAndRestoreAll()
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updateMusicContainerVisible(visible: Boolean) {
        if (isMusicContainerVisible != visible) {
            isMusicContainerVisible = visible
            syncMusicBottomPlacement(animate = false)
            if (!visible) {
                hideAndRestoreAll()
            } else {
                sync(requestWallpaperIfMissing = true)
            }
        }
    }

    fun updateBlurReduced(reduced: Boolean) {
        if (isBlurReduced != reduced) {
            isBlurReduced = reduced
            sync(requestWallpaperIfMissing = !reduced)
        }
    }

    fun updateWhiteWallpaper(whiteWallpaper: Boolean) {
        if (isWhiteWallpaper != whiteWallpaper) {
            isWhiteWallpaper = whiteWallpaper
            sync(requestWallpaperIfMissing = false)
        }
    }

    fun updateMusicAppearanceFlags(expanded: Boolean?, transparencyDark: Boolean?) {
        var changed = false
        if (expanded != null && isExpandedMode != expanded) {
            isExpandedMode = expanded
            changed = true
        }
        if (transparencyDark != null && isTransparencyDark != transparencyDark) {
            isTransparencyDark = transparencyDark
            changed = true
        }
        if (changed) {
            sync(requestWallpaperIfMissing = false)
        }
    }

    fun attachMusicPage(page: FrameLayout, holder: ViewGroup?, viewPager: ViewGroup?) {
        val prevPage = musicPageRef?.get()
        val prevHolder = holderRef?.get()
        val prevPager = viewPagerRef?.get()

        if (prevPage !== page) {
            detachPreDraw()
            prevPage?.removeOnLayoutChangeListener(layoutListener)
            clearAllCards()
            musicPageRef = WeakReference(page)
            page.addOnLayoutChangeListener(layoutListener)
        }

        val pageParent = page.parent as? ViewGroup
        if (pageParent != null && musicContainerRef?.get() == null) {
            attachMusicContainer(pageParent)
        }

        if (prevHolder !== holder) {
            prevHolder?.removeOnLayoutChangeListener(layoutListener)
            holder?.addOnLayoutChangeListener(layoutListener)
            holderRef = holder?.let { WeakReference(it) }
        }

        if (prevPager !== viewPager) {
            clearAllCards()
            prevPager?.removeOnLayoutChangeListener(layoutListener)
            viewPager?.addOnLayoutChangeListener(layoutListener)
            viewPagerRef = viewPager?.let { WeakReference(it) }
            recyclerViewRef = (viewPager?.getChildAt(0) as? ViewGroup)?.let { WeakReference(it) }
        } else if (recyclerViewRef?.get() == null && viewPager != null) {
            recyclerViewRef = (viewPager.getChildAt(0) as? ViewGroup)?.let { WeakReference(it) }
        }

        if (preDrawAttachedTo?.get()?.isAlive != true) {
            val vto = page.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnPreDrawListener(preDrawListener)
                preDrawAttachedTo = WeakReference(vto)
            }
        }

        syncMusicBottomPlacement(animate = false)
        sync(requestWallpaperIfMissing = true)
    }

    fun isAttachedTo(page: FrameLayout): Boolean = musicPageRef?.get() === page

    fun detach() {
        restoreMusicContainerImmediately()
        musicContainerRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        musicContainerRef = null
        detachPreDraw()
        musicPageRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        holderRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        viewPagerRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        clearAllCards()
        musicPageRef = null
        holderRef = null
        viewPagerRef = null
        recyclerViewRef = null
    }

    fun hideAndRestoreAll() {
        if (trackedCards.isEmpty()) return
        val entries = trackedCards.entries.toList()
        for ((container, state) in entries) {
            restoreNativeBackgrounds(state)
            val changed = state.drawable.setHidden()
            if (isDisabledByUser() && container.background === state.drawable) {
                container.background = state.savedOriginalBackground
                state.savedOriginalBackground = null
            } else if (changed) {
                container.invalidate()
            }
        }
    }

    private fun detachPreDraw() {
        val vto = preDrawAttachedTo?.get()
        if (vto != null && vto.isAlive) {
            vto.removeOnPreDrawListener(preDrawListener)
        }
        preDrawAttachedTo = null
    }

    private fun clearAllCards() {
        if (trackedCards.isEmpty()) return
        val entries = trackedCards.entries.toList()
        trackedCards.clear()
        for ((container, state) in entries) {
            cleanupCard(container, state)
        }
    }

    private fun cleanupCard(container: ViewGroup, state: CardState) {
        container.removeOnLayoutChangeListener(layoutListener)
        container.removeOnAttachStateChangeListener(cardDetachListener)
        restoreNativeBackgrounds(state)
        state.drawable.release()
        if (container.background === state.drawable) {
            container.background = state.savedOriginalBackground
        }
        state.savedOriginalBackground = null
    }

    private fun isDisabledByUser(): Boolean {
        return !config.musicBlurEnabled
    }

    private fun shouldHideGlobally(page: FrameLayout): Boolean {
        val holder = holderRef?.get()
        return isDisabledByUser() ||
            isAodOrHiddenState ||
            isDozing ||
            !isStatusViewVisible ||
            !isMusicContainerVisible ||
            !page.isAttachedToWindow ||
            page.visibility != View.VISIBLE ||
            (holder != null && holder.visibility != View.VISIBLE) ||
            darkAmount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
    }

    /**
     * FaceWidgetMusicPage.getIndicatorDrawableId() uses light/white icons & text whenever
     * expanded (g0) or transparency-dark (T) is true; otherwise contrast follows wallpaper.
     */
    private fun shouldUseDarkTint(): Boolean {
        return isExpandedMode || isTransparencyDark || !isWhiteWallpaper
    }

    fun sync(requestWallpaperIfMissing: Boolean) {
        if (isSyncing) return
        val page = musicPageRef?.get()
        if (page == null) {
            syncMusicBottomPlacement(animate = false)
            return
        }
        isSyncing = true
        try {
            syncMusicBottomPlacement(animate = false)
            if (shouldHideGlobally(page)) {
                hideAndRestoreAll()
                return
            }

            val recycler = resolveRecyclerView() ?: return
            val ids = resolveIds(page.context)
            refreshTrackedCards(recycler, ids, page.resources.displayMetrics.density)
            if (trackedCards.isEmpty()) return

            val hostCtx = hostContextRef?.get() ?: page.context
            val (displayW, displayH) = BackdropGeometry.readDisplaySize(hostCtx)
            val snapshot = if (isBlurReduced) null else wallpaperProvider.getCached(displayW, displayH)
            val opacity = config.musicBlurOpacity.coerceIn(0f, 1f)
            val darkTint = shouldUseDarkTint()
            val minDim = BackdropGeometry.MIN_TARGET_DIM_DP * page.resources.displayMetrics.density

            var anyVisibleCard = false
            for ((container, state) in trackedCards.entries.toList()) {
                if (!container.isAttachedToWindow || container.visibility != View.VISIBLE ||
                    container.width <= 0 || container.height <= 0
                ) {
                    restoreNativeBackgrounds(state)
                    if (state.drawable.setHidden()) container.invalidate()
                    continue
                }

                val bounds = resolveCardBounds(container, state, scratchRect)
                if (bounds == null || bounds.width() < minDim || bounds.height() < minDim) {
                    restoreNativeBackgrounds(state)
                    if (state.drawable.setHidden()) container.invalidate()
                    continue
                }

                anyVisibleCard = true
                if (container.background !== state.drawable) {
                    state.savedOriginalBackground = container.background
                    container.background = state.drawable
                }
                suppressNativeBackgrounds(state)

                val changed = state.drawable.updateState(
                    left = bounds.left,
                    top = bounds.top,
                    right = bounds.right,
                    bottom = bounds.bottom,
                    opacity = opacity,
                    darkTint = darkTint,
                    blurReduced = isBlurReduced,
                    snapshot = snapshot,
                    displayWidth = displayW,
                    displayHeight = displayH,
                )
                if (changed) {
                    container.invalidate()
                }
            }

            if (anyVisibleCard && snapshot == null && !isBlurReduced &&
                requestWallpaperIfMissing && displayW > 0 && displayH > 0
            ) {
                wallpaperProvider.loadAsync(hostCtx, displayW, displayH) { loaded ->
                    val currentPage = musicPageRef?.get() ?: return@loadAsync
                    if (loaded != null && !isBlurReduced && !shouldHideGlobally(currentPage)) {
                        sync(requestWallpaperIfMissing = false)
                    }
                }
            }
        } finally {
            isSyncing = false
        }
    }

    private fun syncPreDraw(page: FrameLayout) {
        syncMusicBottomPlacement(animate = false, fromPreDraw = true)
        if (shouldHideGlobally(page)) {
            if (trackedCards.values.any {
                    it.isOverridingMusicBg || it.isOverridingAlbumArt || it.drawable.isVisibleToDraw
                }
            ) {
                hideAndRestoreAll()
            }
            return
        }

        val recycler = resolveRecyclerView() ?: return
        val ids = resolveIds(page.context)
        var discoveredNewCard = false
        for (i in 0 until recycler.childCount) {
            val child = recycler.getChildAt(i)
            val card = findCardContainer(child, ids.pageContainer) ?: continue
            if (!trackedCards.containsKey(card)) {
                discoveredNewCard = true
                break
            }
        }
        if (discoveredNewCard) {
            sync(requestWallpaperIfMissing = false)
            return
        }

        val density = page.resources.displayMetrics.density
        val minDim = BackdropGeometry.MIN_TARGET_DIM_DP * density
        val iterator = trackedCards.entries.iterator()
        while (iterator.hasNext()) {
            val (container, state) = iterator.next()
            if (!container.isAttachedToWindow) {
                iterator.remove()
                cleanupCard(container, state)
                continue
            }
            if (container.visibility != View.VISIBLE || container.width <= 0 || container.height <= 0) {
                continue
            }
            // Keep Samsung's adapter rebinds from flashing opaque backgrounds (preserving album art when expanded).
            if (state.drawable.isVisibleToDraw) {
                suppressNativeBackgrounds(state)
            }
            val bounds = resolveCardBounds(container, state, scratchRect)
            if (bounds != null && bounds.width() >= minDim && bounds.height() >= minDim) {
                val boundsChanged = state.drawable.hasBoundsChanged(
                    bounds.left,
                    bounds.top,
                    bounds.right,
                    bounds.bottom,
                )
                container.getLocationInWindow(winLoc)
                val moved = winLoc[0] != state.lastWinX || winLoc[1] != state.lastWinY
                if (boundsChanged) {
                    state.lastWinX = winLoc[0]
                    state.lastWinY = winLoc[1]
                    sync(requestWallpaperIfMissing = false)
                    return
                } else if (moved && state.drawable.isVisibleToDraw && container.isShown) {
                    state.lastWinX = winLoc[0]
                    state.lastWinY = winLoc[1]
                    container.invalidate()
                }
            }
        }
    }

    private fun resolveRecyclerView(): ViewGroup? {
        val current = recyclerViewRef?.get()
        if (current != null && current.isAttachedToWindow) return current
        val pager = viewPagerRef?.get() ?: return null
        val inner = pager.getChildAt(0) as? ViewGroup ?: return null
        recyclerViewRef = WeakReference(inner)
        return inner
    }

    private fun refreshTrackedCards(recycler: ViewGroup, ids: MusicViewIds, density: Float) {
        val iterator = trackedCards.entries.iterator()
        while (iterator.hasNext()) {
            val (container, state) = iterator.next()
            if (!container.isAttachedToWindow || !isDescendantOf(container, recycler)) {
                iterator.remove()
                cleanupCard(container, state)
            }
        }

        for (i in 0 until recycler.childCount) {
            val child = recycler.getChildAt(i)
            val card = findCardContainer(child, ids.pageContainer) ?: continue
            if (trackedCards.containsKey(card)) continue

            val musicBg = card.findViewById<View>(ids.musicBackground)
            val albumArtBg = card.findViewById<View>(ids.albumArtBackground)
            val smallExpand = card.findViewById<View>(ids.smallExpandContainer)
            val single = card.findViewById<View>(ids.singleContainer)
            val drawable = CardBackdropDrawable(
                containerRef = WeakReference(card),
                cornerRadiusPx = CORNER_RADIUS_DP * density,
                blurRadiusPx = BackdropGeometry.BLUR_RADIUS_DP * density,
                strokeWidthPx = max(1f, density),
            )
            val state = CardState(
                containerRef = WeakReference(card),
                musicBgRef = musicBg?.let { WeakReference(it) },
                albumArtBgRef = albumArtBg?.let { WeakReference(it) },
                smallExpandRef = smallExpand?.let { WeakReference(it) },
                singleRef = single?.let { WeakReference(it) },
                drawable = drawable,
                savedOriginalBackground = card.background,
                savedMusicBgAlpha = musicBg?.alpha?.takeIf { it >= MIN_SAVED_ALPHA } ?: 1f,
                savedAlbumArtBgAlpha = albumArtBg?.alpha?.takeIf { it >= MIN_SAVED_ALPHA } ?: 1f,
            )
            trackedCards[card] = state
            card.addOnLayoutChangeListener(layoutListener)
            card.addOnAttachStateChangeListener(cardDetachListener)
        }
    }

    private fun findCardContainer(child: View, containerId: Int): ViewGroup? {
        if (child is ViewGroup && child.id == containerId) return child
        return child.findViewById<View>(containerId) as? ViewGroup
    }

    private fun isDescendantOf(view: View, ancestor: ViewGroup): Boolean {
        var current = view.parent
        var depth = 0
        while (current != null && depth < 6) {
            if (current === ancestor) return true
            current = current.parent
            depth += 1
        }
        return false
    }

    private fun resolveCardBounds(container: ViewGroup, state: CardState, outRect: RectF): RectF? {
        val candidates = arrayOf(
            state.musicBgRef?.get(),
            state.singleRef?.get(),
            state.smallExpandRef?.get(),
        )
        for (target in candidates) {
            if (target != null && target.visibility == View.VISIBLE &&
                target.width > 0 && target.height > 0 &&
                BackdropGeometry.mapDescendantBounds(container, target, outRect)
            ) {
                return outRect
            }
        }
        return null
    }

    private fun suppressNativeBackgrounds(state: CardState) {
        val bg = state.musicBgRef?.get()
        if (bg != null && bg.alpha > ALPHA_EPSILON) {
            if (bg.alpha >= MIN_SAVED_ALPHA) {
                state.savedMusicBgAlpha = bg.alpha
            }
            bg.alpha = 0f
            state.isOverridingMusicBg = true
        }
        if (isExpandedMode) {
            restoreAlbumArtBackground(state)
        } else {
            val art = state.albumArtBgRef?.get()
            if (art != null && art.alpha > ALPHA_EPSILON) {
                if (art.alpha >= MIN_SAVED_ALPHA) {
                    state.savedAlbumArtBgAlpha = art.alpha
                }
                art.alpha = 0f
                state.isOverridingAlbumArt = true
            }
        }
    }

    private fun restoreAlbumArtBackground(state: CardState) {
        if (state.isOverridingAlbumArt) {
            state.isOverridingAlbumArt = false
            state.albumArtBgRef?.get()?.let { art ->
                if (art.alpha <= ALPHA_EPSILON) {
                    art.alpha = state.savedAlbumArtBgAlpha
                }
            }
        }
    }

    private fun restoreNativeBackgrounds(state: CardState) {
        if (state.isOverridingMusicBg) {
            state.isOverridingMusicBg = false
            state.musicBgRef?.get()?.let { bg ->
                if (bg.alpha <= ALPHA_EPSILON) {
                    bg.alpha = state.savedMusicBgAlpha
                }
            }
        }
        restoreAlbumArtBackground(state)
    }

    @SuppressLint("DiscouragedApi")
    private fun resolveIds(context: Context): MusicViewIds {
        val res = context.resources
        val cached = resolvedIds
        if (cached != null && cachedIdsResourcesRef?.get() === res) {
            return cached
        }
        fun lookup(name: String, fallback: Int): Int {
            val byCtx = res.getIdentifier(name, "id", context.packageName)
            if (byCtx != 0) return byCtx
            val byClockPack = res.getIdentifier(name, "id", PrefsContract.CLOCKPACK_PACKAGE)
            return if (byClockPack != 0) byClockPack else fallback
        }
        val ids = MusicViewIds(
            pageContainer = lookup("facewidget_music_page_container", FALLBACK_ID_PAGE_CONTAINER),
            musicBackground = lookup("facewidget_music_background", FALLBACK_ID_MUSIC_BG),
            albumArtBackground = lookup("facewidget_album_art_background", FALLBACK_ID_ALBUM_ART_BG),
            smallExpandContainer = lookup("facewidget_music_container_small_expand", FALLBACK_ID_SMALL_EXPAND),
            singleContainer = lookup("facewidget_music_container_single", FALLBACK_ID_SINGLE),
        )
        cachedIdsResourcesRef = WeakReference(res)
        resolvedIds = ids
        return ids
    }

    private fun resolveMusicContainer(): ViewGroup? {
        val current = musicContainerRef?.get()
        if (current != null && current.isAttachedToWindow) return current
        val fromPage = musicPageRef?.get()?.parent as? ViewGroup
        if (fromPage != null) {
            if (musicContainerRef?.get() !== fromPage) {
                musicContainerRef = WeakReference(fromPage)
                fromPage.addOnLayoutChangeListener(layoutListener)
            }
            return fromPage
        }
        return current
    }

    private fun shouldPlaceMusicAtBottom(container: ViewGroup): Boolean {
        val page = musicPageRef?.get()
        val holder = holderRef?.get()
        return config.lockNotifStackEnabled &&
            !notifStackExpanded &&
            !shadeOrQsExpanded &&
            isKeyguardState &&
            !isAodOrHiddenState &&
            !isDozing &&
            isStatusViewVisible &&
            isMusicContainerVisible &&
            darkAmount <= BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD &&
            container.isAttachedToWindow &&
            container.visibility == View.VISIBLE &&
            container.height > 0 &&
            (page == null || page.visibility == View.VISIBLE) &&
            (holder == null || holder.visibility == View.VISIBLE)
    }

    private fun resolveMusicVisualBottomInsetPx(container: ViewGroup): Float {
        val containerH = container.height.toFloat()
        if (containerH <= 0f) return 0f
        var maxBottom = 0f
        for ((card, state) in trackedCards.entries) {
            if (!card.isAttachedToWindow || card.visibility != View.VISIBLE) continue
            val target = sequenceOf(
                state.musicBgRef?.get(),
                state.singleRef?.get(),
                state.smallExpandRef?.get(),
                card,
            ).firstOrNull { it != null && it.visibility == View.VISIBLE && it.height > 0 } ?: continue
            if (BackdropGeometry.mapDescendantBounds(container, target, scratchRect)) {
                if (scratchRect.bottom > maxBottom && scratchRect.bottom <= containerH + 2f) {
                    maxBottom = scratchRect.bottom
                }
            }
        }
        if (maxBottom <= 0f) return 0f
        return (containerH - maxBottom).coerceIn(0f, containerH * 0.35f)
    }

    private fun computeBottomTargetTranslationY(
        container: ViewGroup,
        stackedTopOnScreen: Int?,
    ): Float {
        val parentView = container.parent as? View
        val density = container.resources.displayMetrics.density
        val hostCtx = hostContextRef?.get() ?: container.context
        val containerAreaH = parentView?.height?.takeIf { it > 0 }
            ?: BackdropGeometry.readDisplaySize(hostCtx).second
        val musicH = container.height.toFloat()
        val visualBottomInset = resolveMusicVisualBottomInsetPx(container)

        val desiredBottomY = if (stackedTopOnScreen != null) {
            val parentTopOnScreen = if (parentView != null) {
                parentView.getLocationOnScreen(parentScreenLoc)
                parentScreenLoc[1]
            } else {
                0
            }
            (stackedTopOnScreen - parentTopOnScreen).toFloat() - MUSIC_NOTIF_GAP_DP * density
        } else {
            containerAreaH.toFloat() - MUSIC_BOTTOM_MARGIN_DP * density
        }

        var desiredTopY = desiredBottomY - musicH + visualBottomInset
        if (hasSavedNativeTranslationY) {
            val nativeTopY = container.top.toFloat() + savedNativeTranslationY
            if (desiredTopY < nativeTopY) {
                desiredTopY = nativeTopY
            }
        }
        return desiredTopY - container.top.toFloat()
    }

    private fun syncMusicBottomPlacement(animate: Boolean, fromPreDraw: Boolean = false) {
        if (groupTransitionActive) return
        val container = resolveMusicContainer() ?: return
        if (!container.isAttachedToWindow) return

        val runningAnim = bottomMoveAnimator
        if (runningAnim == null || !runningAnim.isRunning) {
            val applied = appliedBottomTranslationY
            if (applied == null || abs(container.translationY - applied) > 0.5f) {
                savedNativeTranslationY = container.translationY
                hasSavedNativeTranslationY = true
            }
        }

        if (shouldPlaceMusicAtBottom(container)) {
            val parentView = container.parent as? View
            if (parentView is ViewGroup) {
                parentView.clipChildren = false
                parentView.clipToPadding = false
            }
            val density = container.resources.displayMetrics.density
            val stackedTopOnScreen = readStackedNotifsTopOnScreen?.invoke()
            val targetTransY = computeBottomTargetTranslationY(container, stackedTopOnScreen)

            val wasBottom = isBottomPlaced
            isBottomPlaced = true
            val delta = abs(container.translationY - targetTransY)

            if (runningAnim?.isRunning == true) {
                // Never snap/cancel/retarget a live transition from preDraw.
                if (!fromPreDraw && abs(bottomAnimTargetY - targetTransY) > 6f) {
                    animateMusicTranslation(container, container.translationY, targetTransY, keepApplied = true)
                }
                return
            }

            // Only animate on explicit layout/state transitions — never trigger phantom slides from preDraw.
            val shouldAnimateSlide = animate &&
                delta > (if (wasBottom) 6f else 1f) &&
                (wasBottom || hasSavedNativeTranslationY)

            if (shouldAnimateSlide) {
                animateMusicTranslation(container, container.translationY, targetTransY, keepApplied = true)
            } else if (delta > 0.5f ||
                appliedBottomTranslationY == null ||
                abs(appliedBottomTranslationY!! - targetTransY) > 0.5f
            ) {
                container.translationY = targetTransY
                appliedBottomTranslationY = targetTransY
                invalidateMusicCards()
            }
        } else {
            val wasBottom = isBottomPlaced
            isBottomPlaced = false
            val targetNative = if (hasSavedNativeTranslationY) savedNativeTranslationY else 0f
            val canAnimateBack = notifStackExpanded &&
                !shadeOrQsExpanded &&
                isKeyguardState &&
                !isAodOrHiddenState &&
                !isDozing &&
                darkAmount <= BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD &&
                container.visibility == View.VISIBLE

            if (runningAnim?.isRunning == true && canAnimateBack) {
                // Let the running expand transition finish smoothly without preDraw snapping.
                if (abs(bottomAnimTargetY - targetNative) > 6f && !fromPreDraw) {
                    animateMusicTranslation(container, container.translationY, targetNative, keepApplied = false)
                }
                return
            }

            if (wasBottom || appliedBottomTranslationY != null) {
                if (animate && canAnimateBack && abs(container.translationY - targetNative) > 1f) {
                    animateMusicTranslation(container, container.translationY, targetNative, keepApplied = false)
                } else {
                    restoreMusicContainerImmediately()
                }
            }
        }
    }

    private fun animateMusicTranslation(
        container: ViewGroup,
        from: Float,
        to: Float,
        keepApplied: Boolean,
    ) {
        bottomMoveAnimator?.cancel()
        bottomAnimTargetY = to
        val anim = ValueAnimator.ofFloat(from, to).apply {
            duration = LockNotifStackController.GROUP_TRANSITION_DURATION_MS
            interpolator = LockNotifStackController.createGroupInterpolator()
            addUpdateListener { va ->
                val value = va.animatedValue as Float
                if (container.isAttachedToWindow) {
                    container.translationY = value
                    appliedBottomTranslationY = if (keepApplied) value else null
                    invalidateMusicCards()
                }
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    private var canceled = false
                    override fun onAnimationCancel(animation: Animator) {
                        canceled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (bottomMoveAnimator === animation) {
                            bottomMoveAnimator = null
                            bottomAnimTargetY = Float.NaN
                        }
                        if (!canceled && container.isAttachedToWindow) {
                            container.translationY = to
                            appliedBottomTranslationY = if (keepApplied) to else null
                            invalidateMusicCards()
                        }
                    }
                },
            )
        }
        bottomMoveAnimator = anim
        anim.start()
    }

    private fun restoreMusicContainerImmediately() {
        groupTransitionActive = false
        bottomMoveAnimator?.cancel()
        bottomMoveAnimator = null
        bottomAnimTargetY = Float.NaN
        val container = musicContainerRef?.get()
        if (container != null && (isBottomPlaced || appliedBottomTranslationY != null)) {
            if (hasSavedNativeTranslationY) {
                container.translationY = savedNativeTranslationY
            }
            invalidateMusicCards()
        }
        isBottomPlaced = false
        appliedBottomTranslationY = null
    }

    private fun invalidateMusicCards() {
        for ((card, state) in trackedCards.entries.toList()) {
            if (card.isAttachedToWindow && state.drawable.isVisibleToDraw) {
                card.invalidate()
            }
        }
    }

    private class CardBackdropDrawable(
        private val containerRef: WeakReference<ViewGroup>,
        private val cornerRadiusPx: Float,
        private val blurRadiusPx: Float,
        strokeWidthPx: Float,
    ) : Drawable() {

        var isVisibleToDraw: Boolean = false
            private set

        private val pillRect = RectF()
        private var opacity: Float = 0f
        private var darkTint: Boolean = true
        private var blurReduced: Boolean = false
        private var snapshot: WallpaperBlurProvider.WallpaperSnapshot? = null
        private var displayWidth: Int = 0
        private var displayHeight: Int = 0

        private val winLoc = IntArray(2)
        private val matrix = Matrix()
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
                (renderNodeHelper as? RenderNodeBlurHelper)?.clearEffect()
            }
            return true
        }

        fun hasBoundsChanged(left: Float, top: Float, right: Float, bottom: Float): Boolean {
            return abs(pillRect.left - left) > 1f ||
                abs(pillRect.top - top) > 1f ||
                abs(pillRect.right - right) > 1f ||
                abs(pillRect.bottom - bottom) > 1f
        }

        fun updateState(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            opacity: Float,
            darkTint: Boolean,
            blurReduced: Boolean,
            snapshot: WallpaperBlurProvider.WallpaperSnapshot?,
            displayWidth: Int,
            displayHeight: Int,
        ): Boolean {
            val changed = !isVisibleToDraw ||
                hasBoundsChanged(left, top, right, bottom) ||
                abs(this.opacity - opacity) > 0.005f ||
                this.darkTint != darkTint ||
                this.blurReduced != blurReduced ||
                this.snapshot?.bitmap !== snapshot?.bitmap ||
                this.snapshot?.isPreBlurred != snapshot?.isPreBlurred ||
                this.displayWidth != displayWidth ||
                this.displayHeight != displayHeight

            if (((blurReduced && !this.blurReduced) ||
                    (snapshot?.isPreBlurred == true && this.snapshot?.isPreBlurred != true)) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ) {
                (renderNodeHelper as? RenderNodeBlurHelper)?.clearEffect()
            }

            isVisibleToDraw = true
            pillRect.set(left, top, right, bottom)
            this.opacity = opacity
            this.darkTint = darkTint
            this.blurReduced = blurReduced
            this.snapshot = snapshot
            this.displayWidth = displayWidth
            this.displayHeight = displayHeight
            return changed
        }

        fun release() {
            isVisibleToDraw = false
            snapshot = null
            glassPainter.release()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (renderNodeHelper as? RenderNodeBlurHelper)?.release()
                renderNodeHelper = null
            }
        }

        override fun draw(canvas: Canvas) {
            if (!isVisibleToDraw || pillRect.isEmpty) {
                return
            }
            val snap = snapshot
            val bmp = snap?.bitmap?.takeIf { !it.isRecycled }
            val container = containerRef.get()
            if (!blurReduced && bmp != null && container != null) {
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
                        glassPainter.draw(
                            canvas = canvas,
                            rect = pillRect,
                            cornerRadiusPx = cornerRadiusPx,
                            blurredBitmap = bmp,
                            shaderMatrix = matrix,
                            tintColor = tint,
                            strokeColor = stroke,
                            tintOpacity = opacity,
                            visibilityAlpha = 1f,
                        )
                        return
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canvas.isHardwareAccelerated) {
                    val pillWinX = winLoc[0] + pillRect.left
                    val pillWinY = winLoc[1] + pillRect.top
                    if (BackdropGeometry.computeCenterCropMatrix(
                            bmp.width,
                            bmp.height,
                            refW,
                            refH,
                            pillWinX,
                            pillWinY,
                            matrix,
                        )
                    ) {
                        val helper = (renderNodeHelper as? RenderNodeBlurHelper)
                            ?: RenderNodeBlurHelper(cornerRadiusPx, blurRadiusPx).also { renderNodeHelper = it }
                        helper.draw(
                            canvas = canvas,
                            left = pillRect.left,
                            top = pillRect.top,
                            width = pillRect.width().roundToInt(),
                            height = pillRect.height().roundToInt(),
                            bitmap = bmp,
                            matrix = matrix,
                            paint = bitmapPaint,
                            tintColor = BackdropGeometry.scaleColorAlpha(tint, opacity),
                            alpha = 1f,
                        )
                        return
                    }
                }
            }

            val fallbackCtx = containerRef.get()?.context
            val fill = if (fallbackCtx != null) {
                BackdropGeometry.fallbackTintForMode(fallbackCtx)
            } else {
                BackdropGeometry.TINT_LIGHT_WALLPAPER_FALLBACK
            }
            fillPaint.color = BackdropGeometry.scaleColorAlpha(fill, 0.28f + 0.55f * opacity)
            canvas.drawRoundRect(pillRect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private class RenderNodeBlurHelper(
        private val cornerRadiusPx: Float,
        private val blurRadiusPx: Float,
    ) {
        private val node = RenderNode("LockBlurMusic")
        private val outline = Outline()
        private var hasEffect = false
        private var lastW = -1
        private var lastH = -1

        fun draw(
            canvas: Canvas,
            left: Float,
            top: Float,
            width: Int,
            height: Int,
            bitmap: Bitmap,
            matrix: Matrix,
            paint: Paint,
            tintColor: Int,
            alpha: Float,
        ) {
            if (width <= 0 || height <= 0) return
            if (width != lastW || height != lastH) {
                lastW = width
                lastH = height
                node.setPosition(0, 0, width, height)
                outline.setRoundRect(0, 0, width, height, cornerRadiusPx)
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
        private const val CORNER_RADIUS_DP = 24f
        private const val MUSIC_BOTTOM_MARGIN_DP = 132f
        private const val MUSIC_NOTIF_GAP_DP = 6f
        private const val ALPHA_EPSILON = 0.001f
        private const val MIN_SAVED_ALPHA = 0.05f

        // Verified fallback IDs from unfiltered keyguard_music_container dumpsys.
        private const val FALLBACK_ID_PAGE_CONTAINER = 0x7f0a02b7
        private const val FALLBACK_ID_MUSIC_BG = 0x7f0a02aa
        private const val FALLBACK_ID_ALBUM_ART_BG = 0x7f0a0289
        private const val FALLBACK_ID_SMALL_EXPAND = 0x7f0a02ad
        private const val FALLBACK_ID_SINGLE = 0x7f0a02ac
    }
}

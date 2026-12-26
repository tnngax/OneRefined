package com.example.hook

import android.appwidget.AppWidgetHostView
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.VectorDrawable
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.example.data.PrefsContract
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Converts One UI Home app icons into a dark-mode aesthetic:
 * - Adaptive icons (whether supplied directly as [AdaptiveIconDrawable], wrapped in another
 *   [Drawable], or resolved from [PackageManager] / [LauncherApps] when HoneySpace pre-flattens
 *   icons into a [BitmapDrawable]): `#151515` dark background plate + the exact original
 *   foreground drawable without altering foreground colors.
 * - Non-adaptive icons (or icons without a resolvable adaptive icon/foreground): left completely
 *   untouched in their default appearance.
 *
 * Skips transparent placeholder drawables.
 */
internal class HomeDarkIconController {

    @Volatile
    private var enabled: Boolean = PrefsContract.DEFAULT_HOME_DARK_ICONS_ENABLED

    @Volatile
    private var folderIconViewClassRef: Class<*>? = null

    private val cacheLock = Any()
    private val rawIcons = WeakHashMap<View, Drawable>()
    private val viewCache = WeakHashMap<View, CachedEntry>()
    private val externalViewCache = WeakHashMap<View, CachedEntry>()
    private val nonAdaptiveViewCache = WeakHashMap<View, Drawable>()
    private val retryAttempted = WeakHashMap<View, Drawable>()
    private val folderIconViews = WeakHashMap<View, Unit>()
    private val folderIconRawIcons = WeakHashMap<View, Drawable>()
    private val bitmapCache = LruCache<Int, Bitmap>(MAX_CACHED_BITMAPS)
    private val componentDarkCache = LruCache<String, ComponentCacheEntry>(MAX_CACHED_COMPONENTS)
    private val installedPackageCache = ConcurrentHashMap<String, Boolean>()
    private val visualMatchCache = LruCache<Int, VisualMatchCacheEntry>(MAX_CACHED_COMPONENTS)
    private val diskCache = HomeDarkIconDiskCache()

    @Volatile
    private var labelCandidatesMap: Map<String, List<ComponentEntry>>? = null

    @Volatile
    private var labelMapBuildAttempted = false

    @Volatile
    private var visualAppSamples: List<VisualAppSample>? = null

    @Volatile
    private var visualSamplesBuildAttempted = false

    private val diagLoggedCount = AtomicInteger(0)
    private val folderDiagCount = AtomicInteger(0)
    private val visualMatchLogCount = AtomicInteger(0)

    private class CachedEntry(
        val raw: Drawable,
        val dark: DarkIconBitmapDrawable,
        val usedAdaptiveLookup: Boolean,
    )

    internal class ComponentEntry(
        val componentName: ComponentName,
        val userHandle: UserHandle?,
    )

    private class ComponentCacheEntry(
        val bitmap: Bitmap?,
        val isAdaptive: Boolean,
        val sample16: IntArray? = null,
        val lastUpdateTime: Long = 0L,
    )

    private class VisualAppSample(
        val entry: ComponentEntry,
        val sample16: IntArray,
    )

    private class VisualMatchCacheEntry(
        val entry: ComponentEntry?,
    )

    private class DarkIconBitmapDrawable(
        resources: Resources,
        bitmap: Bitmap,
    ) : BitmapDrawable(resources, bitmap)

    internal val isEnabled: Boolean
        get() = enabled

    fun setFolderIconViewClass(folderClass: Class<*>?) {
        folderIconViewClassRef = folderClass
    }

    fun updateSettings(enabled: Boolean) {
        val changed = this.enabled != enabled
        this.enabled = enabled
        if (!changed) return

        val snapshot = synchronized(cacheLock) {
            viewCache.clear()
            externalViewCache.clear()
            nonAdaptiveViewCache.clear()
            retryAttempted.clear()
            rawIcons.entries.toList()
        }
        val folderSnapshots = synchronized(cacheLock) {
            folderIconViews.keys.map { it to folderIconRawIcons[it] }
        }
        snapshot.forEach { (view, raw) ->
            view.post {
                runCatching {
                    XposedHelpers.callMethod(view, METHOD_SET_ICON, raw)
                }
            }
        }
        folderSnapshots.forEach { (folder, raw) ->
            folder.post {
                if (raw != null) {
                    runCatching {
                        XposedHelpers.callMethod(folder, METHOD_SET_ICON, raw)
                    }
                }
                folder.invalidate()
            }
        }
    }

    /**
     * Loads the persisted visual sample index off the main thread so first icon binds avoid
     * scanning all installed packages synchronously.
     */
    fun prewarmDiskCache(context: Context) {
        if (!enabled) return
        if (visualAppSamples != null || visualSamplesBuildAttempted) return
        val persisted = diskCache.readVisualSamples(context) ?: return
        if (persisted.isEmpty()) return
        synchronized(cacheLock) {
            if (visualAppSamples == null && !visualSamplesBuildAttempted) {
                visualSamplesBuildAttempted = true
                visualAppSamples = persisted.map {
                    VisualAppSample(
                        entry = ComponentEntry(it.componentName, it.userHandle),
                        sample16 = it.sample16,
                    )
                }
            }
        }
    }

    fun onPackageChanged(context: Context?, packageName: String) {
        if (packageName.isEmpty()) return
        diskCache.invalidatePackage(context, packageName)
        installedPackageCache.remove(packageName)
        val prefix = "$packageName/"
        val snapshot = componentDarkCache.snapshot()
        for (key in snapshot.keys) {
            if (key.startsWith(prefix)) {
                componentDarkCache.remove(key)
            }
        }
        synchronized(cacheLock) {
            nonAdaptiveViewCache.clear()
            visualMatchCache.evictAll()
            labelCandidatesMap = null
            labelMapBuildAttempted = false
            visualAppSamples = null
            visualSamplesBuildAttempted = false
        }
    }

    internal fun flushDiskCacheForTests() {
        diskCache.flushForTests()
    }

    internal fun clearDiskCacheForTests(context: Context) {
        diskCache.clearAll(context)
    }

    internal fun getDiskCacheDirForTests(context: Context) = diskCache.getCacheDir(context)

    fun onSetIcon(iconView: View, incoming: Drawable?): Drawable? {
        if (incoming == null) return null
        if (incoming is DarkIconBitmapDrawable) return incoming

        val folderCls = folderIconViewClassRef
        if (folderCls != null && folderCls.isInstance(iconView)) {
            synchronized(cacheLock) {
                folderIconViews[iconView] = Unit
                folderIconRawIcons[iconView] = incoming
            }
            if (!enabled) return incoming
            val existingFolder = synchronized(cacheLock) { viewCache[iconView] }
            if (existingFolder != null && existingFolder.raw === incoming) {
                return existingFolder.dark
            }
            val darkened = darkenClosedFolderCompositeIfLight(incoming, iconView.context) ?: return incoming
            val wrappedFolder = DarkIconBitmapDrawable(iconView.resources, darkened)
            synchronized(cacheLock) {
                viewCache[iconView] = CachedEntry(
                    raw = incoming,
                    dark = wrappedFolder,
                    usedAdaptiveLookup = false,
                )
            }
            return wrappedFolder
        }
        if (isTransparentDrawable(iconView)) return incoming

        synchronized(cacheLock) {
            rawIcons[iconView] = incoming
        }
        if (!enabled) return incoming

        val existing = synchronized(cacheLock) {
            viewCache[iconView]?.takeIf { it.raw === incoming }
        }
        if (existing != null) {
            return existing.dark
        }
        val knownNonAdaptive = synchronized(cacheLock) { nonAdaptiveViewCache[iconView] === incoming }
        if (knownNonAdaptive) {
            return incoming
        }

        val resolved = resolveDarkBitmapForView(
            context = iconView.context,
            view = iconView,
            incoming = incoming,
            allowLabelFallback = true,
        )
        if (resolved == null) {
            // HoneySpace may call IconView.setIcon() right before assigning item/tag/text metadata.
            // Schedule a single deferred retry to resolve an AdaptiveIconDrawable once bound;
            // non-adaptive icons remain untouched at default.
            if (shouldRetryDeferredBinding(iconView, incoming)) {
                iconView.post {
                    if (!enabled) return@post
                    val latestRaw = synchronized(cacheLock) { rawIcons[iconView] }
                    if (latestRaw !== incoming) return@post
                    val retryResolved = resolveDarkBitmapForView(
                        context = iconView.context,
                        view = iconView,
                        incoming = incoming,
                        allowLabelFallback = true,
                    )
                    if (retryResolved == null) {
                        synchronized(cacheLock) {
                            nonAdaptiveViewCache[iconView] = incoming
                        }
                        return@post
                    }
                    val retryWrapped = DarkIconBitmapDrawable(iconView.resources, retryResolved.bitmap)
                    synchronized(cacheLock) {
                        nonAdaptiveViewCache.remove(iconView)
                        viewCache[iconView] = CachedEntry(
                            raw = incoming,
                            dark = retryWrapped,
                            usedAdaptiveLookup = true,
                        )
                    }
                    runCatching {
                        XposedHelpers.callMethod(iconView, METHOD_SET_ICON, retryWrapped)
                    }
                }
            } else {
                synchronized(cacheLock) {
                    nonAdaptiveViewCache[iconView] = incoming
                }
            }
            return incoming
        }

        val wrapped = DarkIconBitmapDrawable(iconView.resources, resolved.bitmap)
        synchronized(cacheLock) {
            nonAdaptiveViewCache.remove(iconView)
            viewCache[iconView] = CachedEntry(
                raw = incoming,
                dark = wrapped,
                usedAdaptiveLookup = resolved.isAdaptive,
            )
        }
        return wrapped
    }

    internal fun transformBitmapIfNeeded(
        source: Bitmap?,
        context: Context? = null,
        infoHint: Any? = null,
    ): Bitmap? {
        if (!enabled || source == null || source.isRecycled) return source
        val srcW = source.width
        val srcH = source.height
        if (srcW <= 0 || srcH <= 0) return source
        // Never allocate giant pixel buffers for non-icon artwork/thumbnails/wallpapers.
        if (max(srcW, srcH) > MAX_DIRECT_BITMAP_PX) return source
        val software = if (source.config == Bitmap.Config.HARDWARE) {
            runCatching { source.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return source
        } else {
            source
        }
        return try {
            val hashKey = computeContentHash(software)
            bitmapCache.get(hashKey)?.let { cached ->
                if (!cached.isRecycled) {
                    return cached
                }
            }
            if (context != null) {
                diskCache.readBitmap(context, hashKey)?.let { diskBmp ->
                    bitmapCache.put(hashKey, diskBmp)
                    return diskBmp
                }
            }

            if (context != null) {
                val entryFromHint = if (infoHint != null) extractComponentEntryFromHint(infoHint, context) else null
                if (folderDiagCount.getAndIncrement() < 5 && infoHint != null) {
                    val hintSummary = if (infoHint is Array<*>) {
                        infoHint.filterNotNull().joinToString(",") { it.javaClass.simpleName }
                    } else {
                        infoHint.javaClass.name
                    }
                    XposedBridge.log(
                        "$LOG_TAG: FolderChild ${srcW}x${srcH} hint=$hintSummary entry=${entryFromHint?.componentName?.flattenToShortString()}"
                    )
                }
                val entry = entryFromHint ?: findAdaptiveEntryByVisualSample(context, software)
                if (entry != null) {
                    val size = max(srcW, srcH).coerceIn(MIN_ICON_SIZE_PX, MAX_ICON_SIZE_PX)
                    val adaptiveResult = resolveFromComponentEntry(
                        context = context,
                        entry = entry,
                        fallbackMaskBitmap = software,
                        size = size,
                    )
                    if (adaptiveResult != null) {
                        val sizedResult = if (adaptiveResult.width != srcW || adaptiveResult.height != srcH) {
                            runCatching {
                                Bitmap.createScaledBitmap(adaptiveResult, srcW, srcH, true)
                            }.getOrDefault(adaptiveResult)
                        } else {
                            adaptiveResult
                        }
                        bitmapCache.put(hashKey, sizedResult)
                        diskCache.writeBitmapAsync(context, hashKey, sizedResult)
                        return sizedResult
                    }
                }
                if (infoHint != null) {
                    val directAdaptive = extractAdaptiveDrawableFromHint(infoHint)
                    if (directAdaptive != null) {
                        val size = max(srcW, srcH).coerceIn(MIN_ICON_SIZE_PX, MAX_ICON_SIZE_PX)
                        val scaledFallback = if (srcW != size || srcH != size) {
                            runCatching { Bitmap.createScaledBitmap(software, size, size, true) }.getOrNull() ?: software
                        } else {
                            software
                        }
                        val ownsScaled = scaledFallback !== software
                        val darkAdaptive = try {
                            transformAdaptiveIcon(
                                adaptive = directAdaptive,
                                renderedFallback = scaledFallback,
                                size = size,
                                preferRenderedMask = true,
                            )
                        } finally {
                            if (ownsScaled) scaledFallback.recycle()
                        }
                        if (darkAdaptive != null) {
                            val sizedResult = if (darkAdaptive.width != srcW || darkAdaptive.height != srcH) {
                                runCatching {
                                    Bitmap.createScaledBitmap(darkAdaptive, srcW, srcH, true)
                                }.getOrDefault(darkAdaptive)
                            } else {
                                darkAdaptive
                            }
                            bitmapCache.put(hashKey, sizedResult)
                            diskCache.writeBitmapAsync(context, hashKey, sizedResult)
                            return sizedResult
                        }
                    }
                }
            }
            source
        } catch (_: OutOfMemoryError) {
            source
        } catch (_: Throwable) {
            source
        } finally {
            if (software !== source) software.recycle()
        }
    }

    internal fun transformBitmapForView(view: View, source: Bitmap?): Bitmap? {
        if (!enabled || source == null || source.isRecycled) return source
        val srcW = source.width
        val srcH = source.height
        if (srcW <= 0 || srcH <= 0) return source
        if (max(srcW, srcH) > MAX_DIRECT_BITMAP_PX) return source
        val software = if (source.config == Bitmap.Config.HARDWARE) {
            runCatching { source.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return source
        } else {
            source
        }
        return try {
            val key = computeContentHash(software)
            bitmapCache.get(key)?.let { cached ->
                if (!cached.isRecycled) {
                    return cached
                }
            }
            val context = view.context
            diskCache.readBitmap(context, key)?.let { diskBmp ->
                bitmapCache.put(key, diskBmp)
                return diskBmp
            }
            val entry = findComponentEntryInHierarchy(view, context)
                ?: findComponentByUniqueLabel(context, view, software, checkParents = true)
                ?: findAdaptiveEntryByVisualSample(context, software)
            if (entry != null) {
                val size = max(srcW, srcH).coerceIn(MIN_ICON_SIZE_PX, MAX_ICON_SIZE_PX)
                val adaptiveResult = resolveFromComponentEntry(
                    context = context,
                    entry = entry,
                    fallbackMaskBitmap = software,
                    size = size,
                )
                if (adaptiveResult != null) {
                    bitmapCache.put(key, adaptiveResult)
                    diskCache.writeBitmapAsync(context, key, adaptiveResult)
                    return adaptiveResult
                }
            }
            source
        } catch (_: OutOfMemoryError) {
            source
        } catch (_: Throwable) {
            source
        } finally {
            if (software !== source) software.recycle()
        }
    }

    internal fun transformDrawable(
        view: View,
        incoming: Drawable?,
        labelHint: String? = null,
        componentHint: Any? = null,
    ): Drawable? {
        if (incoming == null) return null
        if (incoming is DarkIconBitmapDrawable) return incoming
        if (!enabled) return incoming
        val existing = synchronized(cacheLock) { externalViewCache[view] }
        if (existing != null && existing.raw === incoming) {
            return existing.dark
        }
        val knownNonAdaptive = labelHint == null && componentHint == null &&
            synchronized(cacheLock) { nonAdaptiveViewCache[view] === incoming }
        if (knownNonAdaptive) {
            return incoming
        }
        val resolved = resolveDarkBitmapForView(
            context = view.context,
            view = view,
            incoming = incoming,
            allowLabelFallback = true,
            checkParentHierarchy = true,
            labelHint = labelHint,
            componentHint = componentHint,
        )
        if (resolved == null) {
            if (view is ImageView && shouldRetryDeferredBinding(view, incoming)) {
                view.post {
                    if (!enabled) return@post
                    if (view.drawable !== incoming) return@post
                    val retryResolved = resolveDarkBitmapForView(
                        context = view.context,
                        view = view,
                        incoming = incoming,
                        allowLabelFallback = true,
                        checkParentHierarchy = true,
                        labelHint = labelHint,
                        componentHint = componentHint,
                    )
                    if (retryResolved == null) {
                        synchronized(cacheLock) {
                            nonAdaptiveViewCache[view] = incoming
                        }
                        return@post
                    }
                    val retryWrapped = DarkIconBitmapDrawable(view.resources, retryResolved.bitmap)
                    synchronized(cacheLock) {
                        nonAdaptiveViewCache.remove(view)
                        externalViewCache[view] = CachedEntry(
                            raw = incoming,
                            dark = retryWrapped,
                            usedAdaptiveLookup = true,
                        )
                    }
                    view.setImageDrawable(retryWrapped)
                }
            }
            return incoming
        }
        val wrapped = DarkIconBitmapDrawable(view.resources, resolved.bitmap)
        synchronized(cacheLock) {
            nonAdaptiveViewCache.remove(view)
            externalViewCache[view] = CachedEntry(
                raw = incoming,
                dark = wrapped,
                usedAdaptiveLookup = resolved.isAdaptive,
            )
        }
        return wrapped
    }

    internal fun applyDarkIconsInContainer(container: ViewGroup) {
        if (!enabled) return
        val folderCls = folderIconViewClassRef
        val density = container.resources.displayMetrics.density
        fun walk(view: View, depth: Int) {
            if (depth < 0 || view.visibility != View.VISIBLE) return
            if (view is AppWidgetHostView) return
            if (folderCls != null && folderCls.isInstance(view)) return
            val rawTracked = synchronized(cacheLock) { rawIcons[view] }
            if (rawTracked != null) {
                val existing = synchronized(cacheLock) { viewCache[view] }
                if (existing == null || existing.raw !== rawTracked) {
                    view.post {
                        if (!enabled) return@post
                        runCatching {
                            XposedHelpers.callMethod(view, METHOD_SET_ICON, rawTracked)
                        }
                    }
                }
            }
            if (view is ImageView) {
                val current = view.drawable
                if (current != null &&
                    !isDarkIconDrawable(current) &&
                    view.colorFilter == null &&
                    view.imageTintList == null &&
                    isEligibleAppIconDrawable(current, density)
                ) {
                    val w = view.width
                    val h = view.height
                    val sizeOk = if (w > 0 && h > 0) {
                        val wDp = w / density
                        val hDp = h / density
                        wDp in 24f..110f && hDp in 24f..110f && min(wDp, hDp) / max(wDp, hDp) >= 0.78f
                    } else {
                        true
                    }
                    if (sizeOk) {
                        val replaced = transformDrawable(view, current)
                        if (replaced != null && replaced !== current) {
                            view.setImageDrawable(replaced)
                        }
                    }
                }
                return
            }
            if (view is ViewGroup && depth > 0) {
                for (i in 0 until view.childCount) {
                    walk(view.getChildAt(i), depth - 1)
                }
            }
        }
        walk(container, depth = 8)
    }

    internal fun isDarkIconDrawable(drawable: Drawable?): Boolean = drawable is DarkIconBitmapDrawable

    internal fun isEligibleAppIconDrawable(drawable: Drawable?, density: Float): Boolean {
        if (drawable == null || drawable is DarkIconBitmapDrawable) return false
        val target = unwrapDrawable(drawable)
        if (target is VectorDrawable ||
            target is AnimatedVectorDrawable ||
            target is ColorDrawable ||
            target is GradientDrawable ||
            target is RippleDrawable ||
            target is StateListDrawable
        ) {
            return false
        }
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        if (iw > 0 && ih > 0) {
            val minSide = min(iw, ih)
            val maxSide = max(iw, ih)
            if (minSide / density < 16f) return false
            if (minSide.toFloat() / maxSide < 0.78f) return false
        }
        return true
    }

    internal fun hasFilledPlateOrChromaticDrawable(drawable: Drawable): Boolean {
        val target = unwrapDrawable(drawable)
        if (target is AdaptiveIconDrawable || (target is LayerDrawable && hasAdaptiveLayer(target))) {
            return true
        }
        if (target is BitmapDrawable) {
            val bmp = target.bitmap
            if (bmp != null && !bmp.isRecycled) {
                return hasFilledPlateOrChromaticBitmap(bmp)
            }
        }
        val size = resolveRenderSize(drawable).coerceAtMost(64)
        val rendered = renderToBitmap(drawable, size) ?: return true
        return try {
            hasFilledPlateOrChromaticBitmap(rendered)
        } finally {
            rendered.recycle()
        }
    }

    internal fun hasFilledPlateOrChromaticBitmap(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        val w = bitmap.width
        val h = bitmap.height
        val soft = if (bitmap.config == Bitmap.Config.HARDWARE) {
            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return true
        } else {
            bitmap
        }
        return try {
            val pixels = IntArray(w * h)
            soft.getPixels(pixels, 0, w, 0, 0, w, h)
            var minX = w
            var maxX = -1
            var minY = h
            var maxY = -1
            var opaqueCount = 0
            var chromaticCount = 0
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val px = pixels[row + x]
                    val a = (px ushr 24) and 0xFF
                    if (a < 128) continue
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    if (a >= 160) {
                        opaqueCount += 1
                    }
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    val chroma = max(r, max(g, b)) - min(r, min(g, b))
                    if (chroma >= 28) {
                        chromaticCount += 1
                    }
                }
            }
            if (maxX < minX || maxY < minY) return false
            val area = (maxX - minX + 1) * (maxY - minY + 1)
            val fillRatio = opaqueCount.toFloat() / area.coerceAtLeast(1)
            fillRatio >= 0.40f || chromaticCount >= max(8, area / 20)
        } finally {
            if (soft !== bitmap) soft.recycle()
        }
    }

    private class ResolvedIcon(
        val bitmap: Bitmap,
        val isAdaptive: Boolean,
    )

    private fun resolveDarkBitmapForView(
        context: Context,
        view: View,
        incoming: Drawable,
        allowLabelFallback: Boolean,
        checkParentHierarchy: Boolean = false,
        labelHint: String? = null,
        componentHint: Any? = null,
    ): ResolvedIcon? {
        val target = unwrapDrawable(incoming)
        val size = resolveRenderSize(if (target is AdaptiveIconDrawable) target else incoming)

        // 1. Incoming drawable itself is already an AdaptiveIconDrawable or wraps one.
        if (target is AdaptiveIconDrawable || (target is LayerDrawable && hasAdaptiveLayer(target))) {
            val bmp = getOrCreateDarkBitmap(incoming, context = context)
            if (bmp != null) {
                return ResolvedIcon(bitmap = bmp, isAdaptive = true)
            }
        }

        // 2. HoneySpace frequently passes pre-flattened BitmapDrawables to IconView/Finder/Recents/WidgetPicker.
        //    Resolve the real unflattened AdaptiveIconDrawable via ComponentName, unique/disambiguated
        //    label, or visual adaptive icon matching.
        val directEntry = componentHint?.let { extractComponentEntry(it, context) }
            ?: if (checkParentHierarchy) {
                findComponentEntryInHierarchy(view, context)
            } else {
                extractComponentEntry(view.tag, context) ?: extractComponentEntry(view, context)
            }
        val renderedMask = renderToBitmap(incoming, size)
        try {
            val componentEntry = directEntry
                ?: (if (allowLabelFallback) {
                    findComponentByUniqueLabel(
                        context = context,
                        view = view,
                        renderedMask = renderedMask,
                        checkParents = checkParentHierarchy,
                        labelHint = labelHint,
                    )
                } else {
                    null
                })
                ?: renderedMask?.let { findAdaptiveEntryByVisualSample(context, it) }

            if (componentEntry != null) {
                val adaptiveBitmap = resolveFromComponentEntry(
                    context = context,
                    entry = componentEntry,
                    fallbackMaskBitmap = renderedMask,
                    size = size,
                )
                if (adaptiveBitmap != null) {
                    return ResolvedIcon(bitmap = adaptiveBitmap, isAdaptive = true)
                }
            } else if (allowLabelFallback && diagLoggedCount.getAndIncrement() < 8) {
                runCatching {
                    val parent = view.parent as? ViewGroup
                    val desc = view.contentDescription?.toString()
                    val text = (view as? TextView)?.text?.toString()
                    val siblingText = parent?.takeIf { !isMultiItemContainer(it, view) }?.let { p ->
                        (0 until p.childCount).firstNotNullOfOrNull { idx ->
                            (p.getChildAt(idx) as? TextView)?.text?.toString()?.takeIf { it.isNotBlank() }
                        }
                    }
                    val visualHint = renderedMask?.let { describeClosestVisualCandidate(context, it) }
                    XposedBridge.log(
                        "$LOG_TAG: No ComponentName for ${view.javaClass.simpleName} " +
                            "(parent=${parent?.javaClass?.simpleName}, incoming=${incoming.javaClass.simpleName}, " +
                            "tag=${view.tag?.javaClass?.name}, pTag=${parent?.tag?.javaClass?.name}, " +
                            "desc=$desc, text=$text, siblingText=$siblingText, visual=$visualHint)"
                    )
                }
            }
        } finally {
            renderedMask?.recycle()
        }

        // 3. Not an adaptive icon and no matching adaptive icon found: leave default untouched.
        return null
    }

    private fun shouldRetryDeferredBinding(view: View, incoming: Drawable): Boolean {
        synchronized(cacheLock) {
            if (retryAttempted[view] === incoming) return false
            retryAttempted[view] = incoming
            return true
        }
    }

    private fun resolveFromComponentEntry(
        context: Context,
        entry: ComponentEntry,
        fallbackMaskBitmap: Bitmap?,
        size: Int,
    ): Bitmap? {
        val userId = entry.userHandle?.hashCode() ?: 0
        val cacheKey = "${entry.componentName.flattenToShortString()}@$userId#$size"
        val lastUpdateTime = diskCache.getPackageLastUpdateTime(context, entry.componentName.packageName)
        componentDarkCache.get(cacheKey)?.let { cached ->
            if (cached.lastUpdateTime == lastUpdateTime) {
                if (!cached.isAdaptive) return null
                val bmp = cached.bitmap
                if (bmp != null && !bmp.isRecycled) {
                    if (fallbackMaskBitmap != null && cached.sample16 != null &&
                        !doesBitmapMatchSample16(fallbackMaskBitmap, cached.sample16)
                    ) {
                        return null
                    }
                    return bmp
                }
            } else {
                componentDarkCache.remove(cacheKey)
            }
        }

        diskCache.readComponent(context, cacheKey, lastUpdateTime)?.let { persisted ->
            componentDarkCache.put(
                cacheKey,
                ComponentCacheEntry(
                    bitmap = persisted.bitmap,
                    isAdaptive = persisted.isAdaptive,
                    sample16 = persisted.sample16,
                    lastUpdateTime = lastUpdateTime,
                ),
            )
            if (!persisted.isAdaptive) return null
            val bmp = persisted.bitmap
            if (bmp != null && !bmp.isRecycled) {
                if (fallbackMaskBitmap != null && persisted.sample16 != null &&
                    !doesBitmapMatchSample16(fallbackMaskBitmap, persisted.sample16)
                ) {
                    return null
                }
                return bmp
            }
        }

        val pmDrawable = loadAppIconDrawable(context, entry) ?: run {
            componentDarkCache.put(
                cacheKey,
                ComponentCacheEntry(
                    bitmap = null,
                    isAdaptive = false,
                    lastUpdateTime = lastUpdateTime,
                ),
            )
            diskCache.writeComponentAsync(
                context = context,
                componentKey = cacheKey,
                lastUpdateTime = lastUpdateTime,
                bitmap = null,
                isAdaptive = false,
                sample16 = null,
            )
            return null
        }

        var chosenDrawable = pmDrawable
        var chosenSample16 = buildSample16(chosenDrawable)
        if (fallbackMaskBitmap != null &&
            chosenSample16 != null &&
            !doesBitmapMatchSample16(fallbackMaskBitmap, chosenSample16) &&
            entry.componentName.packageName.isNotEmpty()
        ) {
            val appFallback = runCatching {
                context.packageManager.getApplicationIcon(entry.componentName.packageName)
            }.getOrNull()
            if (appFallback != null && appFallback !== chosenDrawable) {
                val appSample16 = buildSample16(appFallback)
                if (appSample16 != null && doesBitmapMatchSample16(fallbackMaskBitmap, appSample16)) {
                    chosenDrawable = appFallback
                    chosenSample16 = appSample16
                }
            }
        }

        val adaptiveBitmap: Bitmap? = renderDarkAdaptiveFromDrawable(
            drawable = chosenDrawable,
            fallbackMaskBitmap = fallbackMaskBitmap,
            size = size,
        )

        componentDarkCache.put(
            cacheKey,
            ComponentCacheEntry(
                bitmap = adaptiveBitmap,
                isAdaptive = adaptiveBitmap != null,
                sample16 = chosenSample16,
                lastUpdateTime = lastUpdateTime,
            ),
        )
        diskCache.writeComponentAsync(
            context = context,
            componentKey = cacheKey,
            lastUpdateTime = lastUpdateTime,
            bitmap = adaptiveBitmap,
            isAdaptive = adaptiveBitmap != null,
            sample16 = chosenSample16,
        )
        if (adaptiveBitmap != null && fallbackMaskBitmap != null && chosenSample16 != null &&
            !doesBitmapMatchSample16(fallbackMaskBitmap, chosenSample16)
        ) {
            return null
        }
        return adaptiveBitmap
    }

    private fun renderDarkAdaptiveFromDrawable(
        drawable: Drawable,
        fallbackMaskBitmap: Bitmap?,
        size: Int,
    ): Bitmap? {
        val target = unwrapDrawable(drawable)
        val scaledFallback = if (fallbackMaskBitmap != null &&
            (fallbackMaskBitmap.width != size || fallbackMaskBitmap.height != size)
        ) {
            runCatching { Bitmap.createScaledBitmap(fallbackMaskBitmap, size, size, true) }.getOrNull()
        } else {
            fallbackMaskBitmap
        }
        val ownsScaledFallback = scaledFallback != null && scaledFallback !== fallbackMaskBitmap
        return try {
            when {
                target is AdaptiveIconDrawable -> {
                    val rendered = scaledFallback ?: renderToBitmap(target, size)
                    try {
                        if (rendered != null) {
                            transformAdaptiveIcon(
                                adaptive = target,
                                renderedFallback = rendered,
                                size = size,
                                preferRenderedMask = scaledFallback != null,
                            )
                        } else {
                            null
                        }
                    } finally {
                        if (rendered != null && rendered !== scaledFallback) {
                            rendered.recycle()
                        }
                    }
                }
                target is LayerDrawable && hasAdaptiveLayer(target) -> {
                    val rendered = scaledFallback ?: renderToBitmap(target, size)
                    try {
                        if (rendered != null) {
                            transformLayerDrawableToDark(target, rendered, size, depth = 1)
                        } else {
                            null
                        }
                    } finally {
                        if (rendered != null && rendered !== scaledFallback) {
                            rendered.recycle()
                        }
                    }
                }
                else -> null
            }
        } finally {
            if (ownsScaledFallback) {
                scaledFallback.recycle()
            }
        }
    }

    private fun loadAppIconDrawable(context: Context, entry: ComponentEntry): Drawable? {
        val user = entry.userHandle
        val myUser = Process.myUserHandle()
        val pkg = entry.componentName.packageName
        val clsName = entry.componentName.className
        if (user != null && user != myUser && clsName.isNotEmpty()) {
            val launcherApps = runCatching {
                context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            }.getOrNull()
            if (launcherApps != null) {
                val activity = runCatching {
                    launcherApps.getActivityList(pkg, user)
                        ?.firstOrNull { it.componentName == entry.componentName }
                }.getOrNull()
                if (activity != null) {
                    val densityDpi = context.resources.displayMetrics.densityDpi
                    return runCatching { activity.getIcon(densityDpi) }.getOrNull()
                }
            }
        }
        val pm = context.packageManager
        val defaultIcon = runCatching { pm.defaultActivityIcon }.getOrNull()
        val activityIcon = if (clsName.isNotEmpty()) {
            runCatching { pm.getActivityIcon(entry.componentName) }.getOrNull()
        } else {
            null
        }
        val isDefaultActivityIcon = activityIcon != null && defaultIcon != null && (
            activityIcon === defaultIcon ||
                (activityIcon.constantState != null && activityIcon.constantState == defaultIcon.constantState)
            )
        if (activityIcon != null && !isDefaultActivityIcon) {
            val unwrapped = unwrapDrawable(activityIcon)
            if (unwrapped is AdaptiveIconDrawable || (unwrapped is LayerDrawable && hasAdaptiveLayer(unwrapped))) {
                return activityIcon
            }
        }
        val appIcon = if (pkg.isNotEmpty()) {
            runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
        } else {
            null
        }
        if (appIcon != null) {
            val unwrapped = unwrapDrawable(appIcon)
            if (unwrapped is AdaptiveIconDrawable || (unwrapped is LayerDrawable && hasAdaptiveLayer(unwrapped))) {
                return appIcon
            }
        }
        return (activityIcon.takeUnless { isDefaultActivityIcon }) ?: appIcon ?: activityIcon
    }

    private fun isMultiItemContainer(parent: ViewGroup, child: View): Boolean {
        val name = parent.javaClass.name
        if (name.contains("CellLayout", ignoreCase = true) ||
            name.contains("RecyclerView", ignoreCase = true) ||
            name.contains("GridLayout", ignoreCase = true) ||
            name.contains("OpenFolder", ignoreCase = true) ||
            name.contains("FolderFRView", ignoreCase = true) ||
            name.contains("ViewPager", ignoreCase = true) ||
            name.contains("ListView", ignoreCase = true) ||
            name.contains("Workspace", ignoreCase = true) ||
            name.contains("Applist", ignoreCase = true)
        ) {
            return true
        }
        var sameClassCount = 0
        var imageCount = 0
        var textCount = 0
        for (i in 0 until parent.childCount) {
            val sibling = parent.getChildAt(i) ?: continue
            if (sibling.javaClass === child.javaClass) sameClassCount += 1
            if (sibling is ImageView) imageCount += 1
            if (sibling is TextView) textCount += 1
            if (sameClassCount >= 2 || imageCount >= 2 || textCount >= 2) return true
        }
        return false
    }

    private fun findComponentEntryInHierarchy(view: View, context: Context? = null): ComponentEntry? {
        extractComponentEntry(view.tag, context)?.let { return it }
        extractComponentEntry(view, context)?.let { return it }
        var child: View = view
        var parent = view.parent
        var depth = 0
        while (parent is ViewGroup && depth < 3) {
            if (isMultiItemContainer(parent, child)) return null
            extractComponentEntry(parent.tag, context)?.let { return it }
            extractComponentEntry(parent, context)?.let { return it }
            child = parent
            parent = parent.parent
            depth += 1
        }
        return null
    }

    private fun findComponentByUniqueLabel(
        context: Context,
        view: View,
        renderedMask: Bitmap? = null,
        checkParents: Boolean = false,
        labelHint: String? = null,
    ): ComponentEntry? {
        val map = getOrBuildLabelCandidatesMap(context)
        if (map.isEmpty()) return null

        val candidates = ArrayList<String>(4)
        labelHint?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates.add(it) }
        fun collectFrom(v: View) {
            val desc = v.contentDescription?.toString()?.trim()
            if (!desc.isNullOrEmpty()) {
                candidates.add(desc)
                val commaIdx = desc.indexOf(',')
                if (commaIdx > 0) {
                    val prefix = desc.substring(0, commaIdx).trim()
                    if (prefix.isNotEmpty()) candidates.add(prefix)
                }
            }
            val text = (v as? TextView)?.text?.toString()?.trim()
            if (!text.isNullOrEmpty()) {
                candidates.add(text)
            }
        }

        collectFrom(view)
        if (checkParents) {
            var child: View = view
            var parent = view.parent
            var level = 0
            while (parent is ViewGroup && level < 2) {
                if (isMultiItemContainer(parent, child)) break
                collectFrom(parent)
                for (i in 0 until parent.childCount) {
                    val sibling = parent.getChildAt(i)
                    if (sibling !== view && sibling is TextView) {
                        collectFrom(sibling)
                    }
                }
                child = parent
                parent = parent.parent
                level += 1
            }
        }

        for (raw in candidates) {
            val entries = map[raw.lowercase(Locale.ROOT)] ?: continue
            if (entries.size == 1) {
                return entries[0]
            }
            if (renderedMask != null) {
                for (candidate in entries) {
                    val pmDrawable = loadAppIconDrawable(context, candidate) ?: continue
                    val sample16 = buildSample16(pmDrawable) ?: continue
                    if (doesBitmapMatchSample16(renderedMask, sample16)) {
                        return candidate
                    }
                }
            }
        }
        return null
    }

    private fun getOrBuildLabelCandidatesMap(context: Context): Map<String, List<ComponentEntry>> {
        labelCandidatesMap?.let { return it }
        if (labelMapBuildAttempted) return emptyMap()
        synchronized(cacheLock) {
            labelCandidatesMap?.let { return it }
            if (labelMapBuildAttempted) return emptyMap()
            labelMapBuildAttempted = true

            val result = HashMap<String, MutableList<ComponentEntry>>()
            fun addCandidate(label: String, entry: ComponentEntry) {
                val list = result.getOrPut(label) { ArrayList(1) }
                if (list.none { it.componentName == entry.componentName }) {
                    list.add(entry)
                }
            }

            val launcherApps = runCatching {
                context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            }.getOrNull()

            if (launcherApps != null) {
                val activities = runCatching {
                    launcherApps.getActivityList(null, Process.myUserHandle())
                }.getOrNull()
                if (!activities.isNullOrEmpty()) {
                    for (info in activities) {
                        val label = info.label?.toString()?.trim()?.lowercase(Locale.ROOT)
                            ?: continue
                        if (label.isEmpty()) continue
                        addCandidate(label, ComponentEntry(info.componentName, info.user))
                    }
                }
            }

            if (result.isEmpty()) {
                val pm = context.packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolveInfos = runCatching {
                    pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                }.getOrNull()
                if (!resolveInfos.isNullOrEmpty()) {
                    for (ri in resolveInfos) {
                        val ai = ri.activityInfo ?: continue
                        val cn = ComponentName(ai.packageName, ai.name)
                        val label = runCatching { ri.loadLabel(pm)?.toString() }.getOrNull()
                            ?.trim()?.lowercase(Locale.ROOT) ?: continue
                        if (label.isEmpty()) continue
                        addCandidate(label, ComponentEntry(cn, null))
                    }
                }
            }

            labelCandidatesMap = result
            return result
        }
    }

    /**
     * Walks standard Android object references (up to [MAX_COMPONENT_SCAN_DEPTH]) looking for a
     * [ComponentName] or [Intent.getComponent] plus an optional sibling [UserHandle] without
     * depending on obfuscated HoneySpace field names.
     */
    private fun extractComponentEntry(root: Any?, context: Context? = null): ComponentEntry? {
        if (root == null) return null
        val visited = IdentityHashMap<Any, Boolean>()
        var inspectedCount = 0
        var fallbackStringEntry: ComponentEntry? = null

        fun scan(obj: Any?, depth: Int, inheritedUser: UserHandle?): ComponentEntry? {
            if (obj == null || depth > MAX_COMPONENT_SCAN_DEPTH) return null
            if (inspectedCount >= MAX_COMPONENT_SCAN_OBJECTS) return null
            if (visited.put(obj, java.lang.Boolean.TRUE) != null) return null
            inspectedCount += 1

            when (obj) {
                is ComponentName -> {
                    return if (obj.packageName.isNotEmpty()) {
                        ComponentEntry(obj, inheritedUser)
                    } else {
                        null
                    }
                }
                is Intent -> {
                    return extractFromIntent(obj, inheritedUser)
                }
                is ShortcutInfo -> {
                    return extractFromShortcutInfo(obj, inheritedUser)
                }
                is String -> {
                    if (fallbackStringEntry == null && context != null) {
                        fallbackStringEntry = extractFromPackageOrComponentString(obj, inheritedUser, context)
                    }
                    return null
                }
                is CharSequence, is Number, is Boolean, is Enum<*>,
                is Class<*>, is Drawable, is Bitmap, is Context, is Resources,
                is Paint, is Canvas, is Rect, is RectF, is Matrix, is Path, is Throwable,
                -> return null
            }

            val cls = obj.javaClass
            if (cls.isArray || cls.isPrimitive) return null

            var localUser = inheritedUser
            val children = ArrayList<Any>(4)
            var currentCls: Class<*>? = cls
            var level = 0
            while (currentCls != null && level < 5) {
                val pkgName = currentCls.`package`?.name ?: ""
                if (shouldSkipDeclaredClass(currentCls, pkgName)) {
                    break
                }
                val fields = runCatching { currentCls.declaredFields }.getOrNull() ?: emptyArray()
                for (field in fields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val type = field.type
                    if (type == Int::class.javaPrimitiveType ||
                        Number::class.java.isAssignableFrom(type) ||
                        Boolean::class.java.isAssignableFrom(type) ||
                        Drawable::class.java.isAssignableFrom(type) ||
                        Bitmap::class.java.isAssignableFrom(type) ||
                        Context::class.java.isAssignableFrom(type) ||
                        Resources::class.java.isAssignableFrom(type) ||
                        View::class.java.isAssignableFrom(type)
                    ) {
                        continue
                    }
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue

                    when (value) {
                        is ComponentName -> {
                            if (value.packageName.isNotEmpty() && value.className.isNotEmpty()) {
                                return ComponentEntry(value, localUser)
                            }
                        }
                        is Intent -> {
                            extractFromIntent(value, localUser)?.let { return it }
                        }
                        is ShortcutInfo -> {
                            extractFromShortcutInfo(value, localUser)?.let { return it }
                        }
                        is UserHandle -> {
                            if (localUser == null) localUser = value
                        }
                        is String -> {
                            if (fallbackStringEntry == null && context != null) {
                                fallbackStringEntry = extractFromPackageOrComponentString(value, localUser, context)
                            }
                        }
                        is Collection<*> -> {
                            if (value.size == 1 && depth + 1 <= MAX_COMPONENT_SCAN_DEPTH) {
                                value.firstOrNull()?.let { children.add(it) }
                            }
                        }
                        is Map<*, *> -> Unit
                        else -> children.add(value)
                    }
                }
                currentCls = currentCls.superclass
                level += 1
            }

            if (depth < MAX_COMPONENT_SCAN_DEPTH) {
                for (child in children) {
                    val found = scan(child, depth + 1, localUser)
                    if (found != null) return found
                }
            }
            return null
        }

        return scan(root, depth = 0, inheritedUser = null) ?: fallbackStringEntry
    }

    private fun extractFromPackageOrComponentString(
        raw: String,
        user: UserHandle?,
        context: Context,
    ): ComponentEntry? {
        val s = raw.trim()
        if (s.length !in 6..120 || s.any { it.isWhitespace() }) return null
        if (s.contains('/')) {
            val cn = ComponentName.unflattenFromString(s) ?: return null
            if (isInstalledAppPackage(cn.packageName, context)) {
                return ComponentEntry(cn, user)
            }
            return null
        }
        if (isInstalledAppPackage(s, context)) {
            return ComponentEntry(ComponentName(s, ""), user)
        }
        return null
    }

    private fun isInstalledAppPackage(pkg: String, context: Context): Boolean {
        if (pkg.length !in 6..100 || !pkg.contains('.')) return false
        if (pkg.startsWith("com.honeyspace.") ||
            pkg.startsWith("com.sec.android.app.launcher") ||
            pkg.startsWith("android.") ||
            pkg.startsWith("androidx.") ||
            pkg.startsWith("java.") ||
            pkg.startsWith("javax.") ||
            pkg.startsWith("kotlin.") ||
            pkg.startsWith("kotlinx.")
        ) {
            return false
        }
        val first = pkg[0]
        val last = pkg[pkg.length - 1]
        if (!first.isLetter() || !last.isLetterOrDigit()) return false
        for (ch in pkg) {
            if (!(ch.isLetterOrDigit() || ch == '_' || ch == '.')) return false
        }
        installedPackageCache[pkg]?.let { return it }
        val installed = runCatching {
            context.packageManager.getApplicationInfo(pkg, 0) != null
        }.getOrDefault(false)
        installedPackageCache[pkg] = installed
        return installed
    }

    private fun extractAdaptiveDrawable(root: Any?): AdaptiveIconDrawable? {
        if (root == null) return null
        val visited = IdentityHashMap<Any, Boolean>()
        var inspected = 0
        fun scan(obj: Any?, depth: Int): AdaptiveIconDrawable? {
            if (obj == null || depth > 2 || inspected >= 18) return null
            if (visited.put(obj, java.lang.Boolean.TRUE) != null) return null
            inspected += 1
            if (obj is Drawable) {
                return unwrapAdaptiveIcon(obj)
            }
            val cls = obj.javaClass
            if (cls.isArray || cls.isPrimitive) return null
            val pkg = cls.`package`?.name ?: ""
            if (shouldSkipDeclaredClass(cls, pkg)) return null
            val fields = runCatching { cls.declaredFields }.getOrNull() ?: return null
            for (field in fields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                if (value is Drawable) {
                    unwrapAdaptiveIcon(value)?.let { return it }
                } else if (depth < 2 && value !is String && value !is Context && value !is View) {
                    scan(value, depth + 1)?.let { return it }
                }
            }
            return null
        }
        return scan(root, 0)
    }

    private fun extractFromIntent(intent: Intent, user: UserHandle?): ComponentEntry? {
        intent.component?.let { cn ->
            if (cn.packageName.isNotEmpty() && cn.className.isNotEmpty()) {
                return ComponentEntry(cn, user)
            }
        }
        intent.selector?.component?.let { cn ->
            if (cn.packageName.isNotEmpty() && cn.className.isNotEmpty()) {
                return ComponentEntry(cn, user)
            }
        }
        val pkg = intent.`package` ?: intent.selector?.`package`
        if (!pkg.isNullOrEmpty()) {
            return ComponentEntry(ComponentName(pkg, ""), user)
        }
        return null
    }

    private fun extractFromShortcutInfo(info: ShortcutInfo, user: UserHandle?): ComponentEntry? {
        val u = info.userHandle ?: user
        info.activity?.let { cn ->
            if (cn.packageName.isNotEmpty()) {
                return ComponentEntry(cn, u)
            }
        }
        val pkg = info.`package`
        if (pkg.isNotEmpty()) {
            return ComponentEntry(ComponentName(pkg, ""), u)
        }
        return null
    }

    private fun extractComponentEntryFromHint(hint: Any, context: Context): ComponentEntry? {
        if (hint !is Array<*>) {
            return extractComponentEntry(hint, context)
        }
        for (elem in hint) {
            if (elem == null ||
                elem is Number || elem is Boolean || elem is String ||
                elem is Bitmap || elem is Canvas || elem is Context ||
                elem is Resources || elem is Paint || elem is Rect || elem is RectF ||
                elem is Drawable
            ) {
                continue
            }
            extractComponentEntry(elem, context)?.let { return it }
        }
        return null
    }

    private fun extractAdaptiveDrawableFromHint(hint: Any): AdaptiveIconDrawable? {
        if (hint !is Array<*>) {
            return extractAdaptiveDrawable(hint)
        }
        for (elem in hint) {
            if (elem == null || elem is Number || elem is Boolean || elem is String) continue
            extractAdaptiveDrawable(elem)?.let { return it }
        }
        return null
    }

    private fun buildSample16(drawable: Drawable): IntArray? {
        val bmp = renderToBitmap(drawable, VISUAL_SAMPLE_RENDER_PX) ?: return null
        return try {
            buildOpaqueSample16(bmp)
        } finally {
            bmp.recycle()
        }
    }

    internal fun buildOpaqueSample16(bmp: Bitmap): IntArray? {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0 || bmp.isRecycled) return null
        val tight = computeOpaqueBounds(bmp, alphaThreshold = 200)
        val bounds = if (tight.width() >= 8 && tight.height() >= 8) {
            tight
        } else {
            val looser = computeOpaqueBounds(bmp, alphaThreshold = 160)
            if (looser.width() >= 8 && looser.height() >= 8) looser else Rect(0, 0, w, h)
        }
        val bw = bounds.width().coerceAtLeast(1)
        val bh = bounds.height().coerceAtLeast(1)
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

        val out = IntArray(256)
        for (gy in 0 until 16) {
            val y0 = (bounds.top + (gy * bh) / 16f).toInt().coerceIn(0, h - 1)
            val y1 = (bounds.top + ((gy + 1) * bh) / 16f).toInt().coerceIn(y0 + 1, h)
            for (gx in 0 until 16) {
                val x0 = (bounds.left + (gx * bw) / 16f).toInt().coerceIn(0, w - 1)
                val x1 = (bounds.left + ((gx + 1) * bw) / 16f).toInt().coerceIn(x0 + 1, w)
                var sumA = 0
                var totalCount = 0
                var sumOpaqueR = 0
                var sumOpaqueG = 0
                var sumOpaqueB = 0
                var opaqueCount = 0
                var sumAllR = 0
                var sumAllG = 0
                var sumAllB = 0
                for (py in y0 until y1) {
                    val row = py * w
                    for (pxIdx in x0 until x1) {
                        val px = pixels[row + pxIdx]
                        val a = (px ushr 24) and 0xFF
                        val r = Color.red(px)
                        val g = Color.green(px)
                        val b = Color.blue(px)
                        sumA += a
                        sumAllR += r
                        sumAllG += g
                        sumAllB += b
                        totalCount += 1
                        if (a >= 128) {
                            sumOpaqueR += r
                            sumOpaqueG += g
                            sumOpaqueB += b
                            opaqueCount += 1
                        }
                    }
                }
                if (totalCount > 0) {
                    val avgA = sumA / totalCount
                    val avgR = if (opaqueCount > 0) sumOpaqueR / opaqueCount else sumAllR / totalCount
                    val avgG = if (opaqueCount > 0) sumOpaqueG / opaqueCount else sumAllG / totalCount
                    val avgB = if (opaqueCount > 0) sumOpaqueB / opaqueCount else sumAllB / totalCount
                    out[gy * 16 + gx] = Color.argb(avgA, avgR, avgG, avgB)
                }
            }
        }
        return out
    }

    internal fun doesBitmapMatchSample16(bmp: Bitmap, sample16: IntArray): Boolean {
        if (sample16.size != 256 || bmp.isRecycled) return true
        val query = buildOpaqueSample16(bmp) ?: return true
        var shared = 0
        var sumDist = 0f
        var mismatches = 0
        for (y in 0 until 16) {
            val dy = y + 0.5f - 8f
            for (x in 0 until 16) {
                val dx = x + 0.5f - 8f
                if (dx * dx + dy * dy > 42.25f) continue
                val idx = y * 16 + x
                val pA = query[idx]
                val pB = sample16[idx]
                if (((pA ushr 24) and 0xFF) < 160 || ((pB ushr 24) and 0xFF) < 160) continue
                shared += 1
                val dist = colorDistance(pA, Color.red(pB), Color.green(pB), Color.blue(pB))
                sumDist += dist
                if (dist > 80f) mismatches += 1
            }
        }
        if (shared < 12) return true
        val avgDist = sumDist / shared
        val mismatchRatio = mismatches.toFloat() / shared
        return !(avgDist > 85f && mismatchRatio >= 0.30f)
    }

    private fun getOrBuildVisualAppSamples(context: Context): List<VisualAppSample> {
        visualAppSamples?.let { return it }
        if (visualSamplesBuildAttempted) return emptyList()
        synchronized(cacheLock) {
            visualAppSamples?.let { return it }
            if (visualSamplesBuildAttempted) return emptyList()
            visualSamplesBuildAttempted = true

            val persistedSamples = diskCache.readVisualSamples(context)
            if (!persistedSamples.isNullOrEmpty()) {
                val restored = persistedSamples.map {
                    VisualAppSample(
                        entry = ComponentEntry(it.componentName, it.userHandle),
                        sample16 = it.sample16,
                    )
                }
                visualAppSamples = restored
                return restored
            }

            val entries = ArrayList<ComponentEntry>(120)
            val seen = HashSet<String>()
            val launcherApps = runCatching {
                context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            }.getOrNull()
            if (launcherApps != null) {
                val userManager = runCatching {
                    context.getSystemService(Context.USER_SERVICE) as? UserManager
                }.getOrNull()
                val profiles = runCatching {
                    userManager?.userProfiles?.takeIf { it.isNotEmpty() }
                }.getOrNull() ?: listOf(Process.myUserHandle())
                for (profile in profiles) {
                    val activities = runCatching {
                        launcherApps.getActivityList(null, profile)
                    }.getOrNull() ?: continue
                    val profileHash = profile.hashCode()
                    for (info in activities) {
                        val key = "${info.componentName.flattenToShortString()}@$profileHash"
                        if (seen.add(key)) {
                            entries.add(ComponentEntry(info.componentName, info.user))
                        }
                    }
                }
            }
            if (entries.isEmpty()) {
                val pm = context.packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolveInfos = runCatching {
                    pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                }.getOrNull()
                if (!resolveInfos.isNullOrEmpty()) {
                    for (ri in resolveInfos) {
                        val ai = ri.activityInfo ?: continue
                        val cn = ComponentName(ai.packageName, ai.name)
                        val key = cn.flattenToShortString()
                        if (seen.add(key)) {
                            entries.add(ComponentEntry(cn, null))
                        }
                    }
                }
            }

            val samples = ArrayList<VisualAppSample>(entries.size)
            val scratch = runCatching {
                Bitmap.createBitmap(VISUAL_SAMPLE_RENDER_PX, VISUAL_SAMPLE_RENDER_PX, Bitmap.Config.ARGB_8888)
            }.getOrNull()
            if (scratch != null) {
                try {
                    val canvas = Canvas(scratch)
                    for (entry in entries) {
                        val pmDrawable = loadAppIconDrawable(context, entry) ?: continue
                        val unwrapped = unwrapDrawable(pmDrawable)
                        val isAdaptive = when {
                            unwrapped is AdaptiveIconDrawable -> unwrapped.foreground != null
                            unwrapped is LayerDrawable -> hasAdaptiveLayer(unwrapped)
                            else -> false
                        }
                        if (!isAdaptive) continue

                        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                        val prevBounds = Rect(pmDrawable.bounds)
                        pmDrawable.setBounds(0, 0, VISUAL_SAMPLE_RENDER_PX, VISUAL_SAMPLE_RENDER_PX)
                        runCatching { pmDrawable.draw(canvas) }
                        pmDrawable.bounds = prevBounds

                        val sample16 = buildOpaqueSample16(scratch) ?: continue
                        samples.add(VisualAppSample(entry, sample16))
                    }
                } finally {
                    scratch.recycle()
                }
            }

            visualAppSamples = samples
            if (samples.isNotEmpty()) {
                diskCache.writeVisualSamplesAsync(
                    context,
                    samples.map {
                        HomeDarkIconDiskCache.PersistedVisualSample(
                            componentName = it.entry.componentName,
                            userHandle = it.entry.userHandle,
                            sample16 = it.sample16,
                        )
                    },
                )
            }
            return samples
        }
    }

    internal fun registerVisualSampleForTests(entry: ComponentEntry, drawable: Drawable) {
        val sample16 = buildSample16(drawable) ?: return
        synchronized(cacheLock) {
            visualSamplesBuildAttempted = true
            val current = visualAppSamples?.toMutableList() ?: ArrayList()
            current.add(VisualAppSample(entry, sample16))
            visualAppSamples = current
            visualMatchCache.evictAll()
        }
    }

    internal fun findAdaptiveEntryByVisualSample(context: Context, bitmap: Bitmap): ComponentEntry? {
        if (bitmap.isRecycled || bitmap.width < 12 || bitmap.height < 12) return null
        val contentHash = computeContentHash(bitmap)
        visualMatchCache.get(contentHash)?.let { return it.entry }

        val match = findBestVisualMatch(context, bitmap)
        val accepted = if (match != null &&
            match.score <= 48f &&
            match.chamferMismatch <= 0.24f &&
            match.rigidAvgDist <= 68f
        ) {
            if (visualMatchLogCount.getAndIncrement() < 8) {
                XposedBridge.log(
                    "$LOG_TAG: VisualMatch ${bitmap.width}x${bitmap.height} -> " +
                        "${match.entry.componentName.flattenToShortString()} " +
                        "(score=${match.score.roundToInt()}, rigid=${match.rigidAvgDist.roundToInt()}, mismatch=${(match.chamferMismatch * 100f).roundToInt()}%)"
                )
            }
            match.entry
        } else {
            null
        }
        visualMatchCache.put(contentHash, VisualMatchCacheEntry(accepted))
        return accepted
    }

    private fun describeClosestVisualCandidate(context: Context, bitmap: Bitmap): String {
        val match = findBestVisualMatch(context, bitmap) ?: return "none"
        return "${match.entry.componentName.flattenToShortString()}@${match.score.roundToInt()}/${(match.chamferMismatch * 100f).roundToInt()}%"
    }

    private class VisualMatchScore(
        val entry: ComponentEntry,
        val score: Float,
        val rigidAvgDist: Float,
        val chamferMismatch: Float,
    )

    private fun findBestVisualMatch(context: Context, bitmap: Bitmap): VisualMatchScore? {
        val samples = getOrBuildVisualAppSamples(context)
        if (samples.isEmpty()) return null
        val query = buildOpaqueSample16(bitmap) ?: return null

        var best: VisualMatchScore? = null
        for (candidate in samples) {
            var bestRigidAvg = Float.MAX_VALUE
            var bestSx = 0
            var bestSy = 0

            for (sy in -1..1) {
                for (sx in -1..1) {
                    var compared = 0
                    var sumDist = 0f
                    for (y in 0 until 16) {
                        val dy = y + 0.5f - 8f
                        val cy = (y + sy).coerceIn(0, 15)
                        for (x in 0 until 16) {
                            val dx = x + 0.5f - 8f
                            if (dx * dx + dy * dy > 36f) continue
                            val qPx = query[y * 16 + x]
                            val cPx = candidate.sample16[cy * 16 + (x + sx).coerceIn(0, 15)]
                            val qAlpha = (qPx ushr 24) and 0xFF
                            val cAlpha = (cPx ushr 24) and 0xFF
                            if (qAlpha < 140 && cAlpha < 140) continue
                            compared += 1
                            if (qAlpha < 140 || cAlpha < 140) {
                                sumDist += 200f
                                continue
                            }
                            sumDist += colorDistance(qPx, Color.red(cPx), Color.green(cPx), Color.blue(cPx))
                        }
                    }
                    if (compared >= 24) {
                        val avg = sumDist / compared
                        if (avg < bestRigidAvg) {
                            bestRigidAvg = avg
                            bestSx = sx
                            bestSy = sy
                        }
                    }
                }
            }
            if (bestRigidAvg == Float.MAX_VALUE) continue

            // Compute symmetric 3x3 chamfer distance around the optimal shift to handle sub-pixel
            // resampling on thin adaptive foreground strokes at small folder icon sizes.
            var qToCSum = 0f
            var qToCCount = 0
            var qToCMismatch = 0
            var cToQSum = 0f
            var cToQCount = 0
            var cToQMismatch = 0

            for (y in 0 until 16) {
                val dy = y + 0.5f - 8f
                for (x in 0 until 16) {
                    val dx = x + 0.5f - 8f
                    if (dx * dx + dy * dy > 36f) continue
                    val qPx = query[y * 16 + x]
                    val qAlpha = (qPx ushr 24) and 0xFF
                    if (qAlpha >= 140) {
                        var minD = Float.MAX_VALUE
                        val baseY = (y + bestSy).coerceIn(0, 15)
                        val baseX = (x + bestSx).coerceIn(0, 15)
                        for (oy in -1..1) {
                            val cy = (baseY + oy).coerceIn(0, 15)
                            for (ox in -1..1) {
                                val cx = (baseX + ox).coerceIn(0, 15)
                                val cPx = candidate.sample16[cy * 16 + cx]
                                if (((cPx ushr 24) and 0xFF) < 140) continue
                                val d = colorDistance(qPx, Color.red(cPx), Color.green(cPx), Color.blue(cPx))
                                if (d < minD) minD = d
                            }
                        }
                        val resolvedD = if (minD == Float.MAX_VALUE) 200f else minD
                        qToCSum += resolvedD
                        qToCCount += 1
                        if (resolvedD > 64f) qToCMismatch += 1
                    }

                    val cCenterY = (y + bestSy).coerceIn(0, 15)
                    val cCenterX = (x + bestSx).coerceIn(0, 15)
                    val cPx = candidate.sample16[cCenterY * 16 + cCenterX]
                    val cAlpha = (cPx ushr 24) and 0xFF
                    if (cAlpha >= 140) {
                        var minD = Float.MAX_VALUE
                        val cR = Color.red(cPx)
                        val cG = Color.green(cPx)
                        val cB = Color.blue(cPx)
                        for (oy in -1..1) {
                            val qy = (y + oy).coerceIn(0, 15)
                            for (ox in -1..1) {
                                val qx = (x + ox).coerceIn(0, 15)
                                val qNeighbor = query[qy * 16 + qx]
                                if (((qNeighbor ushr 24) and 0xFF) < 140) continue
                                val d = colorDistance(qNeighbor, cR, cG, cB)
                                if (d < minD) minD = d
                            }
                        }
                        val resolvedD = if (minD == Float.MAX_VALUE) 200f else minD
                        cToQSum += resolvedD
                        cToQCount += 1
                        if (resolvedD > 64f) cToQMismatch += 1
                    }
                }
            }
            if (qToCCount < 24 || cToQCount < 24) continue
            val symChamferAvg = 0.5f * ((qToCSum / qToCCount) + (cToQSum / cToQCount))
            val chamferMismatch = max(
                qToCMismatch.toFloat() / qToCCount,
                cToQMismatch.toFloat() / cToQCount,
            )
            val score = 0.45f * bestRigidAvg + 0.55f * symChamferAvg
            if (best == null || score < best.score) {
                best = VisualMatchScore(
                    entry = candidate.entry,
                    score = score,
                    rigidAvgDist = bestRigidAvg,
                    chamferMismatch = chamferMismatch,
                )
            }
        }
        return best
    }

    private class FolderIslandBounds(
        val label: Int,
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int,
    )

    /**
     * Converts bright or colored mini-icon islands inside a closed folder preview composite by
     * visually resolving matching [AdaptiveIconDrawable] entries and replacing their plates with
     * `#151515` while keeping original foreground colors. Non-adaptive, unmatched, and
     * already-dark icons are left untouched at default.
     */
    internal fun darkenClosedFolderCompositeIfLight(
        incoming: Drawable,
        context: Context? = null,
    ): Bitmap? {
        val size = resolveRenderSize(incoming)
        val rendered = renderToBitmap(incoming, size) ?: return null
        return try {
            darkenFolderPreviewBitmapIfLight(rendered, context)
        } finally {
            rendered.recycle()
        }
    }

    internal fun darkenFolderPreviewBitmapIfLight(
        src: Bitmap,
        context: Context? = null,
    ): Bitmap? {
        val w = src.width
        val h = src.height
        if (w < 24 || h < 24 || max(w, h) > MAX_DIRECT_BITMAP_PX) return null
        val total = w * h
        val pixels = IntArray(total)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val labels = IntArray(total)
        val queue = IntArray(total)
        val maxIslandW = (w * 0.48f).toInt()
        val maxIslandH = (h * 0.48f).toInt()
        val minIslandDim = max(6, min(w, h) / 16)
        var nextLabel = 0
        val lightIslands = ArrayList<FolderIslandBounds>()
        var validIslandCount = 0

        for (start in 0 until total) {
            if (labels[start] != 0 || ((pixels[start] ushr 24) and 0xFF) < 160) continue
            nextLabel += 1
            val label = nextLabel
            var head = 0
            var tail = 0
            queue[tail++] = start
            labels[start] = label
            var minX = w
            var maxX = -1
            var minY = h
            var maxY = -1
            var borderLumSum = 0f
            var borderChromaSum = 0f
            var borderCount = 0

            while (head < tail) {
                val idx = queue[head++]
                val x = idx % w
                val y = idx / w
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y

                var isBorder = x == 0 || x == w - 1 || y == 0 || y == h - 1
                if (x > 0) {
                    val n = idx - 1
                    if (((pixels[n] ushr 24) and 0xFF) >= 160) {
                        if (labels[n] == 0) {
                            labels[n] = label
                            queue[tail++] = n
                        }
                    } else isBorder = true
                }
                if (x + 1 < w) {
                    val n = idx + 1
                    if (((pixels[n] ushr 24) and 0xFF) >= 160) {
                        if (labels[n] == 0) {
                            labels[n] = label
                            queue[tail++] = n
                        }
                    } else isBorder = true
                }
                if (y > 0) {
                    val n = idx - w
                    if (((pixels[n] ushr 24) and 0xFF) >= 160) {
                        if (labels[n] == 0) {
                            labels[n] = label
                            queue[tail++] = n
                        }
                    } else isBorder = true
                }
                if (y + 1 < h) {
                    val n = idx + w
                    if (((pixels[n] ushr 24) and 0xFF) >= 160) {
                        if (labels[n] == 0) {
                            labels[n] = label
                            queue[tail++] = n
                        }
                    } else isBorder = true
                }
                if (isBorder) {
                    val px = pixels[idx]
                    borderLumSum += luminance(px)
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    borderChromaSum += (max(r, max(g, b)) - min(r, min(g, b))).toFloat()
                    borderCount += 1
                }
            }

            val compW = maxX - minX + 1
            val compH = maxY - minY + 1
            if (compW in minIslandDim..maxIslandW && compH in minIslandDim..maxIslandH) {
                validIslandCount += 1
                val avgBorderLum = if (borderCount > 0) borderLumSum / borderCount else 0f
                val avgBorderChroma = if (borderCount > 0) borderChromaSum / borderCount else 0f
                if (avgBorderLum > 0.34f || (avgBorderLum > 0.18f && avgBorderChroma > 45f)) {
                    lightIslands.add(FolderIslandBounds(label, minX, maxX, minY, maxY))
                }
            }
        }

        if (validIslandCount < 1 || lightIslands.isEmpty() || context == null) return null

        val outPixels = pixels.copyOf()
        var replacedAny = false

        for (island in lightIslands) {
            if (tryReplaceFolderIslandWithAdaptive(
                    srcPixels = pixels,
                    labels = labels,
                    width = w,
                    height = h,
                    island = island,
                    context = context,
                    outPixels = outPixels,
                )
            ) {
                replacedAny = true
            }
        }

        return if (replacedAny) {
            Bitmap.createBitmap(outPixels, w, h, Bitmap.Config.ARGB_8888)
        } else {
            null
        }
    }

    private fun tryReplaceFolderIslandWithAdaptive(
        srcPixels: IntArray,
        labels: IntArray,
        width: Int,
        height: Int,
        island: FolderIslandBounds,
        context: Context,
        outPixels: IntArray,
    ): Boolean {
        val x0 = max(0, island.minX - 1)
        val y0 = max(0, island.minY - 1)
        val x1 = min(width - 1, island.maxX + 1)
        val y1 = min(height - 1, island.maxY + 1)
        val boxW = x1 - x0 + 1
        val boxH = y1 - y0 + 1
        if (boxW < 12 || boxH < 12) return false

        val ownedMask = BooleanArray(boxW * boxH)
        val islandPixels = IntArray(boxW * boxH)
        for (y in y0..y1) {
            val ly = y - y0
            val srcRow = y * width
            val dstRow = ly * boxW
            for (x in x0..x1) {
                val lx = x - x0
                val srcIdx = srcRow + x
                val pxLabel = labels[srcIdx]
                if (pxLabel == island.label) {
                    ownedMask[dstRow + lx] = true
                    islandPixels[dstRow + lx] = srcPixels[srcIdx]
                } else if (pxLabel == 0 && ((srcPixels[srcIdx] ushr 24) and 0xFF) >= 16) {
                    // Include 1px anti-aliased fringe immediately bordering this island.
                    val touchesIsland =
                        (x > 0 && labels[srcIdx - 1] == island.label) ||
                            (x + 1 < width && labels[srcIdx + 1] == island.label) ||
                            (y > 0 && labels[srcIdx - width] == island.label) ||
                            (y + 1 < height && labels[srcIdx + width] == island.label)
                    if (touchesIsland) {
                        ownedMask[dstRow + lx] = true
                        islandPixels[dstRow + lx] = srcPixels[srcIdx]
                    }
                }
            }
        }

        val islandBmp = Bitmap.createBitmap(islandPixels, boxW, boxH, Bitmap.Config.ARGB_8888)
        val matchedEntry = try {
            findAdaptiveEntryByVisualSample(context, islandBmp)
        } catch (_: Throwable) {
            null
        }
        if (matchedEntry == null) {
            islandBmp.recycle()
            return false
        }

        val targetSize = max(boxW, boxH).coerceIn(MIN_ICON_SIZE_PX, MAX_ICON_SIZE_PX)
        val adaptiveResult = try {
            resolveFromComponentEntry(
                context = context,
                entry = matchedEntry,
                fallbackMaskBitmap = islandBmp,
                size = targetSize,
            )
        } finally {
            islandBmp.recycle()
        } ?: return false

        val scaledAdaptive = if (adaptiveResult.width != boxW || adaptiveResult.height != boxH) {
            runCatching { Bitmap.createScaledBitmap(adaptiveResult, boxW, boxH, true) }.getOrNull()
        } else {
            adaptiveResult
        } ?: return false

        val ownsScaled = scaledAdaptive !== adaptiveResult
        return try {
            val adaptivePixels = IntArray(boxW * boxH)
            scaledAdaptive.getPixels(adaptivePixels, 0, boxW, 0, 0, boxW, boxH)
            for (y in y0..y1) {
                val ly = y - y0
                val srcRow = y * width
                val boxRow = ly * boxW
                for (x in x0..x1) {
                    val lx = x - x0
                    val boxIdx = boxRow + lx
                    if (!ownedMask[boxIdx]) continue
                    val origAlpha = (srcPixels[srcRow + x] ushr 24) and 0xFF
                    if (origAlpha == 0) continue
                    val aPx = adaptivePixels[boxIdx]
                    val outPx = if (((aPx ushr 24) and 0xFF) >= 32) {
                        Color.argb(origAlpha, Color.red(aPx), Color.green(aPx), Color.blue(aPx))
                    } else {
                        Color.argb(origAlpha, DARK_R, DARK_G, DARK_B)
                    }
                    outPixels[srcRow + x] = outPx
                }
            }
            true
        } finally {
            if (ownsScaled) scaledAdaptive.recycle()
        }
    }

    private fun shouldSkipDeclaredClass(cls: Class<*>, pkgName: String): Boolean {
        if (cls == Any::class.java || cls == View::class.java) return true
        return pkgName.startsWith("java.") ||
            pkgName.startsWith("javax.") ||
            pkgName.startsWith("kotlin.") ||
            pkgName.startsWith("android.view") ||
            pkgName.startsWith("android.widget") ||
            pkgName.startsWith("android.graphics") ||
            pkgName.startsWith("android.content.res") ||
            pkgName.startsWith("android.app")
    }

    private fun getOrCreateDarkBitmap(
        drawable: Drawable,
        depth: Int = 0,
        context: Context? = null,
    ): Bitmap? {
        if (depth >= MAX_DRAWABLE_DEPTH) return null
        val target = unwrapDrawable(drawable)
        val isStructuredAdaptive = target is AdaptiveIconDrawable
        val isStructuredLayer = target is LayerDrawable && target.numberOfLayers >= 2
        val renderTarget = if (isStructuredAdaptive) target else drawable
        val size = resolveRenderSize(renderTarget)
        val rendered = renderToBitmap(renderTarget, size) ?: return null
        return try {
            val baseKey = computeContentHash(rendered)
            val key = when {
                isStructuredAdaptive -> baseKey xor ADAPTIVE_CACHE_SALT
                isStructuredLayer -> baseKey xor LAYERED_CACHE_SALT
                else -> baseKey
            }
            bitmapCache.get(key)?.let { cached ->
                if (!cached.isRecycled) {
                    return cached
                }
            }
            if (context != null) {
                diskCache.readBitmap(context, key)?.let { diskBmp ->
                    bitmapCache.put(key, diskBmp)
                    return diskBmp
                }
            }

            val result = when {
                target is AdaptiveIconDrawable -> transformAdaptiveIcon(
                    adaptive = target,
                    renderedFallback = rendered,
                    size = size,
                    preferRenderedMask = false,
                )
                target is LayerDrawable -> transformLayerDrawableToDark(target, rendered, size, depth + 1)
                else -> null
            }
            if (result != null) {
                bitmapCache.put(key, result)
                if (context != null) {
                    diskCache.writeBitmapAsync(context, key, result)
                }
            }
            result
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Throwable) {
            null
        } finally {
            rendered.recycle()
        }
    }

    private fun unwrapDrawable(drawable: Drawable, maxDepth: Int = MAX_DRAWABLE_DEPTH): Drawable {
        var current = drawable
        var depth = 0
        while (depth < maxDepth) {
            val next: Drawable? = when {
                current is AdaptiveIconDrawable -> null
                current is DrawableWrapper -> current.drawable?.takeIf { it !== current }
                current is StateListDrawable -> current.current?.takeIf { it !== current }
                current is LayerDrawable && current.numberOfLayers == 1 ->
                    current.getDrawable(0)?.takeIf { it !== current }
                else -> null
            }
            if (next == null) break
            current = next
            depth += 1
        }
        return current
    }

    private fun unwrapAdaptiveIcon(drawable: Drawable): AdaptiveIconDrawable? {
        return unwrapDrawable(drawable) as? AdaptiveIconDrawable
    }

    private fun hasAdaptiveLayer(layerDrawable: LayerDrawable): Boolean {
        val count = layerDrawable.numberOfLayers
        if (count <= 0) return false
        val layer0 = layerDrawable.getDrawable(0) ?: return false
        return unwrapAdaptiveIcon(layer0) != null
    }

    private fun transformLayerDrawableToDark(
        layerDrawable: LayerDrawable,
        renderedFallback: Bitmap,
        size: Int,
        depth: Int,
    ): Bitmap? {
        val count = layerDrawable.numberOfLayers
        if (count <= 0) return null
        val layer0 = layerDrawable.getDrawable(0) ?: return null
        if (count == 1) return getOrCreateDarkBitmap(layer0, depth)

        val xferPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }

        if (count == 2) {
            val layer1 = layerDrawable.getDrawable(1) ?: return null
            val layer1Bitmap = renderLayerChildBitmap(layerDrawable, layer1, size)
            if (layer1Bitmap != null && isCornerBadgeLayer(layer1Bitmap)) {
                return transformCornerBadgedLayerDrawable(layer0, layer1Bitmap, size, depth)
            }
            val adaptive0 = unwrapAdaptiveIcon(layer0)
            if (adaptive0 != null) {
                val base = transformAdaptiveIcon(
                    adaptive = adaptive0,
                    renderedFallback = renderedFallback,
                    size = size,
                    preferRenderedMask = false,
                )
                if (base != null && layer1Bitmap != null && hasAnyVisiblePixel(layer1Bitmap)) {
                    Canvas(base).drawBitmap(layer1Bitmap, 0f, 0f, xferPaint)
                }
                layer1Bitmap?.recycle()
                return base
            }
            layer1Bitmap?.recycle()
            return null
        }

        val adaptive0 = unwrapAdaptiveIcon(layer0)
        if (adaptive0 != null) {
            val base = transformAdaptiveIcon(
                adaptive = adaptive0,
                renderedFallback = renderedFallback,
                size = size,
                preferRenderedMask = false,
            ) ?: return null
            val overlay = renderLayerRangeBitmap(layerDrawable, 1, count, size)
            if (overlay != null) {
                if (hasAnyVisiblePixel(overlay)) {
                    Canvas(base).drawBitmap(overlay, 0f, 0f, xferPaint)
                }
                overlay.recycle()
            }
            return base
        }

        return null
    }

    private fun transformCornerBadgedLayerDrawable(
        layer0: Drawable,
        badgeOverlay: Bitmap,
        size: Int,
        depth: Int,
    ): Bitmap? {
        return try {
            val darkBase = getOrCreateDarkBitmap(layer0, depth) ?: return null
            val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                darkBase,
                Rect(0, 0, darkBase.width, darkBase.height),
                Rect(0, 0, size, size),
                paint,
            )
            // Keep the corner Work profile badge in its original colors.
            canvas.drawBitmap(badgeOverlay, 0f, 0f, paint)
            output
        } finally {
            badgeOverlay.recycle()
        }
    }

    private fun isCornerBadgeLayer(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        var opaqueCount = 0
        var lightNeutralCount = 0
        val hsv = FloatArray(3)

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val px = pixels[row + x]
                val a = (px ushr 24) and 0xFF
                if (a < 48) continue
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (a >= 180) {
                    opaqueCount += 1
                    Color.colorToHSV(px, hsv)
                    if (luminance(px) >= 0.72f && hsv[1] <= 0.25f) {
                        lightNeutralCount += 1
                    }
                }
            }
        }
        if (opaqueCount < 16 || minY < (h * 0.42f).toInt()) return false
        if ((maxX - minX) > (w * 0.56f).toInt() || (maxY - minY) > (h * 0.56f).toInt()) return false
        val inBottomRight = minX >= (w * 0.40f).toInt()
        val inBottomLeft = maxX <= (w * 0.60f).toInt()
        if (!inBottomRight && !inBottomLeft) return false
        return lightNeutralCount.toFloat() / opaqueCount >= 0.30f
    }

    /**
     * Renders every [AdaptiveIconDrawable] onto the `#151515` dark background plate using the
     * original foreground drawable without altering foreground colors.
     */
    private fun transformAdaptiveIcon(
        adaptive: AdaptiveIconDrawable,
        renderedFallback: Bitmap,
        size: Int,
        preferRenderedMask: Boolean,
    ): Bitmap? {
        val foreground = adaptive.foreground ?: return null

        val useRenderedMask = preferRenderedMask && hasFilledPlateAlpha(renderedFallback)
        val plateBounds = if (useRenderedMask) {
            computeOpaqueBounds(renderedFallback)
        } else {
            Rect(0, 0, size, size)
        }
        val fgTargetSize = max(plateBounds.width(), plateBounds.height()).coerceAtLeast(1)

        val fgBounds = computeNativeAdaptiveForegroundBounds(fgTargetSize)
        val fgBitmap = renderForegroundAtBounds(foreground, fgTargetSize, fgBounds)
        if (fgBitmap == null || !hasAnyVisiblePixel(fgBitmap)) {
            fgBitmap?.recycle()
            return null
        }

        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)

        if (useRenderedMask) {
            fillAlphaMask(canvas, renderedFallback, DARK_PLATE_COLOR)
        } else {
            val maskPath = adaptive.iconMask
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val dstRect = RectF(0f, 0f, size.toFloat(), size.toFloat())
            if (maskPath != null && !maskPath.isEmpty) {
                val scaledPath = Path(maskPath)
                val bounds = RectF()
                scaledPath.computeBounds(bounds, true)
                if (bounds.width() > 0f && bounds.height() > 0f) {
                    val matrix = Matrix()
                    matrix.setRectToRect(bounds, dstRect, Matrix.ScaleToFit.FILL)
                    scaledPath.transform(matrix)
                    paint.color = DARK_PLATE_COLOR
                    canvas.drawPath(scaledPath, paint)
                } else {
                    fillAlphaMask(canvas, renderedFallback, DARK_PLATE_COLOR)
                }
            } else {
                fillAlphaMask(canvas, renderedFallback, DARK_PLATE_COLOR)
            }
        }

        val xferPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }
        val srcRect = Rect(0, 0, fgBitmap.width, fgBitmap.height)
        canvas.drawBitmap(fgBitmap, srcRect, plateBounds, xferPaint)
        fgBitmap.recycle()
        return output
    }

    /**
     * Queries the platform's own [AdaptiveIconDrawable] layout bounds so the foreground renders
     * at the exact scale and position declared by Android/One UI instead of over-scaling.
     */
    private fun computeNativeAdaptiveForegroundBounds(size: Int): Rect {
        return runCatching {
            val probe = ColorDrawable(Color.TRANSPARENT)
            val temp = AdaptiveIconDrawable(ColorDrawable(DARK_PLATE_COLOR), probe)
            temp.setBounds(0, 0, size, size)
            val rect = Rect(probe.bounds)
            if (!rect.isEmpty) rect else fallbackAdaptiveForegroundBounds(size)
        }.getOrElse {
            fallbackAdaptiveForegroundBounds(size)
        }
    }

    private fun fallbackAdaptiveForegroundBounds(size: Int): Rect {
        val extra = AdaptiveIconDrawable.getExtraInsetFraction()
        val pad = (size * extra).roundToInt().coerceIn(0, size / 2)
        return Rect(-pad, -pad, size + pad, size + pad)
    }

    private fun renderForegroundAtBounds(
        foreground: Drawable,
        targetSize: Int,
        fgBounds: Rect,
    ): Bitmap? {
        if (foreground is BitmapDrawable) {
            val bmp = foreground.bitmap
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                val soft = if (bmp.config == Bitmap.Config.HARDWARE) {
                    runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                } else {
                    bmp
                }
                if (soft != null) {
                    return runCatching {
                        val output = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(output)
                        val srcRect = Rect(0, 0, soft.width, soft.height)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        canvas.drawBitmap(soft, srcRect, fgBounds, paint)
                        output
                    }.also {
                        if (soft !== bmp) soft.recycle()
                    }.getOrNull()
                }
            }
        }
        return runCatching {
            val bitmap = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val prevBounds = Rect(foreground.bounds)
            foreground.bounds = fgBounds
            foreground.draw(canvas)
            foreground.bounds = prevBounds
            bitmap
        }.getOrNull()
    }

    private fun hasFilledPlateAlpha(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return false
        val cx = w * 0.5f
        val cy = h * 0.5f
        val radius = min(w, h) * 0.36f
        var opaque = 0
        for (i in 0 until MASK_RING_SAMPLES) {
            val sx = (cx + radius * RING_COS_16[i]).roundToInt().coerceIn(0, w - 1)
            val sy = (cy + radius * RING_SIN_16[i]).roundToInt().coerceIn(0, h - 1)
            if (((bmp.getPixel(sx, sy) ushr 24) and 0xFF) >= 200) {
                opaque += 1
            }
        }
        return opaque >= 14
    }

    private fun computeOpaqueBounds(bmp: Bitmap, alphaThreshold: Int = 128): Rect {
        val w = bmp.width
        val h = bmp.height
        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (((bmp.getPixel(x, y) ushr 24) and 0xFF) >= alphaThreshold) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX || maxY < minY) {
            return Rect(0, 0, w, h)
        }
        return Rect(minX, minY, maxX + 1, maxY + 1)
    }

    private fun hasAnyVisiblePixel(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        for (y in 0 until h step 2) {
            for (x in 0 until w step 2) {
                if (((bmp.getPixel(x, y) ushr 24) and 0xFF) >= 24) return true
            }
        }
        return false
    }

    private fun fillAlphaMask(canvas: Canvas, maskSource: Bitmap, color: Int) {
        val w = maskSource.width
        val h = maskSource.height
        val src = IntArray(w * h)
        maskSource.getPixels(src, 0, w, 0, 0, w, h)
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        for (i in src.indices) {
            val a = (src[i] ushr 24) and 0xFF
            src[i] = if (a > 0) Color.argb(a, r, g, b) else 0
        }
        val plate = Bitmap.createBitmap(src, w, h, Bitmap.Config.ARGB_8888)
        if (w == canvas.width && h == canvas.height) {
            canvas.drawBitmap(plate, 0f, 0f, null)
        } else {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                plate,
                Rect(0, 0, w, h),
                Rect(0, 0, canvas.width, canvas.height),
                paint,
            )
        }
        plate.recycle()
    }

    private fun renderLayerChildBitmap(
        parent: LayerDrawable,
        child: Drawable,
        size: Int,
    ): Bitmap? {
        val prevParentBounds = Rect(parent.bounds)
        val prevChildBounds = Rect(child.bounds)
        return try {
            parent.setBounds(0, 0, size, size)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            if (child.bounds.isEmpty) {
                child.setBounds(0, 0, size, size)
            }
            child.draw(canvas)
            bmp
        } catch (_: Throwable) {
            null
        } finally {
            child.bounds = prevChildBounds
            parent.bounds = prevParentBounds
        }
    }

    private fun renderLayerRangeBitmap(
        parent: LayerDrawable,
        startIndex: Int,
        endExclusive: Int,
        size: Int,
    ): Bitmap? {
        val prevParentBounds = Rect(parent.bounds)
        val childCount = (endExclusive - startIndex).coerceAtLeast(0)
        val prevChildBounds = ArrayList<Pair<Drawable, Rect>>(childCount)
        return try {
            parent.setBounds(0, 0, size, size)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            for (i in startIndex until endExclusive) {
                val child = parent.getDrawable(i) ?: continue
                prevChildBounds.add(child to Rect(child.bounds))
                if (child.bounds.isEmpty) {
                    child.setBounds(0, 0, size, size)
                }
                child.draw(canvas)
            }
            bmp
        } catch (_: Throwable) {
            null
        } finally {
            for ((child, bounds) in prevChildBounds) {
                child.bounds = bounds
            }
            parent.bounds = prevParentBounds
        }
    }

    private fun renderToBitmap(
        drawable: Drawable,
        size: Int,
        depth: Int = 0,
        paddingPx: Int = 0,
    ): Bitmap? {
        if (depth >= MAX_DRAWABLE_DEPTH) return null
        if (drawable is BitmapDrawable) {
            val bmp = drawable.bitmap
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                val soft = if (bmp.config == Bitmap.Config.HARDWARE) {
                    runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                } else {
                    bmp
                }
                if (soft != null) {
                    return runCatching {
                        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(output)
                        val srcRect = Rect(0, 0, soft.width, soft.height)
                        val dstRect = Rect(-paddingPx, -paddingPx, size + paddingPx, size + paddingPx)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        canvas.drawBitmap(soft, srcRect, dstRect, paint)
                        output
                    }.also {
                        if (soft !== bmp) soft.recycle()
                    }.getOrNull()
                }
            }
        }
        val direct = runCatching {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val prevBounds = Rect(drawable.bounds)
            drawable.setBounds(-paddingPx, -paddingPx, size + paddingPx, size + paddingPx)
            drawable.draw(canvas)
            drawable.bounds = prevBounds
            bitmap
        }.getOrNull()
        if (direct != null) return direct

        if (drawable is DrawableWrapper) {
            val wrapped = drawable.drawable
            if (wrapped != null && wrapped !== drawable) {
                return renderToBitmap(wrapped, size, depth + 1, paddingPx)
            }
        }
        return null
    }

    private fun resolveRenderSize(drawable: Drawable): Int {
        val rawW = drawable.intrinsicWidth
        val rawH = drawable.intrinsicHeight
        val preferred = max(rawW, rawH)
        return when {
            preferred <= 0 -> DEFAULT_ICON_SIZE_PX
            preferred > MAX_ICON_SIZE_PX -> MAX_ICON_SIZE_PX
            preferred < MIN_ICON_SIZE_PX -> MIN_ICON_SIZE_PX
            else -> preferred
        }
    }

    private fun computeContentHash(bitmap: Bitmap): Int {
        val w = bitmap.width
        val h = bitmap.height
        var hash = w * 31 + h
        val stepX = max(1, w / 10)
        val stepY = max(1, h / 10)
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                hash = hash * 31 + bitmap.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    private fun isTransparentDrawable(iconView: View): Boolean {
        return runCatching {
            XposedHelpers.getBooleanField(iconView, FIELD_IS_TRANSPARENT_DRAWABLE)
        }.getOrDefault(false)
    }

    private fun colorDistance(px: Int, r: Int, g: Int, b: Int): Float {
        val dr = (Color.red(px) - r).toFloat()
        val dg = (Color.green(px) - g).toFloat()
        val db = (Color.blue(px) - b).toFloat()
        return sqrt(dr * dr + dg * dg + db * db)
    }

    private fun luminance(color: Int): Float {
        return (0.2126f * Color.red(color) +
            0.7152f * Color.green(color) +
            0.0722f * Color.blue(color)) / 255f
    }

    companion object {
        private const val LOG_TAG = "LockBlurHome"
        const val DARK_PLATE_COLOR: Int = 0xFF151515.toInt()
        private const val DARK_R = 0x15
        private const val DARK_G = 0x15
        private const val DARK_B = 0x15

        private const val MASK_RING_SAMPLES = 16
        private val RING_COS_16 = FloatArray(MASK_RING_SAMPLES) { i ->
            cos(i * (2.0 * PI / MASK_RING_SAMPLES)).toFloat()
        }
        private val RING_SIN_16 = FloatArray(MASK_RING_SAMPLES) { i ->
            sin(i * (2.0 * PI / MASK_RING_SAMPLES)).toFloat()
        }

        private const val VISUAL_SAMPLE_RENDER_PX = 48
        private const val DEFAULT_ICON_SIZE_PX = 128
        private const val MIN_ICON_SIZE_PX = 96
        private const val MAX_ICON_SIZE_PX = 192
        private const val MAX_DIRECT_BITMAP_PX = 320
        private const val MAX_DRAWABLE_DEPTH = 4
        private const val MAX_COMPONENT_SCAN_DEPTH = 4
        private const val MAX_COMPONENT_SCAN_OBJECTS = 48
        private const val MAX_CACHED_BITMAPS = 320
        private const val MAX_CACHED_COMPONENTS = 480

        private const val ADAPTIVE_CACHE_SALT = 0x5A3C7E1B
        private const val LAYERED_CACHE_SALT = 0x2F91D46C

        private const val FIELD_IS_TRANSPARENT_DRAWABLE = "isTransparentDrawable"
        private const val METHOD_SET_ICON = "setIcon"
    }
}

package com.example.hook

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure Android View widgets for the SystemUI in-place Lock Screen editor.
 * Zero AndroidX / external library dependencies so everything runs safely inside SystemUI.
 */
internal object FrostedSurfaceDrawer {
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val matrix = Matrix()
    private val clipPath = Path()
    private val bounds = RectF()
    private val loc = IntArray(2)

    fun drawPill(
        canvas: Canvas,
        view: View,
        blurredBgProvider: (() -> Bitmap?)?,
        tintColor: Int,
        fallbackColor: Int,
        cornerRadius: Float = Float.MAX_VALUE,
    ) {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = min(cornerRadius, min(w, h) * 0.5f)
        bounds.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(bounds, r, r, Path.Direction.CW)
        drawClipped(canvas, view, blurredBgProvider, tintColor, fallbackColor, clipPath)
    }

    fun drawCircle(
        canvas: Canvas,
        view: View,
        cx: Float,
        cy: Float,
        radius: Float,
        blurredBgProvider: (() -> Bitmap?)?,
        tintColor: Int,
        fallbackColor: Int,
    ) {
        if (radius <= 0f) return
        clipPath.reset()
        clipPath.addCircle(cx, cy, radius, Path.Direction.CW)
        drawClipped(canvas, view, blurredBgProvider, tintColor, fallbackColor, clipPath)
    }

    private fun drawClipped(
        canvas: Canvas,
        view: View,
        blurredBgProvider: (() -> Bitmap?)?,
        tintColor: Int,
        fallbackColor: Int,
        path: Path,
    ) {
        val blurred = blurredBgProvider?.invoke()
        val save = canvas.save()
        canvas.clipPath(path)

        var drewBitmap = false
        if (blurred != null && !blurred.isRecycled) {
            val ctx = view.context
            val (displayW, displayH) = BackdropGeometry.readDisplaySize(ctx)
            if (displayW > 0 && displayH > 0) {
                view.getLocationOnScreen(loc)
                val ok = BackdropGeometry.computeCenterCropMatrix(
                    bitmapWidth = blurred.width,
                    bitmapHeight = blurred.height,
                    displayWidth = displayW,
                    displayHeight = displayH,
                    winX = loc[0].toFloat(),
                    winY = loc[1].toFloat(),
                    outMatrix = matrix,
                )
                if (ok) {
                    canvas.drawBitmap(blurred, matrix, bitmapPaint)
                    drewBitmap = true
                }
            }
        }

        tintPaint.color = if (drewBitmap) tintColor else fallbackColor
        canvas.drawPath(path, tintPaint)
        canvas.restoreToCount(save)
    }
}

/**
 * Borderless frosted pill text button ("Hủy" / "Hoàn tất") with live blurred wallpaper backing.
 */
@SuppressLint("ViewConstructor")
internal class FrostedPillTextView(
    context: Context,
    text: String,
    private val tintColor: Int,
    private val fallbackColor: Int,
    textColor: Int,
    private val blurredBgProvider: (() -> Bitmap?)?,
    horizontalPadDp: Float = 20f,
    textSp: Float = 15f,
) : TextView(context) {

    private val density = context.resources.displayMetrics.density

    init {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(textColor)
        gravity = Gravity.CENTER
        minHeight = (48f * density).roundToInt()
        minWidth = (76f * density).roundToInt()
        val padH = (horizontalPadDp * density).roundToInt()
        val padV = (10f * density).roundToInt()
        setPadding(padH, padV, padH, padV)
        background = null
        isClickable = true
        isFocusable = true
    }

    override fun onDraw(canvas: Canvas) {
        val alphaFactor = if (isPressed && isEnabled) 0.78f else 1f
        val effectiveTint = scaleAlpha(tintColor, alphaFactor)
        val effectiveFallback = scaleAlpha(fallbackColor, alphaFactor)
        FrostedSurfaceDrawer.drawPill(
            canvas = canvas,
            view = this,
            blurredBgProvider = blurredBgProvider,
            tintColor = effectiveTint,
            fallbackColor = effectiveFallback,
        )
        super.onDraw(canvas)
    }

    override fun dispatchSetPressed(pressed: Boolean) {
        super.dispatchSetPressed(pressed)
        invalidate()
    }
}

/**
 * Borderless frosted pill label used for transient resize/status hints.
 */
@SuppressLint("ViewConstructor")
internal class FrostedHintView(
    context: Context,
    private val blurredBgProvider: (() -> Bitmap?)?,
) : TextView(context) {

    private val density = context.resources.displayMetrics.density
    private val tintColor = Color.argb(122, 18, 20, 24)
    private val fallbackColor = Color.argb(158, 18, 20, 24)

    init {
        text = ""
        visibility = View.GONE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(Color.argb(242, 255, 255, 255))
        gravity = Gravity.CENTER
        val padH = (16f * density).roundToInt()
        val padV = (7f * density).roundToInt()
        setPadding(padH, padV, padH, padV)
        background = null
    }

    override fun onDraw(canvas: Canvas) {
        FrostedSurfaceDrawer.drawPill(
            canvas = canvas,
            view = this,
            blurredBgProvider = blurredBgProvider,
            tintColor = tintColor,
            fallbackColor = fallbackColor,
        )
        super.onDraw(canvas)
    }
}

/**
 * Borderless 48dp circular icon button with live blurred wallpaper backing and One UI 6 outline icons.
 */
@SuppressLint("ViewConstructor")
internal class OneUiFrostedIconButton(
    context: Context,
    private val iconType: IconType,
    private val blurredBgProvider: (() -> Bitmap?)?,
    private val drawOwnFrostedCircle: Boolean = true,
) : View(context) {

    enum class IconType {
        COPY_OUTLINE,
        REFRESH,
        CLOSE,
    }

    private val density = context.resources.displayMetrics.density
    private var isActive = false
    private val iconMatrix = Matrix()
    private val sourcePath = Path()
    private val drawPath = Path()
    private val subtleCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val strokeIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    init {
        isClickable = true
        isFocusable = true
        minimumWidth = (48f * density).roundToInt()
        minimumHeight = (48f * density).roundToInt()
    }

    fun setActive(active: Boolean) {
        if (isActive == active) return
        isActive = active
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = min(width, height) * 0.5f
        val pressedScale = if (isPressed && isEnabled) 0.78f else 1f

        val iconColor: Int
        if (drawOwnFrostedCircle) {
            val tint = if (isActive) {
                scaleAlpha(Color.argb(218, 255, 255, 255), pressedScale)
            } else {
                scaleAlpha(Color.argb(122, 18, 20, 24), pressedScale)
            }
            val fallback = if (isActive) {
                scaleAlpha(Color.argb(238, 255, 255, 255), pressedScale)
            } else {
                scaleAlpha(Color.argb(166, 20, 22, 26), pressedScale)
            }
            FrostedSurfaceDrawer.drawCircle(
                canvas = canvas,
                view = this,
                cx = cx,
                cy = cy,
                radius = r,
                blurredBgProvider = blurredBgProvider,
                tintColor = tint,
                fallbackColor = fallback,
            )
            iconColor = if (isActive) Color.rgb(18, 20, 24) else Color.WHITE
        } else {
            subtleCirclePaint.color = scaleAlpha(
                Color.argb(if (isPressed) 84 else 48, 255, 255, 255),
                1f,
            )
            canvas.drawCircle(cx, cy, r - 4f * density, subtleCirclePaint)
            iconColor = Color.WHITE
        }

        val iconSize = if (iconType == IconType.CLOSE) 20f * density else 23f * density
        val scale = iconSize / 24f
        iconMatrix.setScale(scale, scale)
        iconMatrix.postTranslate(cx - iconSize * 0.5f, cy - iconSize * 0.5f)

        when (iconType) {
            IconType.COPY_OUTLINE -> {
                strokeIconPaint.color = iconColor
                strokeIconPaint.strokeWidth = 1.55f * density
                buildOuiCopyOutlinePath(sourcePath)
                drawPath.set(sourcePath)
                drawPath.transform(iconMatrix)
                canvas.drawPath(drawPath, strokeIconPaint)
            }
            IconType.REFRESH -> {
                fillIconPaint.color = iconColor
                buildOuiRefreshPath(sourcePath)
                drawPath.set(sourcePath)
                drawPath.transform(iconMatrix)
                canvas.drawPath(drawPath, fillIconPaint)
            }
            IconType.CLOSE -> {
                fillIconPaint.color = iconColor
                buildOuiClosePath(sourcePath)
                drawPath.set(sourcePath)
                drawPath.transform(iconMatrix)
                canvas.drawPath(drawPath, fillIconPaint)
            }
        }
    }

    override fun dispatchSetPressed(pressed: Boolean) {
        super.dispatchSetPressed(pressed)
        invalidate()
    }
}

/**
 * Samsung One UI 6 standard 4-dot rotating circular progress indicator (`sesl_vector_drawable_progress`).
 * Dot colors customized per spec:
 *  - 3 blue dots -> white 50% alpha (#80FFFFFF)
 *  - 1 green dot -> opaque white (#FFFFFFFF)
 */
internal class SamsungDotsProgressView(context: Context) : View(context) {
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val primaryDotColor = Color.WHITE
    private val secondaryDotColor = Color.argb(128, 255, 255, 255)

    // Matches sesl_progress_indeterminate_circle_interpolator1 & sine_in_out_70
    private val shrinkInterpolator = PathInterpolator(0.33f, 0f, 0.30f, 1f)
    private val expandInterpolator = PathInterpolator(0.34f, 0f, 0.31f, 0.97f)

    private var animator: ValueAnimator? = null
    private var cycleFraction: Float = 0f

    fun startAnimation() {
        if (animator?.isRunning == true) return
        stopAnimation()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CYCLE_DURATION_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                cycleFraction = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stopAnimation() {
        animator?.cancel()
        animator = null
        cycleFraction = 0f
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val scale = size / 96f

        // Exact SESL dot geometry: viewport 96, dot radius 2.25 * 4 = 9, orbit 35 <-> 15
        val dotRadius = 9f * scale
        val split = 500f / 983f
        val orbitRaw = if (cycleFraction <= split) {
            val t = shrinkInterpolator.getInterpolation((cycleFraction / split).coerceIn(0f, 1f))
            35f + (15f - 35f) * t
        } else {
            val t = expandInterpolator.getInterpolation(((cycleFraction - split) / (1f - split)).coerceIn(0f, 1f))
            15f + (35f - 15f) * t
        }
        val orbit = orbitRaw * scale
        val baseAngleRad = Math.toRadians((cycleFraction * 360f).toDouble())

        // Order matches sesl_vector_drawable_progress: dot4 (+X) = green/opaque white, dots 1..3 = blue/50% white
        for (i in 0 until 4) {
            val angle = baseAngleRad + i * (Math.PI * 0.5)
            val dx = (cos(angle) * orbit).toFloat()
            val dy = (sin(angle) * orbit).toFloat()
            dotPaint.color = if (i == 0) primaryDotColor else secondaryDotColor
            canvas.drawCircle(cx + dx, cy + dy, dotRadius, dotPaint)
        }
    }

    companion object {
        private const val CYCLE_DURATION_MS = 983L
    }
}

/**
 * Expanded Depth Wallpaper pill card: [[A] [B] [C]]
 *  - A: SamsungDotsProgressView (3x white 50%, 1x opaque white)
 *  - B: "Đang làm hình nền của bạn trở nên có chiều sâu..."
 *  - C: One UI close/cancel icon button (`ic_oui_close`)
 * Backed by live frosted blurred wallpaper and animated with the exact sweep gradient
 * from `Button_White_Gradient_832d750e.json`.
 */
@SuppressLint("ViewConstructor")
internal class DepthProcessingCardView(
    context: Context,
    private val isVietnamese: Boolean = false,
    private val blurredBgProvider: (() -> Bitmap?)?,
    onCancelClick: () -> Unit,
) : LinearLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val tintColor = Color.argb(148, 18, 19, 22)
    private val fallbackColor = Color.argb(182, 18, 19, 22)

    private val progressView: SamsungDotsProgressView
    private val cancelButton: OneUiFrostedIconButton

    // Sweep animation ported directly from Button_White_Gradient_832d750e.json
    // fr=29.97, ip=123, op=162 (~1301ms), sweep t=127..160 (delay ~133ms, sweep ~1101ms)
    private val sweepInterpolator = PathInterpolator(0.88f, 0f, 0.12f, 1f)
    private var sweepAnimator: ValueAnimator? = null
    private var sweepCycleFraction: Float = 0f

    private val clipPath = Path()
    private val cardRect = RectF()
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sweepMatrix = Matrix()
    private var cachedSweepShaderWidth: Float = -1f
    private var sweepShader: LinearGradient? = null

    init {
        setWillNotDraw(false)
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56f)
        setPadding(dp(16f), dp(6f), dp(6f), dp(6f))
        background = null
        elevation = 0f
        translationZ = 0f
        outlineProvider = null
        clipToOutline = false

        progressView = SamsungDotsProgressView(context)
        addView(
            progressView,
            LayoutParams(dp(26f), dp(26f)).apply {
                marginEnd = dp(12f)
            },
        )

        val messageView = TextView(context).apply {
            text = if (isVietnamese) {
                "Đang làm hình nền của bạn trở nên có chiều sâu..."
            } else {
                "Adding depth to your wallpaper..."
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setLineSpacing(dp(1.5f).toFloat(), 1f)
        }
        addView(
            messageView,
            LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        cancelButton = OneUiFrostedIconButton(
            context = context,
            iconType = OneUiFrostedIconButton.IconType.CLOSE,
            blurredBgProvider = null,
            drawOwnFrostedCircle = false,
        ).apply {
            contentDescription = if (isVietnamese) {
                "Hủy xử lý Hình nền chiều sâu"
            } else {
                "Cancel Depth wallpaper processing"
            }
            setOnClickListener { onCancelClick() }
        }
        addView(
            cancelButton,
            LayoutParams(dp(48f), dp(48f)).apply {
                marginStart = dp(4f)
            },
        )
    }

    fun startAnimations() {
        progressView.startAnimation()
        if (sweepAnimator?.isRunning == true) return
        sweepAnimator?.cancel()
        sweepAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SWEEP_CYCLE_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                sweepCycleFraction = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stopAnimations() {
        progressView.stopAnimation()
        sweepAnimator?.cancel()
        sweepAnimator = null
        sweepCycleFraction = 0f
    }

    override fun onDetachedFromWindow() {
        stopAnimations()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. Live blurred frosted glass pill backing (zero border).
        FrostedSurfaceDrawer.drawPill(
            canvas = canvas,
            view = this,
            blurredBgProvider = blurredBgProvider,
            tintColor = tintColor,
            fallbackColor = fallbackColor,
        )

        // 2. White gradient sweep clipped cleanly to the rounded pill.
        val sweepStartFrac = (127f - 123f) / (162f - 123f)
        val sweepEndFrac = (160f - 123f) / (162f - 123f)
        if (sweepCycleFraction in sweepStartFrac..sweepEndFrac) {
            val rawT = ((sweepCycleFraction - sweepStartFrac) / (sweepEndFrac - sweepStartFrac))
                .coerceIn(0f, 1f)
            val easedT = sweepInterpolator.getInterpolation(rawT)

            val bandWidth = w * (240f / 488f)
            if (cachedSweepShaderWidth != bandWidth || sweepShader == null) {
                cachedSweepShaderWidth = bandWidth
                // Exact stops from Button_White_Gradient_832d750e.json (softened max alpha so white text stays crisp)
                val maxA = 96
                sweepShader = LinearGradient(
                    -bandWidth * 0.5f,
                    0f,
                    bandWidth * 0.5f,
                    0f,
                    intArrayOf(
                        Color.argb(0, 255, 255, 255),
                        Color.argb((maxA * 0.5f).roundToInt(), 255, 255, 255),
                        Color.argb(maxA, 255, 255, 255),
                        Color.argb(maxA, 255, 255, 255),
                        Color.argb(maxA, 255, 255, 255),
                        Color.argb((maxA * 0.5f).roundToInt(), 255, 255, 255),
                        Color.argb(0, 255, 255, 255),
                    ),
                    floatArrayOf(0f, 0.135f, 0.271f, 0.505f, 0.738f, 0.869f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }

            // Lottie translates center X from -138 to 599 in a 488-wide comp.
            val startX = w * (-138f / 488f)
            val endX = w * (599f / 488f)
            val centerX = startX + (endX - startX) * easedT

            sweepMatrix.setTranslate(centerX, 0f)
            sweepShader?.setLocalMatrix(sweepMatrix)
            sweepPaint.shader = sweepShader

            val r = min(w, h) * 0.5f
            cardRect.set(0f, 0f, w, h)
            clipPath.reset()
            clipPath.addRoundRect(cardRect, r, r, Path.Direction.CW)

            val save = canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawRect(centerX - bandWidth * 0.5f, 0f, centerX + bandWidth * 0.5f, h, sweepPaint)
            canvas.restoreToCount(save)
        }

        super.onDraw(canvas)
    }

    private fun dp(value: Float): Int = (value * density).roundToInt()

    companion object {
        // (162 - 123) / 29.97 * 1000 = 1301ms
        private const val SWEEP_CYCLE_MS = 1301L
    }
}

private fun scaleAlpha(color: Int, factor: Float): Int {
    val a = (Color.alpha(color) * factor).roundToInt().coerceIn(0, 255)
    return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
}

/** Exact vector geometry of `io.github.oneuiproject:icons` `ic_oui_copy_outline`. */
private fun buildOuiCopyOutlinePath(path: Path) {
    path.reset()
    path.fillType = Path.FillType.EVEN_ODD
    path.moveTo(14.11f, 7.5295f)
    path.lineTo(7.11f, 7.5295f)
    path.cubicTo(6.01f, 7.5295f, 5.11f, 8.4295f, 5.11f, 9.5295f)
    path.lineTo(5.11f, 17.7795f)
    path.cubicTo(5.11f, 18.8805f, 6.01f, 19.7795f, 7.11f, 19.7795f)
    path.lineTo(13.61f, 19.7795f)
    path.cubicTo(14.71f, 19.7795f, 15.61f, 18.8805f, 15.61f, 17.7795f)
    path.lineTo(15.61f, 9.0295f)
    path.cubicTo(15.61f, 8.2045f, 14.935f, 7.5295f, 14.11f, 7.5295f)
    path.close()
    path.moveTo(18.881f, 16.216f)
    path.lineTo(18.881f, 6.96f)
    path.cubicTo(18.881f, 5.442f, 17.65f, 4.21f, 16.131f, 4.21f)
    path.lineTo(9.066f, 4.21f)
}

/** Exact vector geometry of `io.github.oneuiproject:icons` `ic_oui_refresh`. */
private fun buildOuiRefreshPath(path: Path) {
    path.reset()
    path.fillType = Path.FillType.EVEN_ODD
    path.moveTo(17.1085f, 5f)
    path.lineTo(19.5755f, 5f)
    path.cubicTo(19.9895f, 5f, 20.3255f, 4.664f, 20.3255f, 4.25f)
    path.cubicTo(20.3255f, 3.836f, 19.9895f, 3.5f, 19.5755f, 3.5f)
    path.lineTo(14.8955f, 3.5f)
    path.cubicTo(14.2115f, 3.5f, 13.6545f, 4.057f, 13.6545f, 4.742f)
    path.lineTo(13.6545f, 9.16f)
    path.cubicTo(13.6545f, 9.574f, 13.9895f, 9.91f, 14.4045f, 9.91f)
    path.cubicTo(14.8185f, 9.91f, 15.1545f, 9.574f, 15.1545f, 9.16f)
    path.lineTo(15.1545f, 5.563f)
    path.cubicTo(17.5645f, 6.756f, 19.1095f, 9.215f, 19.1095f, 11.912f)
    path.cubicTo(19.1095f, 15.82f, 15.9205f, 19f, 11.9995f, 19f)
    path.cubicTo(8.0805f, 19f, 4.8905f, 15.82f, 4.8905f, 11.912f)
    path.cubicTo(4.8905f, 8.659f, 7.0975f, 5.832f, 10.2565f, 5.038f)
    path.cubicTo(10.6585f, 4.938f, 10.9025f, 4.529f, 10.8005f, 4.128f)
    path.cubicTo(10.7005f, 3.727f, 10.2915f, 3.482f, 9.8905f, 3.583f)
    path.cubicTo(6.0635f, 4.546f, 3.3905f, 7.971f, 3.3905f, 11.912f)
    path.cubicTo(3.3905f, 16.647f, 7.2535f, 20.5f, 11.9995f, 20.5f)
    path.cubicTo(16.7475f, 20.5f, 20.6095f, 16.647f, 20.6095f, 11.912f)
    path.cubicTo(20.6095f, 9.154f, 19.2785f, 6.599f, 17.1085f, 5f)
    path.close()
}

/** Exact vector geometry of `io.github.oneuiproject:icons` `ic_oui_close`. */
private fun buildOuiClosePath(path: Path) {
    path.reset()
    path.fillType = Path.FillType.WINDING
    path.moveTo(13.06f, 11.9994f)
    path.lineTo(19.031f, 6.0304f)
    path.cubicTo(19.324f, 5.7374f, 19.324f, 5.2634f, 19.031f, 4.9704f)
    path.cubicTo(18.738f, 4.6774f, 18.262f, 4.6774f, 17.97f, 4.9704f)
    path.lineTo(11.999f, 10.9384f)
    path.lineTo(6.03f, 4.9704f)
    path.cubicTo(5.737f, 4.6774f, 5.262f, 4.6774f, 4.969f, 4.9704f)
    path.cubicTo(4.676f, 5.2634f, 4.676f, 5.7374f, 4.969f, 6.0304f)
    path.lineTo(10.939f, 11.9994f)
    path.lineTo(4.969f, 17.9704f)
    path.cubicTo(4.676f, 18.2634f, 4.676f, 18.7374f, 4.969f, 19.0304f)
    path.cubicTo(5.116f, 19.1774f, 5.307f, 19.2494f, 5.499f, 19.2494f)
    path.cubicTo(5.692f, 19.2494f, 5.883f, 19.1774f, 6.03f, 19.0304f)
    path.lineTo(11.999f, 13.0614f)
    path.lineTo(17.97f, 19.0304f)
    path.cubicTo(18.116f, 19.1774f, 18.308f, 19.2494f, 18.5f, 19.2494f)
    path.cubicTo(18.692f, 19.2494f, 18.884f, 19.1774f, 19.031f, 19.0304f)
    path.cubicTo(19.324f, 18.7374f, 19.324f, 18.2634f, 19.031f, 17.9704f)
    path.lineTo(13.06f, 11.9994f)
    path.close()
}

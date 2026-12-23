package com.example.hook

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure Android View overlay injected into NotificationPanelView during in-place clock editing.
 *
 * UI contract:
 *  - Borderless frosted blurred glass buttons throughout (no thin strokes anywhere).
 *  - On entry, the clock frame is a plain rounded rectangle with no corner circles.
 *  - Tapping the clock reveals 4 solid borderless white corner circles supporting resize from any corner.
 *  - Tapping outside the clock hides the 4 corner circles.
 *  - Bottom action bar shows labeled One UI outline buttons: [Depth Wallpaper] and [Đặt lại / Reset].
 *  - During Depth Wallpaper processing: hide Reset and bottom labels, smoothly expand Depth Wallpaper
 *    into a frosted pill card [[Samsung 4-dot loader] [message] [One UI close]] with the white
 *    gradient sweep animation from `Button_White_Gradient_832d750e.json`.
 */
@SuppressLint("ViewConstructor")
internal class LockClockPositionOverlay(
    context: Context,
    private val isVietnamese: Boolean,
    private val onDragStart: () -> Unit,
    private val onDragTo: (targetClockLeft: Float, targetClockTop: Float) -> Unit,
    private val onDragEnd: () -> Unit,
    private val onResizeTo: (targetScale: Float, anchorClockLeft: Float, anchorClockTop: Float) -> Unit,
    private val onResizeEnd: () -> Unit,
    private val onToggleDepth: () -> Unit,
    private val onCancelDepthProcessing: () -> Unit,
    private val onReset: () -> Unit,
    private val onCancel: () -> Unit,
    private val onDone: () -> Unit,
    private val blurredBgProvider: (() -> Bitmap?)? = null,
) : FrameLayout(context) {

    data class BoundsState(
        val clockRect: RectF,
        val safeRect: RectF,
        val screenWidth: Float,
        val hasStackLimit: Boolean,
        val isStackEnabled: Boolean,
        val isCentered: Boolean,
        val currentScale: Float,
        val baseClockWidth: Float,
        val baseClockHeight: Float,
        val minScale: Float,
        val maxScale: Float,
        val extraAboveClock: Float = 0f,
        val extraBelowClock: Float = 0f,
    )

    private enum class InteractionMode {
        NONE,
        DRAG,
        RESIZE,
    }

    private enum class ResizeCorner {
        NONE,
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT,
    }

    private val density = context.resources.displayMetrics.density
    private val framePadX = 8f * density
    private val framePadY = 5f * density
    private val frameCornerRadius = 10f * density
    private val resizeHandleRadius = 9.5f * density
    private val resizeHitRadius = 28f * density
    private val touchSlopExtra = 18f * density
    private val centerSnapPx = 10f * density
    private val scaleSnapTolerance = 0.035f

    private val clockFrameRect = RectF()
    private val safeAreaRect = RectF()
    private val frameDrawRect = RectF()
    private val expandedHitRect = RectF()
    private val overlayLoc = IntArray(2)

    private var currentScreenW = 0f
    private var hasStackLimit = false
    private var isStackEnabled = false
    private var isCentered = false
    private var currentScale = 1f
    private var baseClockW = 1f
    private var baseClockH = 1f
    private var minScale = 0.65f
    private var maxScale = 1.65f
    private var extraAboveClock = 0f
    private var extraBelowClock = 0f

    private var isFrameSelected = false
    private var interactionMode = InteractionMode.NONE
    private var activeResizeCorner = ResizeCorner.NONE
    private var wasCenteredDuringDrag = false
    private var wasDefaultScaleDuringResize = false

    private var dragGrabOffsetX = 0f
    private var dragGrabOffsetY = 0f
    private var resizeAnchorLeft = 0f
    private var resizeAnchorTop = 0f
    private var resizeAnchorRight = 0f
    private var resizeAnchorBottom = 0f
    private var hasValidState = false

    private var depthEnabled = false
    private var isProcessingDepth = false
    private var hasUnsavedChanges = false
    private val dragTouchSlopPx = 5f * density
    private var dragDownRawX = 0f
    private var dragDownRawY = 0f
    private var dragActivated = false
    private var transientStatusMessage: String? = null
    private val clearStatusRunnable = Runnable {
        transientStatusMessage = null
        if (!isProcessingDepth && interactionMode != InteractionMode.RESIZE) {
            hintLabel.text = ""
            hintLabel.visibility = View.GONE
        }
    }

    private val frameFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(22, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val frameBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val centerGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }

    private val cancelButton: FrostedPillTextView
    private val doneButton: FrostedPillTextView
    private val bottomActionContainer: LinearLayout
    private val depthSlot: LinearLayout
    private val resetSlot: LinearLayout
    private val depthButton: OneUiFrostedIconButton
    private val resetButton: OneUiFrostedIconButton
    private val processingCard: DepthProcessingCardView
    private val hintLabel: FrostedHintView
    private val topBarMargin = (14f * density).roundToInt()

    private val expandInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        keepScreenOn = true
        elevation = 0f
        translationZ = 0f
        outlineProvider = null
        clipToOutline = false

        cancelButton = FrostedPillTextView(
            context = context,
            text = if (isVietnamese) "Hủy" else "Cancel",
            tintColor = Color.argb(122, 18, 20, 24),
            fallbackColor = Color.argb(166, 20, 22, 26),
            textColor = Color.WHITE,
            blurredBgProvider = blurredBgProvider,
        ).apply {
            contentDescription = if (isVietnamese) "Hủy chỉnh vị trí đồng hồ" else "Cancel clock position editing"
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (isProcessingDepth) {
                    onCancelDepthProcessing()
                } else {
                    onCancel()
                }
            }
        }

        doneButton = FrostedPillTextView(
            context = context,
            text = if (isVietnamese) "Hoàn tất" else "Done",
            tintColor = Color.argb(218, 255, 255, 255),
            fallbackColor = Color.argb(238, 255, 255, 255),
            textColor = Color.rgb(18, 20, 24),
            blurredBgProvider = blurredBgProvider,
        ).apply {
            visibility = View.GONE
            contentDescription = if (isVietnamese) "Lưu vị trí đồng hồ" else "Save clock position"
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                onDone()
            }
        }

        depthButton = OneUiFrostedIconButton(
            context = context,
            iconType = OneUiFrostedIconButton.IconType.COPY_OUTLINE,
            blurredBgProvider = blurredBgProvider,
        ).apply {
            contentDescription = if (isVietnamese) {
                "Bật hoặc tắt Hình nền chiều sâu"
            } else {
                "Toggle Depth wallpaper"
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onToggleDepth()
            }
        }

        resetButton = OneUiFrostedIconButton(
            context = context,
            iconType = OneUiFrostedIconButton.IconType.REFRESH,
            blurredBgProvider = blurredBgProvider,
        ).apply {
            contentDescription = if (isVietnamese) {
                "Đặt lại vị trí đồng hồ"
            } else {
                "Reset clock position"
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onReset()
            }
        }

        depthSlot = buildLabeledSlot(
            button = depthButton,
            label = if (isVietnamese) "Hình nền chiều sâu" else "Depth wallpaper",
        )
        resetSlot = buildLabeledSlot(
            button = resetButton,
            label = if (isVietnamese) "Đặt lại" else "Reset",
        )

        processingCard = DepthProcessingCardView(
            context = context,
            isVietnamese = isVietnamese,
            blurredBgProvider = blurredBgProvider,
            onCancelClick = {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onCancelDepthProcessing()
            },
        ).apply {
            visibility = View.GONE
        }

        bottomActionContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            addView(
                depthSlot,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = dp(24f)
                },
            )
            addView(
                resetSlot,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                processingCard,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        hintLabel = FrostedHintView(context, blurredBgProvider)

        addView(
            cancelButton,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.START
                marginStart = topBarMargin
                topMargin = dp(48f)
            },
        )
        addView(
            doneButton,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.END
                marginEnd = topBarMargin
                topMargin = dp(48f)
            },
        )
        addView(
            hintLabel,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(176f)
            },
        )
        addView(
            bottomActionContainer,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                marginStart = dp(20f)
                marginEnd = dp(20f)
                bottomMargin = dp(76f)
            },
        )
    }

    private fun buildLabeledSlot(button: View, label: String): LinearLayout {
        val btnSize = dp(48f)
        val labelView = TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.argb(245, 255, 255, 255))
            gravity = Gravity.CENTER
            maxLines = 1
            setShadowLayer(6f * density, 0f, 1.5f * density, Color.argb(145, 0, 0, 0))
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            minimumWidth = dp(84f)
            addView(button, LinearLayout.LayoutParams(btnSize, btnSize))
            addView(
                labelView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(6f)
                },
            )
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestApplyInsets()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(clearStatusRunnable)
        processingCard.stopAnimations()
        super.onDetachedFromWindow()
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val systemTop = insets.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
        val systemBottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
        val topMarginPx = maxOf(systemTop, dp(28f)) + dp(10f)
        val bottomMarginPx = maxOf(systemBottom, dp(16f)) + dp(68f)

        (cancelButton.layoutParams as? LayoutParams)?.let { lp ->
            lp.topMargin = topMarginPx
            cancelButton.layoutParams = lp
        }
        (doneButton.layoutParams as? LayoutParams)?.let { lp ->
            lp.topMargin = topMarginPx
            doneButton.layoutParams = lp
        }
        (bottomActionContainer.layoutParams as? LayoutParams)?.let { lp ->
            lp.bottomMargin = bottomMarginPx
            bottomActionContainer.layoutParams = lp
        }
        (hintLabel.layoutParams as? LayoutParams)?.let { lp ->
            lp.bottomMargin = bottomMarginPx + dp(94f)
            hintLabel.layoutParams = lp
        }
        return insets
    }

    fun setHasChanges(hasChanges: Boolean) {
        val targetVis = if (hasChanges) View.VISIBLE else View.GONE
        if (hasUnsavedChanges == hasChanges && doneButton.visibility == targetVis) return
        hasUnsavedChanges = hasChanges
        if (hasChanges) {
            doneButton.visibility = View.VISIBLE
            doneButton.isEnabled = !isProcessingDepth
            doneButton.alpha = when {
                isProcessingDepth -> 0.45f
                interactionMode != InteractionMode.NONE -> 0.22f
                else -> 1f
            }
        } else {
            doneButton.animate().cancel()
            doneButton.visibility = View.GONE
        }
    }

    internal fun isDoneButtonVisible(): Boolean = doneButton.visibility == View.VISIBLE

    fun setDepthEnabled(enabled: Boolean) {
        depthEnabled = enabled
        depthButton.setActive(enabled)
    }

    fun setDepthProcessing(processing: Boolean) {
        if (isProcessingDepth == processing) return
        isProcessingDepth = processing

        val transition = TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            addTransition(ChangeBounds().apply { duration = 260L })
            addTransition(Fade().apply { duration = 180L })
            interpolator = expandInterpolator
        }
        TransitionManager.beginDelayedTransition(bottomActionContainer, transition)

        if (processing) {
            removeCallbacks(clearStatusRunnable)
            transientStatusMessage = null
            interactionMode = InteractionMode.NONE
            activeResizeCorner = ResizeCorner.NONE
            isFrameSelected = false

            cancelButton.animate().cancel()
            doneButton.animate().cancel()
            bottomActionContainer.animate().cancel()
            hintLabel.animate().cancel()

            cancelButton.alpha = 1f
            cancelButton.contentDescription = if (isVietnamese) {
                "Hủy xử lý Hình nền chiều sâu"
            } else {
                "Cancel Depth wallpaper processing"
            }
            doneButton.isEnabled = false
            if (hasUnsavedChanges) {
                doneButton.visibility = View.VISIBLE
                doneButton.alpha = 0.45f
            } else {
                doneButton.visibility = View.GONE
            }
            hintLabel.visibility = View.GONE

            // Hide Reset + bottom labels and expand Depth Wallpaper into the sweep card.
            depthSlot.visibility = View.GONE
            resetSlot.visibility = View.GONE
            processingCard.visibility = View.VISIBLE
            processingCard.startAnimations()
        } else {
            processingCard.stopAnimations()
            processingCard.visibility = View.GONE
            depthSlot.visibility = View.VISIBLE
            resetSlot.visibility = View.VISIBLE

            cancelButton.contentDescription = if (isVietnamese) {
                "Hủy chỉnh vị trí đồng hồ"
            } else {
                "Cancel clock position editing"
            }
            cancelButton.alpha = 1f
            doneButton.isEnabled = true
            doneButton.alpha = 1f
            doneButton.visibility = if (hasUnsavedChanges) View.VISIBLE else View.GONE

            val statusMsg = transientStatusMessage
            if (statusMsg != null) {
                hintLabel.text = statusMsg
                hintLabel.alpha = 1f
                hintLabel.visibility = View.VISIBLE
            } else {
                hintLabel.text = ""
                hintLabel.visibility = View.GONE
            }
        }
        invalidate()
    }

    fun showDepthStatusBriefly(message: String) {
        removeCallbacks(clearStatusRunnable)
        transientStatusMessage = message
        hintLabel.text = message
        hintLabel.alpha = 1f
        if (!isProcessingDepth) {
            hintLabel.visibility = View.VISIBLE
        }
        postDelayed(clearStatusRunnable, 2600L)
    }

    fun updateState(state: BoundsState) {
        getLocationOnScreen(overlayLoc)
        val ox = overlayLoc[0].toFloat()
        val oy = overlayLoc[1].toFloat()

        clockFrameRect.set(
            state.clockRect.left - ox,
            state.clockRect.top - oy,
            state.clockRect.right - ox,
            state.clockRect.bottom - oy,
        )
        safeAreaRect.set(
            state.safeRect.left - ox,
            state.safeRect.top - oy,
            state.safeRect.right - ox,
            state.safeRect.bottom - oy,
        )
        frameDrawRect.set(
            clockFrameRect.left - framePadX,
            clockFrameRect.top - framePadY,
            clockFrameRect.right + framePadX,
            clockFrameRect.bottom + framePadY,
        )
        currentScreenW = state.screenWidth
        hasStackLimit = state.hasStackLimit
        isStackEnabled = state.isStackEnabled
        isCentered = state.isCentered
        currentScale = state.currentScale
        baseClockW = state.baseClockWidth.coerceAtLeast(1f)
        baseClockH = state.baseClockHeight.coerceAtLeast(1f)
        minScale = state.minScale
        maxScale = state.maxScale
        extraAboveClock = state.extraAboveClock.coerceAtLeast(0f)
        extraBelowClock = state.extraBelowClock.coerceAtLeast(0f)
        hasValidState = !clockFrameRect.isEmpty && !safeAreaRect.isEmpty

        if (interactionMode == InteractionMode.RESIZE) {
            val pct = (currentScale * 100f).roundToInt()
            hintLabel.text = if (isVietnamese) "Kích thước: $pct%" else "Scale: $pct%"
            hintLabel.alpha = 1f
            hintLabel.visibility = View.VISIBLE
        } else if (interactionMode == InteractionMode.NONE && transientStatusMessage == null) {
            hintLabel.text = ""
            hintLabel.visibility = View.GONE
        }

        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasValidState) return

        val isActive = interactionMode != InteractionMode.NONE
        val isDragging = interactionMode == InteractionMode.DRAG

        // Vertical center snap guide line (bounded invisibly to the safe zone).
        if (isDragging && isCentered && currentScreenW > 0f) {
            val centerX = currentScreenW * 0.5f - overlayLoc[0].toFloat()
            canvas.drawLine(centerX, safeAreaRect.top, centerX, safeAreaRect.bottom, centerGuidePaint)
        }

        // Clock selection frame: plain rounded frame when idle; 4 borderless corner dots when selected.
        frameFillPaint.color = Color.argb(if (isActive || isFrameSelected) 32 else 18, 255, 255, 255)
        frameBorderPaint.color = Color.argb(if (isActive || isFrameSelected) 255 else 220, 255, 255, 255)
        canvas.drawRoundRect(frameDrawRect, frameCornerRadius, frameCornerRadius, frameFillPaint)
        canvas.drawRoundRect(frameDrawRect, frameCornerRadius, frameCornerRadius, frameBorderPaint)

        if (isFrameSelected && !isProcessingDepth) {
            drawCornerHandle(canvas, frameDrawRect.left, frameDrawRect.top, ResizeCorner.TOP_LEFT)
            drawCornerHandle(canvas, frameDrawRect.right, frameDrawRect.top, ResizeCorner.TOP_RIGHT)
            drawCornerHandle(canvas, frameDrawRect.left, frameDrawRect.bottom, ResizeCorner.BOTTOM_LEFT)
            drawCornerHandle(canvas, frameDrawRect.right, frameDrawRect.bottom, ResizeCorner.BOTTOM_RIGHT)
        }
    }

    private fun drawCornerHandle(
        canvas: Canvas,
        x: Float,
        y: Float,
        corner: ResizeCorner,
    ) {
        val radius = if (interactionMode == InteractionMode.RESIZE && activeResizeCorner == corner) {
            resizeHandleRadius * 1.22f
        } else {
            resizeHandleRadius
        }
        handleFillPaint.color = Color.WHITE
        canvas.drawCircle(x, y, radius, handleFillPaint)
    }

    private fun hitTestCorner(rx: Float, ry: Float, ox: Float, oy: Float): ResizeCorner {
        val left = frameDrawRect.left + ox
        val right = frameDrawRect.right + ox
        val top = frameDrawRect.top + oy
        val bottom = frameDrawRect.bottom + oy
        return when {
            hypot(rx - right, ry - bottom) <= resizeHitRadius -> ResizeCorner.BOTTOM_RIGHT
            hypot(rx - left, ry - bottom) <= resizeHitRadius -> ResizeCorner.BOTTOM_LEFT
            hypot(rx - right, ry - top) <= resizeHitRadius -> ResizeCorner.TOP_RIGHT
            hypot(rx - left, ry - top) <= resizeHitRadius -> ResizeCorner.TOP_LEFT
            else -> ResizeCorner.NONE
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isProcessingDepth || !hasValidState) return true

        val rx = event.rawX
        val ry = event.rawY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                getLocationOnScreen(overlayLoc)
                val ox = overlayLoc[0].toFloat()
                val oy = overlayLoc[1].toFloat()

                // When selected, check all 4 corner handles first so corner grabs always resize.
                if (isFrameSelected) {
                    val corner = hitTestCorner(rx, ry, ox, oy)
                    if (corner != ResizeCorner.NONE) {
                        interactionMode = InteractionMode.RESIZE
                        activeResizeCorner = corner
                        wasDefaultScaleDuringResize = abs(currentScale - 1f) <= 0.01f
                        resizeAnchorLeft = clockFrameRect.left + ox
                        resizeAnchorTop = clockFrameRect.top + oy
                        resizeAnchorRight = clockFrameRect.right + ox
                        resizeAnchorBottom = clockFrameRect.bottom + oy
                        animateChrome(mode = interactionMode)
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onDragStart()
                        invalidate()
                        return true
                    }
                }

                expandedHitRect.set(
                    clockFrameRect.left + ox - touchSlopExtra,
                    clockFrameRect.top + oy - touchSlopExtra,
                    clockFrameRect.right + ox + touchSlopExtra,
                    clockFrameRect.bottom + oy + touchSlopExtra,
                )
                if (expandedHitRect.contains(rx, ry)) {
                    isFrameSelected = true
                    interactionMode = InteractionMode.DRAG
                    activeResizeCorner = ResizeCorner.NONE
                    wasCenteredDuringDrag = isCentered
                    dragDownRawX = rx
                    dragDownRawY = ry
                    dragActivated = false
                    dragGrabOffsetX = rx - (clockFrameRect.left + ox)
                    dragGrabOffsetY = ry - (clockFrameRect.top + oy)
                    animateChrome(mode = interactionMode)
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onDragStart()
                    invalidate()
                } else if (isFrameSelected) {
                    // Tapping outside hides the 4 corner resize circles.
                    isFrameSelected = false
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                when (interactionMode) {
                    InteractionMode.RESIZE -> {
                        val minW = baseClockW * minScale * 0.6f
                        val minH = baseClockH * minScale * 0.6f
                        val desiredW = when (activeResizeCorner) {
                            ResizeCorner.TOP_RIGHT, ResizeCorner.BOTTOM_RIGHT -> rx - framePadX - resizeAnchorLeft
                            ResizeCorner.TOP_LEFT, ResizeCorner.BOTTOM_LEFT -> resizeAnchorRight - (rx + framePadX)
                            ResizeCorner.NONE -> baseClockW * currentScale
                        }.coerceAtLeast(minW)
                        val desiredH = when (activeResizeCorner) {
                            ResizeCorner.BOTTOM_LEFT, ResizeCorner.BOTTOM_RIGHT -> ry - framePadY - resizeAnchorTop
                            ResizeCorner.TOP_LEFT, ResizeCorner.TOP_RIGHT -> resizeAnchorBottom - (ry + framePadY)
                            ResizeCorner.NONE -> baseClockH * currentScale
                        }.coerceAtLeast(minH)

                        val rawScale = ((desiredW / baseClockW) + (desiredH / baseClockH)) * 0.5f
                        val snappedScale = if (abs(rawScale - 1f) <= scaleSnapTolerance) {
                            if (!wasDefaultScaleDuringResize) {
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                wasDefaultScaleDuringResize = true
                            }
                            1f
                        } else {
                            wasDefaultScaleDuringResize = false
                            rawScale
                        }
                        val clamped = snappedScale.coerceIn(minScale, maxScale)
                        val newW = baseClockW * clamped
                        val newH = baseClockH * clamped

                        val targetLeft = when (activeResizeCorner) {
                            ResizeCorner.TOP_LEFT, ResizeCorner.BOTTOM_LEFT -> resizeAnchorRight - newW
                            else -> resizeAnchorLeft
                        }
                        val targetTop = when (activeResizeCorner) {
                            ResizeCorner.TOP_LEFT, ResizeCorner.TOP_RIGHT -> resizeAnchorBottom - newH
                            else -> resizeAnchorTop
                        }
                        onResizeTo(clamped, targetLeft, targetTop)
                        return true
                    }
                    InteractionMode.DRAG -> {
                        if (!dragActivated) {
                            if (hypot(rx - dragDownRawX, ry - dragDownRawY) < dragTouchSlopPx) {
                                return true
                            }
                            dragActivated = true
                        }
                        getLocationOnScreen(overlayLoc)
                        val ox = overlayLoc[0].toFloat()
                        val oy = overlayLoc[1].toFloat()
                        val rawLeft = rx - dragGrabOffsetX
                        val rawTop = ry - dragGrabOffsetY
                        val clockW = clockFrameRect.width()
                        val clockH = clockFrameRect.height()
                        val screenCenterX = currentScreenW * 0.5f
                        val targetCenterX = rawLeft + clockW * 0.5f
                        val snappedLeft = if (abs(targetCenterX - screenCenterX) <= centerSnapPx) {
                            if (!wasCenteredDuringDrag) {
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                wasCenteredDuringDrag = true
                            }
                            screenCenterX - clockW * 0.5f
                        } else {
                            wasCenteredDuringDrag = false
                            rawLeft
                        }
                        val safeLeftScreen = safeAreaRect.left + ox
                        val safeRightScreen = safeAreaRect.right + ox
                        val safeTopScreen = safeAreaRect.top + oy
                        val safeBottomScreen = safeAreaRect.bottom + oy
                        val maxLeft = safeRightScreen - clockW
                        val clampedLeft = if (maxLeft >= safeLeftScreen) {
                            snappedLeft.coerceIn(safeLeftScreen, maxLeft)
                        } else {
                            (safeLeftScreen + safeRightScreen - clockW) * 0.5f
                        }
                        val minTopScreen = safeTopScreen + extraAboveClock
                        val maxTopScreen = maxOf(minTopScreen, safeBottomScreen - clockH - extraBelowClock)
                        val clampedTop = rawTop.coerceIn(minTopScreen, maxTopScreen)
                        onDragTo(clampedLeft, clampedTop)
                        return true
                    }
                    InteractionMode.NONE -> return true
                }
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL,
            -> {
                val prev = interactionMode
                val movedDuringDrag = dragActivated
                dragActivated = false
                if (prev != InteractionMode.NONE) {
                    interactionMode = InteractionMode.NONE
                    activeResizeCorner = ResizeCorner.NONE
                    animateChrome(mode = interactionMode)
                    if (prev == InteractionMode.RESIZE) {
                        onResizeEnd()
                    } else if (movedDuringDrag) {
                        onDragEnd()
                    }
                    invalidate()
                }
                return true
            }
        }
        return true
    }

    private fun animateChrome(mode: InteractionMode) {
        if (isProcessingDepth) return
        val active = mode != InteractionMode.NONE
        val topAlpha = if (active) 0.22f else 1f
        cancelButton.animate().alpha(topAlpha).setDuration(140L).start()
        if (hasUnsavedChanges) {
            doneButton.animate().alpha(topAlpha).setDuration(140L).start()
        }
        bottomActionContainer.animate().alpha(if (active) 0f else 1f).setDuration(140L).start()
        when {
            mode == InteractionMode.RESIZE -> {
                hintLabel.animate().cancel()
                hintLabel.alpha = 1f
                hintLabel.visibility = View.VISIBLE
            }
            mode == InteractionMode.DRAG -> {
                hintLabel.animate().alpha(0f).setDuration(140L).start()
            }
            transientStatusMessage != null -> {
                hintLabel.animate().alpha(1f).setDuration(140L).start()
            }
            else -> {
                hintLabel.animate().cancel()
                hintLabel.text = ""
                hintLabel.visibility = View.GONE
            }
        }
    }

    private fun dp(value: Float): Int = (value * density).roundToInt()
}

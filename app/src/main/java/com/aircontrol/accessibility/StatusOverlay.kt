package com.aircontrol.accessibility

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.aircontrol.R
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.Pose
import timber.log.Timber

/**
 * Always-on floating status pill that shows armed/disarmed state.
 *
 * Features:
 * - Tiny floating pill showing armed (green) / disarmed (gray) state
 * - Draggable to reposition
 * - Position persisted in SharedPreferences
 * - Uses TYPE_ACCESSIBILITY_OVERLAY (no SYSTEM_ALERT_WINDOW needed)
 */
class StatusOverlay(
    private val context: Context,
) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs: SharedPreferences = context.getSharedPreferences(
        PREFS_NAME, Context.MODE_PRIVATE,
    )

    private var statusView: View? = null
    private var labelView: TextView? = null

    // Issue 10: an optional one-line hint shown under the state dot on MEANINGFUL
    // block-reason changes (never per frame). Auto-clears after a short timeout;
    // a generation token stops an old timer from erasing a newer reason.
    private var hintView: TextView? = null
    private var hintGeneration = 0L
    private var hintAutoHideRunnable: Runnable? = null
    private val hintAutoHideMs = 2_400L

    private var isAdded = false
    private var reducedMotion = false
    private var snapAnimator: android.animation.ValueAnimator? = null

    /** Optional tap callback (e.g., toggle pause/resume). */
    var onTap: (() -> Unit)? = null
    /** Optional long-press callback (e.g., open AirControl). */
    var onLongPress: (() -> Unit)? = null

    private var posX: Int = try { prefs.getInt(KEY_POS_X, defaultPosX()) } catch (_: Exception) { defaultPosX() }
    private var posY: Int = try { prefs.getInt(KEY_POS_Y, defaultPosY()) } catch (_: Exception) { defaultPosY() }
    private var hasNormalizedPos: Boolean = runCatching { prefs.contains(KEY_POS_X_FRAC) && prefs.contains(KEY_POS_Y_FRAC) }.getOrDefault(false)
    private var posXFrac: Float = runCatching { prefs.getFloat(KEY_POS_X_FRAC, 0f) }.getOrDefault(0f)
    private var posYFrac: Float = runCatching { prefs.getFloat(KEY_POS_Y_FRAC, 0f) }.getOrDefault(0f)
    private var anchoredRightEdge: Boolean = runCatching { prefs.getBoolean(KEY_ANCHORED_RIGHT, false) }.getOrDefault(false)
    private var longPressRunnable: Runnable? = null
    private var longPressFired = false
    private var isPaused = false
    private var isGazeTracking = false

    fun setReducedMotion(reduced: Boolean) {
        reducedMotion = reduced
        if (reduced) {
            snapAnimator?.cancel()
            snapAnimator = null
        }
    }

    private fun defaultPosX(): Int = dpToPx(DEFAULT_POS_X_DP)
    private fun defaultPosY(): Int = dpToPx(DEFAULT_POS_Y_DP) + statusBarHeightPx()

    /**
     * Reads the framework status-bar inset so the default pill position lands below
     * the clock and the notch. `getIdentifier` on the android namespace is the only
     * pre-API-30 way to do this from a service (WindowInsets needs a window), so the
     * discouraged-API lint is suppressed with the reason recorded here; the fallback
     * covers the (rare) OEM that strips the resource.
     */
    @android.annotation.SuppressLint("DiscouragedApi")
    private fun statusBarHeightPx(): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else dpToPx(24)
    }

    // Drag state
    private var isDragging = false
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragViewStartX = 0
    private var dragViewStartY = 0

    // Touch slop from system (m-10)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    // Cached drawable (M-14)
    private val cachedDrawable = android.graphics.drawable.GradientDrawable()

    // Screen dimensions for bounds clamping (C-06 Fix: make dynamic for foldables/rotation)
    // Previously cached at construction time, which broke on foldable devices or
    // when display scaling changed. Now refreshed on each layout pass.
    private val screenWidth: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.width()
        } else {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels
        }
    private val screenHeight: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.height()
        } else {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.heightPixels
        }

    // Current state & pose
    private var currentState = GestureEngineState.DISARMED
    private var currentPose = Pose.NONE

    /**
     * Updates the displayed state.
     */
    fun updateState(state: GestureEngineState) {
        if (currentState == state && isAdded) return
        currentState = state
        if (!isAdded) addView()
        if (!isAdded) return
        updateAppearance()
    }

    /**
     * Reflects CameraService pause state so users see PAUSED instead of STANDBY.
     */
    fun updatePaused(paused: Boolean) {
        if (isPaused == paused && isAdded) return
        isPaused = paused
        if (!isAdded) addView()
        if (!isAdded) return
        updateAppearance()
    }

    /**
     * Reflects live eye-gaze tracking state so eye-only sessions show active status
     * instead of staying stuck on STANDBY while the hand engine is disarmed.
     */
    fun updateGazeTracking(tracking: Boolean) {
        if (isGazeTracking == tracking) return
        isGazeTracking = tracking
        if (isAdded) updateAppearance()
    }

    /**
     * Updates the live recognized hand pose in the tactical HUD pill.
     */
    fun updatePose(pose: Pose) {
        if (currentPose == pose) return
        currentPose = pose
        if (isAdded) updateAppearance()
    }

    /**
     * Briefly flashes a localized dispatched action name in the HUD sub-pill.
     */
    fun flashAction(actionLabel: String) {
        showHint(context.getString(R.string.status_pill_action_flash, actionLabel))
    }

    /**
     * Issue 10: shows a short block-reason hint under the pill (auto-clears
     * after [hintAutoHideMs]). Callers invoke this ONLY on meaningful reason
     * changes (see BlockReasonHub) — never per frame. An older pending auto-hide
     * cannot erase a newer reason because each call bumps a generation token.
     */
    fun showHint(text: String) {
        if (!isAdded) addView()
        if (!isAdded) return
        val hint = hintView ?: return
        val generation = ++hintGeneration
        hint.text = text
        hint.visibility = View.VISIBLE
        hint.requestLayout()
        statusView?.contentDescription = "${labelView?.text?.toString().orEmpty()}. $text"

        hintAutoHideRunnable?.let { statusView?.removeCallbacks(it) }
        val runnable = Runnable {
            if (generation == hintGeneration) clearHint()
        }
        hintAutoHideRunnable = runnable
        statusView?.postDelayed(runnable, hintAutoHideMs)
    }

    /** Hides the reason hint immediately (and invalidates pending auto-hides). */
    fun clearHint() {
        hintGeneration++
        hintAutoHideRunnable?.let { statusView?.removeCallbacks(it) }
        hintAutoHideRunnable = null
        hintView?.visibility = View.GONE
        statusView?.contentDescription = labelView?.text
    }

    /**
     * Removes the overlay.
     */
    fun remove() {
        clearHint()
        snapAnimator?.cancel()
        snapAnimator = null
        longPressRunnable?.let { statusView?.removeCallbacks(it) }
        longPressRunnable = null
        try {
            statusView?.let { windowManager.removeViewImmediate(it) }
        } catch (_: Exception) {
            // View not attached
        }
        statusView = null
        labelView = null
        hintView = null
        isAdded = false
    }

    // ========== Private implementation ==========

    @android.annotation.SuppressLint("DiscouragedApi")
    private fun navBarHeightPx(): Int {
        val id = context.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else dpToPx(24)
    }

    private fun hintMaxWidthPx(): Int = (screenWidth * 0.72f).toInt().coerceAtLeast(dpToPx(160))

    private fun applyEdgeGravity(container: LinearLayout) {
        container.gravity = if (anchoredRightEdge) Gravity.END else Gravity.START
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addView() {
        if (isAdded) return

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (anchoredRightEdge) Gravity.END else Gravity.START
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            minimumHeight = dpToPx(48)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        labelView = TextView(context).apply {
            text = context.getString(R.string.status_pill_standby)
            textSize = 10.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(android.graphics.Color.WHITE)
            minimumHeight = dpToPx(32)
            gravity = Gravity.CENTER
            setPadding(
                dpToPx(12), dpToPx(6),
                dpToPx(12), dpToPx(6),
            )
        }
        container.addView(labelView)

        // Block-reason / action flash hint (hidden until [showHint] is called).
        hintView = TextView(context).apply {
            textSize = 9.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(android.graphics.Color.parseColor("#E2E8F0"))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = hintMaxWidthPx()
            visibility = View.GONE
            setPadding(dpToPx(10), dpToPx(3), dpToPx(10), dpToPx(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xE6090E1A.toInt())
                setStroke(dpToPx(1).coerceAtLeast(1), android.graphics.Color.parseColor("#3300E5FF"))
                cornerRadius = dpToPx(8).toFloat()
            }
        }
        container.addView(hintView)
        (hintView!!.layoutParams as LinearLayout.LayoutParams).topMargin = dpToPx(3)

        // Set up drag handling
        container.setOnTouchListener { _, event ->
            handleTouchEvent(event)
        }

        statusView = container

        val params = createLayoutParams()
        try {
            windowManager.addView(statusView, params)
            isAdded = true
            updateAppearance()
            container.post { if (isAdded && statusView === container) reposition() }
        } catch (e: Exception) {
            Timber.e("Failed to add status overlay: %s", e.message)
            statusView = null
            labelView = null
            hintView = null
            isAdded = false
        }
    }

    @SuppressLint("RtlHardcoded")
    private fun createLayoutParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            val minY = statusBarHeightPx()
            val maxY = (screenHeight - navBarHeightPx() - dpToPx(48)).coerceAtLeast(minY)
            if (hasNormalizedPos) {
                val estWidth = (labelView?.measuredWidth ?: 0).takeIf { it > 0 } ?: dpToPx(112)
                posX = if (anchoredRightEdge) {
                    (screenWidth - dpToPx(EDGE_SNAP_MARGIN_DP) - estWidth).coerceAtLeast(0)
                } else {
                    (posXFrac * screenWidth).toInt().coerceIn(0, screenWidth.coerceAtLeast(1))
                }
                posY = (posYFrac * screenHeight).toInt().coerceIn(minY, maxY)
            } else {
                posY = posY.coerceIn(minY, maxY)
            }
            x = posX
            y = posY
        }
    }

    private fun isDarkMode(): Boolean {
        val uiMode = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return uiMode != android.content.res.Configuration.UI_MODE_NIGHT_NO
    }

    private fun localizedPoseLabel(pose: Pose): String {
        val resId = when (pose) {
            Pose.OPEN_PALM -> R.string.pose_open_palm
            Pose.FIST -> R.string.pose_fist
            Pose.PINCH -> R.string.pose_pinch
            Pose.POINTING -> R.string.pose_pointing
            Pose.VICTORY -> R.string.pose_victory
            Pose.THUMB_UP -> R.string.pose_thumb_up
            Pose.THUMB_DOWN -> R.string.pose_thumb_down
            Pose.THREE_FINGERS -> R.string.pose_three_fingers
            Pose.FOUR_FINGERS -> R.string.pose_four_fingers
            Pose.NONE -> return ""
        }
        return context.getString(resId)
    }

    private fun updateAppearance() {
        val label = labelView ?: return

        val poseSuffix = if (!isPaused && currentPose != Pose.NONE && currentState != GestureEngineState.DISARMED) {
            " · ${localizedPoseLabel(currentPose)}"
        } else {
            ""
        }

        val dark = isDarkMode()
        val (statusText, strokeColor, textColor) = when {
            isPaused -> {
                Triple(
                    context.getString(R.string.status_pill_paused),
                    android.graphics.Color.parseColor("#F59E0B"),
                    if (dark) android.graphics.Color.parseColor("#FDE68A") else android.graphics.Color.parseColor("#92400E"),
                )
            }
            currentState == GestureEngineState.ARMED ||
                currentState == GestureEngineState.EXECUTING ||
                currentState == GestureEngineState.COOLDOWN -> {
                val activeAccent = if (currentPose != Pose.NONE) "#00E5FF" else "#22C55E"
                Triple(
                    "${context.getString(R.string.status_pill_armed)}$poseSuffix",
                    android.graphics.Color.parseColor(activeAccent),
                    if (dark) android.graphics.Color.parseColor("#F8FAFC") else android.graphics.Color.parseColor("#0F172A"),
                )
            }
            currentState == GestureEngineState.ARMING -> {
                Triple(
                    "${context.getString(R.string.status_pill_arming)}$poseSuffix",
                    android.graphics.Color.parseColor("#F59E0B"),
                    if (dark) android.graphics.Color.parseColor("#FDE68A") else android.graphics.Color.parseColor("#92400E"),
                )
            }
            isGazeTracking -> {
                Triple(
                    context.getString(R.string.status_pill_eye_active),
                    android.graphics.Color.parseColor("#00E5FF"),
                    if (dark) android.graphics.Color.parseColor("#F8FAFC") else android.graphics.Color.parseColor("#0F172A"),
                )
            }
            else -> {
                Triple(
                    context.getString(R.string.status_pill_standby),
                    if (dark) android.graphics.Color.parseColor("#475569") else android.graphics.Color.parseColor("#94A3B8"),
                    if (dark) android.graphics.Color.parseColor("#94A3B8") else android.graphics.Color.parseColor("#334155"),
                )
            }
        }

        label.text = statusText
        label.setTextColor(textColor)
        val visibleHint = hintView?.takeIf { it.visibility == View.VISIBLE }?.text
        statusView?.contentDescription = if (!visibleHint.isNullOrBlank()) "$statusText. $visibleHint" else statusText

        val bgColor = if (dark) 0xE60B1324.toInt() else 0xF0F8FAFC.toInt()
        cachedDrawable.setColor(bgColor)
        cachedDrawable.setStroke((1.5f * context.resources.displayMetrics.density).toInt().coerceAtLeast(1), strokeColor)
        cachedDrawable.cornerRadius = dpToPx(14).toFloat()
        label.background = cachedDrawable

        hintView?.let { hint ->
            hint.maxWidth = hintMaxWidthPx()
            hint.setTextColor(if (dark) android.graphics.Color.parseColor("#E2E8F0") else android.graphics.Color.parseColor("#1E293B"))
            (hint.background as? android.graphics.drawable.GradientDrawable)?.apply {
                setColor(if (dark) 0xE6090E1A.toInt() else 0xF2FFFFFF.toInt())
                setStroke(
                    dpToPx(1).coerceAtLeast(1),
                    if (dark) android.graphics.Color.parseColor("#3300E5FF") else android.graphics.Color.parseColor("#440284C7"),
                )
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun handleTouchEvent(event: MotionEvent): Boolean {
        val view = statusView ?: return false
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                snapAnimator?.cancel()
                snapAnimator = null
                isDragging = false
                longPressFired = false
                dragStartX = event.rawX
                dragStartY = event.rawY
                dragViewStartX = params.x
                dragViewStartY = params.y
                longPressRunnable?.let { view.removeCallbacks(it) }
                val lp = Runnable {
                    if (!isDragging && isAdded) {
                        longPressFired = true
                        onLongPress?.invoke()
                    }
                }
                longPressRunnable = lp
                view.postDelayed(lp, ViewConfiguration.getLongPressTimeout().toLong())
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - dragStartX
                val dy = event.rawY - dragStartY

                if (!isDragging && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) {
                    isDragging = true
                    longPressRunnable?.let { view.removeCallbacks(it) }
                    longPressRunnable = null
                }

                if (isDragging) {
                    val viewWidth = view.width
                    val viewHeight = view.height
                    val minY = statusBarHeightPx()
                    val maxY = (screenHeight - navBarHeightPx() - viewHeight).coerceAtLeast(minY)
                    params.x = (dragViewStartX + dx.toInt()).coerceIn(0, (screenWidth - viewWidth).coerceAtLeast(0))
                    params.y = (dragViewStartY + dy.toInt()).coerceIn(minY, maxY)
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                        // View not attached
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                longPressRunnable?.let { view.removeCallbacks(it) }
                longPressRunnable = null
                if (isDragging) {
                    val viewWidth = view.width
                    val sw = screenWidth
                    val maxX = (sw - viewWidth).coerceAtLeast(0)
                    val margin = dpToPx(EDGE_SNAP_MARGIN_DP).coerceAtMost(maxX)
                    val centerX = params.x + viewWidth / 2
                    val snapRight = centerX >= sw / 2
                    val targetX = if (snapRight) (maxX - margin).coerceAtLeast(margin) else margin
                    anchoredRightEdge = snapRight
                    (view as? LinearLayout)?.let { applyEdgeGravity(it) }
                    posY = params.y
                    if (reducedMotion || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        params.x = targetX
                        posX = targetX
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) { }
                        persistPosition()
                    } else {
                        snapToEdge(view, params, params.x, targetX)
                    }
                } else if (event.actionMasked == MotionEvent.ACTION_UP && !longPressFired) {
                    onTap?.invoke()
                }
                isDragging = false
                longPressFired = false
                return true
            }
        }
        return false
    }

    private fun snapToEdge(view: View, params: WindowManager.LayoutParams, fromX: Int, toX: Int) {
        snapAnimator?.cancel()
        var canceled = false
        snapAnimator = android.animation.ValueAnimator.ofInt(fromX, toX).apply {
            duration = 180L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { anim ->
                if (!isAdded || statusView !== view) return@addUpdateListener
                params.x = anim.animatedValue as Int
                posX = params.x
                try {
                    windowManager.updateViewLayout(view, params)
                } catch (_: Exception) { }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    canceled = true
                }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!canceled && isAdded && statusView === view) {
                        posX = toX
                        persistPosition()
                    }
                }
            })
        }.also { it.start() }
    }

    private fun persistPosition() {
        val sw = screenWidth.coerceAtLeast(1)
        val sh = screenHeight.coerceAtLeast(1)
        posXFrac = (posX.toFloat() / sw).coerceIn(0f, 1f)
        posYFrac = (posY.toFloat() / sh).coerceIn(0f, 1f)
        hasNormalizedPos = true
        prefs.edit()
            .putInt(KEY_POS_X, posX)
            .putInt(KEY_POS_Y, posY)
            .putFloat(KEY_POS_X_FRAC, posXFrac)
            .putFloat(KEY_POS_Y_FRAC, posYFrac)
            .putBoolean(KEY_ANCHORED_RIGHT, anchoredRightEdge)
            .apply()
    }

    /**
     * Repositions the overlay after a configuration change (e.g. rotation or multi-window resize).
     * Uses normalized fractions + edge anchor so the pill stays pinned to the same screen edge.
     */
    fun reposition() {
        val view = statusView ?: return
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        (view as? LinearLayout)?.let { applyEdgeGravity(it) }
        val viewWidth = view.width
        val viewHeight = view.height
        val sw = screenWidth
        val sh = screenHeight
        val maxX = (sw - viewWidth).coerceAtLeast(0)
        val margin = dpToPx(EDGE_SNAP_MARGIN_DP).coerceAtMost(maxX)
        val minY = statusBarHeightPx()
        val maxY = (sh - navBarHeightPx() - viewHeight).coerceAtLeast(minY)
        val targetX = when {
            hasNormalizedPos && anchoredRightEdge -> (maxX - margin).coerceAtLeast(margin)
            hasNormalizedPos -> margin
            else -> posX
        }
        val targetY = if (hasNormalizedPos) (posYFrac * sh).toInt() else posY
        params.x = targetX.coerceIn(0, maxX)
        params.y = targetY.coerceIn(minY, maxY)
        posX = params.x
        posY = params.y
        updateAppearance()
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) { /* not attached */ }
    }

    /**
     * Resets the overlay position to the default location.
     */
    fun resetToDefaultPosition() {
        anchoredRightEdge = false
        posX = defaultPosX()
        posY = defaultPosY()
        val params = statusView?.layoutParams as? WindowManager.LayoutParams
        if (params != null) {
            params.x = posX
            params.y = posY
            try {
                windowManager.updateViewLayout(statusView, params)
            } catch (_: Exception) {
                // View not attached
            }
        }
        persistPosition()
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * context.resources.displayMetrics.density).toInt()
    }

    companion object {
        private const val PREFS_NAME = "aircontrol_status_overlay"
        private const val KEY_POS_X = "overlay_pos_x"
        private const val KEY_POS_Y = "overlay_pos_y"
        private const val KEY_POS_X_FRAC = "overlay_pos_x_frac"
        private const val KEY_POS_Y_FRAC = "overlay_pos_y_frac"
        private const val KEY_ANCHORED_RIGHT = "overlay_anchored_right"
        private const val EDGE_SNAP_MARGIN_DP = 10
        // Top-left, just under the status bar: out of the way of the thumb and of
        // the navigation gestures on both phones and tablets.
        private const val DEFAULT_POS_X_DP = 12
        private const val DEFAULT_POS_Y_DP = 8
        // TOUCH_SLOP moved to instance field (m-10) — uses ViewConfiguration.get(context).scaledTouchSlop

        /**
         * UI text for a [BlockReason] (Issue 10). Returns null for "no reason".
         * Display strings live in string resources — the enum only carries a
         * stable id and the hub logic.
         */
        fun hintText(context: Context, reason: BlockReason): String? = when (reason) {
            BlockReason.WAITING_FOR_HAND -> context.getString(R.string.block_reason_waiting_for_hand)
            BlockReason.HAND_NOT_CONFIDENT -> context.getString(R.string.block_reason_hand_not_confident)
            BlockReason.EYE_NOT_STABLE -> context.getString(R.string.block_reason_eye_not_stable)
            BlockReason.FACE_LOST -> context.getString(R.string.block_reason_face_lost)
            BlockReason.BLINK_TOO_SHORT -> context.getString(R.string.block_reason_blink_too_short)
            BlockReason.BLINK_TOO_LONG -> context.getString(R.string.block_reason_blink_too_long)
            BlockReason.BLINK_DURING_MOVEMENT -> context.getString(R.string.block_reason_blink_during_movement)
            BlockReason.WAITING_FOR_GAZE_TO_SETTLE -> context.getString(R.string.block_reason_waiting_for_gaze_to_settle)
            BlockReason.CURSOR_NOT_ARMED -> context.getString(R.string.block_reason_cursor_not_armed)
            BlockReason.GESTURE_COOLDOWN -> context.getString(R.string.block_reason_gesture_cooldown)
            BlockReason.DRAG_THRESHOLD_NOT_REACHED -> context.getString(R.string.block_reason_drag_threshold_not_reached)
            BlockReason.SUPPRESSED_DURING_CALIBRATION -> context.getString(R.string.block_reason_suppressed_calibration)
            BlockReason.ANOTHER_MODALITY_ACTED -> context.getString(R.string.block_reason_another_modality_acted)
            BlockReason.ACTION_UNSUPPORTED -> context.getString(R.string.block_reason_action_unsupported)
            BlockReason.ACCESSIBILITY_SERVICE_UNAVAILABLE -> context.getString(R.string.block_reason_service_unavailable)
            BlockReason.PINCH_MOVED_TOO_FAST -> context.getString(R.string.block_reason_pinch_moved_too_fast)
            BlockReason.PROTECTED_SCREEN_BLOCKED -> context.getString(R.string.block_reason_protected_screen_blocked)
            BlockReason.DWELL_CONTENT_CHANGED -> context.getString(R.string.block_reason_dwell_content_changed)
        }
    }
}

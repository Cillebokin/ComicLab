package com.example.comiclab.ui.privacy

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.example.comiclab.R

internal class PatternLockView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3 * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }
    private val accent = ContextCompat.getColor(context, R.color.comiclab_accent)
    private val idleColor = ContextCompat.getColor(context, R.color.comiclab_icon)
    private val errorColor = ContextCompat.getColor(context, R.color.comiclab_danger)
    private val selected = ArrayList<Int>(9)
    private var tracking = false
    private var error = false
    private var lastX = 0f
    private var lastY = 0f
    private val reset = Runnable { clearPattern() }
    private var pendingHapticTicks = 0
    private var nextHapticUptime = 0L
    private var completeAfterHaptics = false
    private var hapticsInterrupted = false
    private var hapticsFinishedAction: ((Boolean) -> Unit)? = null
    private val playHapticTick = object : Runnable {
        override fun run() {
            if (!isShown || windowVisibility != VISIBLE) {
                interruptHaptics()
                return
            }
            pendingHapticTicks--
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            nextHapticUptime = SystemClock.uptimeMillis() + HAPTIC_INTERVAL_MS
            if (pendingHapticTicks > 0) {
                postDelayed(this, HAPTIC_INTERVAL_MS)
            } else if (completeAfterHaptics) {
                completePattern()
            } else {
                notifyHapticsFinished()
            }
        }
    }
    var completeOnRelease = false
    var onPatternComplete: (List<Int>) -> Unit = {}
    var onPatternTooShort: () -> Unit = {}

    init {
        isSaveEnabled = false
        isClickable = true
        contentDescription = context.getString(R.string.privacy_draw_pattern)
    }

    private val spacing: Float get() = minOf(width, height) / 3f
    private fun x(node: Int) = width / 2f + (node % 3 - 1) * spacing
    private fun y(node: Int) = height / 2f + (node / 3 - 1) * spacing

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val activeColor = if (error) errorColor else accent
        paint.color = activeColor
        for (index in 1 until selected.size) {
            val start = selected[index - 1]
            val end = selected[index]
            canvas.drawLine(x(start), y(start), x(end), y(end), paint)
        }
        if (tracking && selected.isNotEmpty()) {
            val end = selected.last()
            canvas.drawLine(x(end), y(end), lastX, lastY, paint)
        }
        for (node in 0..8) {
            val active = node in selected
            paint.color = if (active) activeColor else idleColor
            canvas.drawCircle(x(node), y(node), spacing * if (active) .105f else .065f, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || spacing <= 0f) return false
        if (completeAfterHaptics && event.actionMasked != MotionEvent.ACTION_CANCEL) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                clearPattern()
                tracking = true
                parent?.requestDisallowInterceptTouchEvent(true)
                lastX = event.x
                lastY = event.y
                sample(event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> if (tracking) {
                for (index in 0 until event.historySize) {
                    sample(event.getHistoricalX(index), event.getHistoricalY(index))
                }
                sample(event.x, event.y)
            }
            MotionEvent.ACTION_UP -> if (tracking) {
                sample(event.x, event.y)
                tracking = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                if (selected.size >= 4) {
                    // Completion can replace the dialog, so let its remaining ticks play first.
                    if (pendingHapticTicks > 0 && !completeOnRelease) {
                        completeAfterHaptics = true
                    } else {
                        completePattern()
                    }
                } else {
                    showErrorState()
                    onPatternTooShort()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> clearPattern()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun sample(nextX: Float, nextY: Float) {
        val dx = nextX - lastX
        val dy = nextY - lastY
        val lengthSquared = dx * dx + dy * dy
        val radius = spacing * .24f
        val hits = (0..8).mapNotNull { node ->
            if (node in selected) return@mapNotNull null
            val ox = x(node) - lastX
            val oy = y(node) - lastY
            val time = if (lengthSquared == 0f) 0f else ((ox * dx + oy * dy) / lengthSquared).coerceIn(0f, 1f)
            val rx = ox - time * dx
            val ry = oy - time * dy
            if (rx * rx + ry * ry <= radius * radius) node to time else null
        }
        hits.sortedBy { it.second }.forEach { (node, _) ->
            selected.add(node)
            enqueueHapticTick()
        }
        lastX = nextX
        lastY = nextY
        invalidate()
    }

    private fun enqueueHapticTick() {
        if (pendingHapticTicks == 0 && (!isShown || windowVisibility != VISIBLE)) return
        pendingHapticTicks++
        if (pendingHapticTicks > 1) return
        val delay = nextHapticUptime - SystemClock.uptimeMillis()
        if (delay > 0) postDelayed(playHapticTick, delay) else playHapticTick.run()
    }

    private fun completePattern() {
        completeAfterHaptics = false
        performClick()
        onPatternComplete(selected.toList())
    }

    fun afterHaptics(action: (completed: Boolean) -> Unit) {
        if (pendingHapticTicks == 0) action(!hapticsInterrupted) else hapticsFinishedAction = action
    }

    private fun notifyHapticsFinished() {
        val action = hapticsFinishedAction
        hapticsFinishedAction = null
        action?.invoke(!hapticsInterrupted)
    }

    private fun interruptHaptics() {
        if (completeAfterHaptics) {
            clearPattern()
        } else {
            removeCallbacks(playHapticTick)
            pendingHapticTicks = 0
            hapticsInterrupted = true
            notifyHapticsFinished()
        }
    }

    fun showErrorState() {
        error = true
        invalidate()
        removeCallbacks(reset)
        postDelayed(reset, 450)
    }

    fun clearPattern() {
        removeCallbacks(reset)
        removeCallbacks(playHapticTick)
        pendingHapticTicks = 0
        completeAfterHaptics = false
        hapticsInterrupted = false
        hapticsFinishedAction = null
        selected.clear()
        error = false
        if (tracking) parent?.requestDisallowInterceptTouchEvent(false)
        tracking = false
        invalidate()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE && pendingHapticTicks > 0) interruptHaptics()
    }

    override fun onDetachedFromWindow() {
        clearPattern()
        super.onDetachedFromWindow()
    }

    private companion object {
        // Leave room for short ticks when one motion event adds multiple nodes.
        const val HAPTIC_INTERVAL_MS = 35L
    }
}

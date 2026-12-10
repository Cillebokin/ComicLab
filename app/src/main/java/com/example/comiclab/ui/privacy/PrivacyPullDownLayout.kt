package com.example.comiclab.ui.privacy

import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.animation.doOnEnd
import com.example.comiclab.R
import kotlin.math.abs

internal class PrivacyPullDownLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    var canTriggerPullDown: () -> Boolean = { false }
    var onPullDownTriggered: () -> Unit = {}
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val triggerDistance = 300 * resources.displayMetrics.density
    private val hintStartOffset = 200 * resources.displayMetrics.density * DRAG_DAMPING
    private lateinit var hint: TextView
    private lateinit var list: View
    private var startX = 0f
    private var startY = 0f
    private var eligible = false
    private var pulling = false
    private var rebound: ValueAnimator? = null

    override fun onFinishInflate() {
        super.onFinishInflate()
        hint = findViewById(R.id.tvPrivacyPullHint)
        list = findViewById(R.id.listFiles)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPull()
                startX = event.x
                startY = event.y
                eligible = canPull()
            }
            MotionEvent.ACTION_MOVE -> return startPullIfVertical(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancelPull()
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!eligible) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (pulling) {
                    val dy = event.y - startY
                    showPull(if (dy > abs(event.x - startX)) dy else 0f)
                } else {
                    startPullIfVertical(event)
                }
            }
            MotionEvent.ACTION_UP -> {
                val dy = event.y - startY
                val trigger = pulling && dy >= triggerDistance && dy > abs(event.x - startX) && canPull()
                releasePull()
                if (trigger) onPullDownTriggered()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancelPull()
        }
        return true
    }

    private fun canPull(): Boolean = list.isShown && !list.canScrollVertically(-1) && canTriggerPullDown()

    private fun startPullIfVertical(event: MotionEvent): Boolean {
        if (!eligible) return false
        val dx = abs(event.x - startX)
        val dy = event.y - startY
        if (dy < -slop || (dx > slop && dx >= dy) || !canPull()) {
            cancelPull()
            return false
        }
        pulling = dy > slop && dy > dx
        if (pulling) showPull(dy)
        return pulling
    }

    private fun showPull(distance: Float) {
        setPullOffset((distance * DRAG_DAMPING).coerceIn(0f, triggerDistance))
    }

    private fun setPullOffset(offset: Float) {
        list.translationY = offset
        val revealDistance = (offset - hintStartOffset).coerceAtLeast(0f)
        hint.translationY = (revealDistance - hint.height + hint.paddingBottom).coerceAtMost(0f)
        hint.visibility = if (offset >= hintStartOffset) VISIBLE else INVISIBLE
    }

    private fun releasePull() {
        eligible = false
        pulling = false
        if (list.translationY == 0f) return
        val animation = ValueAnimator.ofFloat(list.translationY, 0f).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { setPullOffset(it.animatedValue as Float) }
            doOnEnd { if (rebound === it) rebound = null }
        }
        rebound = animation
        animation.start()
    }

    fun cancelPull() {
        eligible = false
        pulling = false
        rebound?.cancel()
        rebound = null
        if (::hint.isInitialized) setPullOffset(0f)
    }

    override fun onDetachedFromWindow() {
        cancelPull()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val DRAG_DAMPING = 0.7f
    }
}

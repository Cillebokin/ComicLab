package com.example.comiclab.ui.reader.common

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.BatteryManager
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Binds and keeps the reader top toolbar clock (HH:mm) and battery indicator up to date
 * while the reader is active, unregistering listeners immediately on pause.
 */
class ReaderToolbarStatusController(
    private val context: Context,
    private val clockView: TextView,
    private val batteryContainer: View,
    batteryIconView: ImageView,
    private val batteryTextView: TextView,
    private val nowProvider: () -> Long = System::currentTimeMillis
) : AutoCloseable {

    private val batteryDrawable = ReaderBatteryDrawable(context)
    private var receiverRegistered = false
    private var closed = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            if (closed) return
            when (intent?.action) {
                Intent.ACTION_TIME_TICK,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED -> updateClock()

                Intent.ACTION_BATTERY_CHANGED -> applyBatteryIntent(intent)
            }
        }
    }

    init {
        batteryIconView.setImageDrawable(batteryDrawable)
        refresh()
    }

    fun start() {
        if (closed) return
        refresh()
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                statusReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
    }

    fun stop() {
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { context.unregisterReceiver(statusReceiver) }
    }

    fun refresh() {
        if (closed) return
        updateClock()
        val stickyBattery = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (stickyBattery != null) {
            applyBatteryIntent(stickyBattery)
        } else {
            applyBatteryFallback()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        stop()
    }

    private fun updateClock() {
        val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
        clockView.text = formatter.format(Date(nowProvider()))
    }

    private fun applyBatteryIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) {
            applyBatteryFallback()
            return
        }
        val percent = ((level * 100f) / scale).roundToInt().coerceIn(0, 100)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        renderBattery(percent, charging)
    }

    private fun applyBatteryFallback() {
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val capacity = manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (capacity in 0..100) {
            val status = manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)
                ?: BatteryManager.BATTERY_STATUS_UNKNOWN
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            renderBattery(capacity, charging)
        } else {
            batteryContainer.visibility = View.GONE
        }
    }

    private fun renderBattery(percent: Int, charging: Boolean) {
        batteryContainer.visibility = View.VISIBLE
        batteryDrawable.update(percent, charging)
        val label = "$percent%"
        batteryTextView.text = label
        batteryContainer.contentDescription = label
        batteryTextView.setTextColor(batteryAccentColor(percent, charging, forText = true))
    }

    internal companion object {
        const val LOW_BATTERY_THRESHOLD = 20
        val COLOR_TEXT_NORMAL: Int = Color.parseColor("#CCFFFFFF")
        val COLOR_OUTLINE_NORMAL: Int = Color.parseColor("#B8FFFFFF")
        val COLOR_FILL_NORMAL: Int = Color.parseColor("#E6FFFFFF")
        val COLOR_CHARGING: Int = Color.parseColor("#4ADE80")
        val COLOR_CHARGING_OUTLINE: Int = Color.parseColor("#CC4ADE80")
        val COLOR_LOW_BATTERY: Int = Color.parseColor("#F87171")
        val COLOR_LOW_BATTERY_OUTLINE: Int = Color.parseColor("#CCF87171")

        fun batteryAccentColor(percent: Int, charging: Boolean, forText: Boolean): Int = when {
            charging -> COLOR_CHARGING
            percent <= LOW_BATTERY_THRESHOLD -> COLOR_LOW_BATTERY
            forText -> COLOR_TEXT_NORMAL
            else -> COLOR_FILL_NORMAL
        }
    }
}

internal class ReaderBatteryDrawable(context: Context) : Drawable() {

    private val density = context.resources.displayMetrics.density
    private val strokeWidthPx = 1.25f * density
    private val cornerRadiusPx = 2.4f * density
    private val fillCornerRadiusPx = 1.1f * density
    private val innerInsetPx = 1.35f * density
    private val capGapPx = 0.9f * density
    private val capWidthPx = 1.6f * density
    private val capHeightRatio = 0.42f

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
        color = ReaderToolbarStatusController.COLOR_OUTLINE_NORMAL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ReaderToolbarStatusController.COLOR_FILL_NORMAL
    }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ReaderToolbarStatusController.COLOR_OUTLINE_NORMAL
    }

    private val bodyRect = RectF()
    private val fillRect = RectF()
    private val capRect = RectF()

    var batteryPercent: Int = 100
        private set
    var isCharging: Boolean = false
        private set

    fun update(percent: Int, charging: Boolean) {
        val clamped = percent.coerceIn(0, 100)
        if (clamped == batteryPercent && charging == isCharging) return
        batteryPercent = clamped
        isCharging = charging
        val outlineColor = when {
            charging -> ReaderToolbarStatusController.COLOR_CHARGING_OUTLINE
            clamped <= ReaderToolbarStatusController.LOW_BATTERY_THRESHOLD ->
                ReaderToolbarStatusController.COLOR_LOW_BATTERY_OUTLINE
            else -> ReaderToolbarStatusController.COLOR_OUTLINE_NORMAL
        }
        outlinePaint.color = outlineColor
        capPaint.color = outlineColor
        fillPaint.color = ReaderToolbarStatusController.batteryAccentColor(clamped, charging, forText = false)
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return

        val halfStroke = strokeWidthPx / 2f
        val bodyRight = (b.right - capWidthPx - capGapPx - halfStroke).coerceAtLeast(b.left + halfStroke)
        bodyRect.set(
            b.left + halfStroke,
            b.top + halfStroke,
            bodyRight,
            b.bottom - halfStroke
        )
        canvas.drawRoundRect(bodyRect, cornerRadiusPx, cornerRadiusPx, outlinePaint)

        val capHeight = (b.height() * capHeightRatio).coerceAtLeast(2f * density)
        val capTop = b.exactCenterY() - capHeight / 2f
        val capLeft = (b.right - capWidthPx).coerceAtLeast(bodyRect.right + halfStroke)
        capRect.set(capLeft, capTop, b.right.toFloat(), capTop + capHeight)
        canvas.drawRoundRect(capRect, capWidthPx / 2f, capWidthPx / 2f, capPaint)

        if (batteryPercent > 0) {
            val fillLeft = bodyRect.left + halfStroke + innerInsetPx
            val fillTop = bodyRect.top + halfStroke + innerInsetPx
            val fillMaxRight = bodyRect.right - halfStroke - innerInsetPx
            val fillBottom = bodyRect.bottom - halfStroke - innerInsetPx
            val maxWidth = fillMaxRight - fillLeft
            if (maxWidth > 0f && fillBottom > fillTop) {
                val filledWidth = (maxWidth * (batteryPercent / 100f))
                    .coerceAtLeast((1.4f * density).coerceAtMost(maxWidth))
                fillRect.set(fillLeft, fillTop, fillLeft + filledWidth, fillBottom)
                canvas.drawRoundRect(fillRect, fillCornerRadiusPx, fillCornerRadiusPx, fillPaint)
            }
        }
    }

    override fun getIntrinsicWidth(): Int = (20f * density).roundToInt()

    override fun getIntrinsicHeight(): Int = (11f * density).roundToInt()

    override fun setAlpha(alpha: Int) {
        outlinePaint.alpha = alpha
        fillPaint.alpha = alpha
        capPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        outlinePaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
        capPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

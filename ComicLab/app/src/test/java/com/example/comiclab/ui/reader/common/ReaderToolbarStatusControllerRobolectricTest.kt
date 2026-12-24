package com.example.comiclab.ui.reader.common

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.BatteryManager
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReaderToolbarStatusControllerRobolectricTest {

    @Test
    fun formatsClockAndUpdatesBatteryStatesAndStopsReceivingAfterStop() {
        val context: Context = RuntimeEnvironment.getApplication()
        val clockView = TextView(context)
        val batteryContainer = LinearLayout(context)
        val batteryIcon = ImageView(context)
        val batteryText = TextView(context)

        var nowMillis = calendarMillis(9, 5)
        val controller = ReaderToolbarStatusController(
            context = context,
            clockView = clockView,
            batteryContainer = batteryContainer,
            batteryIconView = batteryIcon,
            batteryTextView = batteryText,
            nowProvider = { nowMillis }
        )

        try {
            assertEquals("09:05", clockView.text.toString())
            val drawable = batteryIcon.drawable as ReaderBatteryDrawable

            controller.start()

            // Normal battery -> soft white text + 76% level.
            context.sendBroadcast(batteryIntent(level = 76, scale = 100, status = BatteryManager.BATTERY_STATUS_DISCHARGING))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, batteryContainer.visibility)
            assertEquals("76%", batteryText.text.toString())
            assertEquals(ReaderToolbarStatusController.COLOR_TEXT_NORMAL, batteryText.currentTextColor)
            assertEquals(76, drawable.batteryPercent)
            assertFalse(drawable.isCharging)

            // Low battery (<= 20%) -> coral red warning color.
            context.sendBroadcast(batteryIntent(level = 15, scale = 100, status = BatteryManager.BATTERY_STATUS_DISCHARGING))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("15%", batteryText.text.toString())
            assertEquals(ReaderToolbarStatusController.COLOR_LOW_BATTERY, batteryText.currentTextColor)
            assertEquals(15, drawable.batteryPercent)
            assertFalse(drawable.isCharging)

            // Charging (even at <= 20%) -> charging green.
            context.sendBroadcast(batteryIntent(level = 15, scale = 100, status = BatteryManager.BATTERY_STATUS_CHARGING))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("15%", batteryText.text.toString())
            assertEquals(ReaderToolbarStatusController.COLOR_CHARGING, batteryText.currentTextColor)
            assertTrue(drawable.isCharging)

            // Time tick updates clock to HH:mm.
            nowMillis = calendarMillis(21, 48)
            context.sendBroadcast(Intent(Intent.ACTION_TIME_TICK))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("21:48", clockView.text.toString())

            // Exercise Canvas rendering across edge levels without throwing.
            val bitmap = Bitmap.createBitmap(60, 33, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, 60, 33)
            for ((pct, chg) in listOf(0 to false, 1 to false, 18 to false, 64 to false, 100 to true)) {
                drawable.update(pct, chg)
                drawable.draw(canvas)
            }
            bitmap.recycle()

            // Stop unregisters receiver: subsequent broadcasts are ignored.
            controller.stop()
            nowMillis = calendarMillis(23, 59)
            context.sendBroadcast(Intent(Intent.ACTION_TIME_TICK))
            context.sendBroadcast(batteryIntent(level = 42, scale = 100, status = BatteryManager.BATTERY_STATUS_DISCHARGING))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("21:48", clockView.text.toString())
            assertEquals("15%", batteryText.text.toString())
        } finally {
            controller.close()
        }
    }

    private fun batteryIntent(level: Int, scale: Int, status: Int): Intent =
        Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, level)
            putExtra(BatteryManager.EXTRA_SCALE, scale)
            putExtra(BatteryManager.EXTRA_STATUS, status)
        }

    private fun calendarMillis(hour: Int, minute: Int): Long =
        Calendar.getInstance().apply {
            set(Calendar.YEAR, 2026)
            set(Calendar.MONTH, Calendar.DECEMBER)
            set(Calendar.DAY_OF_MONTH, 24)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
}

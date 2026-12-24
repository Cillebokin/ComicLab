package com.example.comiclab

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.BatteryManager
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.WindowInsetsControllerCompat
import com.example.comiclab.ui.privacy.ReaderSourcePrivacy
import com.example.comiclab.ui.reader.common.ReaderBatteryDrawable
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "notnight", shadows = [ShadowManageExternalStorage::class])
class MangaReaderSystemBarsRobolectricTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun readerKeepsSystemBarProtectionBlackInDayMode() {
        val application = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(
            MangaReaderActivity::class.java,
            Intent(application, MangaReaderActivity::class.java).apply {
                putExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH, "/missing/archive.zip")
            }
        ).setup()

        try {
            val activity = controller.get()
            val systemBars = WindowInsetsControllerCompat(activity.window, activity.window.decorView)

            assertEquals(Color.TRANSPARENT, activity.window.statusBarColor)
            assertEquals(Color.BLACK, (activity.window.decorView.background as ColorDrawable).color)
            assertFalse(activity.window.isStatusBarContrastEnforced)
            assertFalse(activity.window.isNavigationBarContrastEnforced)
            assertFalse(systemBars.isAppearanceLightStatusBars)
            assertFalse(systemBars.isAppearanceLightNavigationBars)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun readerAppliesAndClearsKeepScreenOnFlagAccordingToSetting() {
        val application = RuntimeEnvironment.getApplication()
        val storageRoot = temporaryFolder.newFolder("reader_keep_screen_on")
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        ShadowManageExternalStorage.allowed = true
        val archive = File(storageRoot, "sample.cbz").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x05, 0x06)) }
        val intent = Intent(application, MangaReaderActivity::class.java).apply {
            putExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH, archive.absolutePath)
        }
        assertTrue(ReaderSourcePrivacy.authorizeLaunch(application, intent, archive))

        AppSettings.setKeepScreenOnWhileReadingEnabled(application, false)
        val controller = Robolectric.buildActivity(MangaReaderActivity::class.java, intent).setup()

        try {
            val activity = controller.get()
            fun hasKeepScreenOn(): Boolean =
                (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0

            assertFalse(hasKeepScreenOn())

            AppSettings.setKeepScreenOnWhileReadingEnabled(application, true)
            controller.pause().resume()
            assertTrue(hasKeepScreenOn())

            AppSettings.setKeepScreenOnWhileReadingEnabled(application, false)
            controller.pause().resume()
            assertFalse(hasKeepScreenOn())

            val clockView = activity.findViewById<TextView>(R.id.tvReaderClock)
            val batteryContainer = activity.findViewById<View>(R.id.layoutReaderBattery)
            val batteryIcon = activity.findViewById<ImageView>(R.id.imgReaderBattery)
            val batteryText = activity.findViewById<TextView>(R.id.tvReaderBattery)
            assertTrue(Regex("^\\d{2}:\\d{2}$").matches(clockView.text.toString()))
            assertTrue(batteryIcon.drawable is ReaderBatteryDrawable)

            application.sendBroadcast(
                Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                    putExtra(BatteryManager.EXTRA_LEVEL, 88)
                    putExtra(BatteryManager.EXTRA_SCALE, 100)
                    putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
                }
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, batteryContainer.visibility)
            assertEquals("88%", batteryText.text.toString())
        } finally {
            AppSettings.setKeepScreenOnWhileReadingEnabled(application, false)
            controller.pause().stop().destroy()
        }
    }
}

package com.example.comiclab

import android.content.Context
import android.os.Looper
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ShadowManageExternalStorage::class])
class SettingsReaderStressPrivacyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun stressSelectsTheLargestOrdinaryComicEvenWhenPrivacyIsUnlocked() {
        val root = temporary.newFolder()
        val library = File(root, "library").apply { mkdir() }
        val hidden = File(library, "hidden").apply { mkdir() }
        val privateComic = File(hidden, "private-largest.cbz").apply { writeBytes(ByteArray(30)) }
        val ordinary = File(library, "ordinary-largest.cbz").apply { writeBytes(ByteArray(20)) }
        File(root, "ordinary-smaller.cbz").writeBytes(ByteArray(10))
        withSettings(root) { activity ->
            assertTrue(PrivacyStore.addPrivacyDirectory(activity, hidden))
            for (unlocked in listOf(false, true)) {
                if (unlocked) assertTrue(PrivacySessionManager.enterPrivacySpace(root.path, PrivacySessionManager.sessionEpoch))
                startScanAndWaitForWorker(activity)
                shadowOf(Looper.getMainLooper()).idle()

                val intent = checkNotNull(shadowOf(activity).nextStartedActivity)
                assertEquals(ordinary.canonicalPath, intent.getStringExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH))
                assertEquals(720, intent.getIntExtra(MangaReaderActivity.EXTRA_DEBUG_READER_STRESS_ITERATIONS, 0))
                val toast = ShadowToast.getTextOfLatestToast().toString()
                assertEquals(activity.getString(R.string.debug_stress_starting), toast)
                assertFalse(toast.contains(ordinary.name) || toast.contains(privateComic.name))
            }
        }
    }

    @Test fun stressDoesNotLaunchWhenAllComicsArePrivate() {
        val root = temporary.newFolder()
        val hidden = File(root, "hidden").apply { mkdir() }
        File(hidden, "private.cbz").writeBytes(ByteArray(20))
        withSettings(root) { activity ->
            assertTrue(PrivacyStore.addPrivacyDirectory(activity, hidden))
            startScanAndWaitForWorker(activity)
            shadowOf(Looper.getMainLooper()).idle()

            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(activity.getString(R.string.debug_stress_no_comic_found), ShadowToast.getTextOfLatestToast())
        }
    }

    @Test fun stressRechecksTheSelectedComicAfterAMarkIsAddedBeforeLaunch() {
        val root = temporary.newFolder()
        val folder = File(root, "to-be-hidden").apply { mkdir() }
        File(folder, "largest.cbz").writeBytes(ByteArray(20))
        File(root, "smaller.cbz").writeBytes(ByteArray(10))
        withSettings(root) { activity ->
            startScanAndWaitForWorker(activity)
            assertTrue(PrivacyStore.addPrivacyDirectory(activity, folder))
            shadowOf(Looper.getMainLooper()).idle()

            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(activity.getString(R.string.debug_stress_no_comic_found), ShadowToast.getTextOfLatestToast())
        }
    }

    private fun withSettings(root: File, test: (SettingsActivity) -> Unit) {
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        RuntimeEnvironment.getApplication().getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
            .putString("current_path", root.path).commit()
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        try {
            test(controller.get())
        } finally {
            controller.pause().stop().destroy()
            PrivacySessionManager.lock()
            PrivacySessionManager.consumePendingNormalRestorePath()
        }
    }

    private fun startScanAndWaitForWorker(activity: SettingsActivity) {
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "runReaderStressTest")
        val executor = ReflectionHelpers.getField<ExecutorService>(activity, "debugToolExecutor")
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }
}

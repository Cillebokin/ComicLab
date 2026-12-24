package com.example.comiclab

import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Insets
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.nas.NasDirectoryEntry
import com.example.comiclab.core.nas.NasShareArchiveDownloader
import com.example.comiclab.core.nas.NasShareProfile
import com.example.comiclab.core.nas.NasShareStore
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.ebook.EbookProgress
import com.example.comiclab.ui.browser.HomeContent
import com.example.comiclab.ui.browser.panels.SidePanelController
import com.example.comiclab.ui.browser.transfer.FileTransferMode
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    shadows = [
        ShadowManageExternalStorage::class,
        MainActivityNasCacheDialogTest.ShadowNasDialogDownloader::class,
        MainActivityNasCacheDialogTest.ShadowNasDialogDirectoryBrowser::class
    ]
)
class HomeNavigationRobolectricTest {

    private object DrainMarker : Runnable {
        override fun run() {}
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val app get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        AppSettings.setHomeEnabled(app, true)
        ShadowManageExternalStorage.allowed = true
        PrivacySessionManager.lock()
        PrivacySessionManager.consumePendingNormalRestorePath()
        ReadingHistoryStore.clear(app)
        FavoriteComicStore.clear(app)
        FavoritePathStore.clear(app)
        NasShareStore.setNasEnabled(app, false)
        MainActivityNasCacheDialogTest.NasDialogTestHooks.reset()
        PrivacyStore.privacyDirectories(app).forEach { PrivacyStore.removePrivacyDirectory(app, File(it)) }
    }

    private fun prepareRoot(): File {
        val root = temporaryFolder.newFolder("home_nav_${System.nanoTime()}")
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        app.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
            .putString("current_path", root.absolutePath)
            .putBoolean("storage_permission_prompted", true)
            .commit()
        return root
    }

    private fun installCountingHomeExecutor(activity: MainActivity): AtomicInteger {
        val count = AtomicInteger(0)
        val countingExecutor = object : ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue()
        ) {
            override fun submit(task: Runnable): Future<*> {
                if (task !== DrainMarker) {
                    count.incrementAndGet()
                }
                return super.submit(task)
            }
        }
        val old = ReflectionHelpers.getField<ExecutorService>(activity, "nasCacheExecutor")
        old.shutdownNow()
        ReflectionHelpers.setField(activity, "nasCacheExecutor", countingExecutor)
        val homeContent = ReflectionHelpers.getField<HomeContent>(activity, "homeContent")
        ReflectionHelpers.setField(homeContent, "snapshotExecutor", countingExecutor)
        return count
    }

    private fun awaitHomeSnapshot(activity: MainActivity) {
        val executor = ReflectionHelpers.getField<ExecutorService>(activity, "nasCacheExecutor")
        val homeContent = ReflectionHelpers.getField<HomeContent>(activity, "homeContent")
        var attempts = 0
        do {
            executor.submit(DrainMarker).get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            attempts++
        } while (ReflectionHelpers.getField<Any?>(homeContent, "runningSnapshot") != null && attempts < 10)
    }

    private fun createTinyCbzBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("001.jpg"))
            zip.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    @Test
    fun coldStartSnapshotSubmissionCountIsOneOnHomeAndZeroOnRedirectsOrNonHomeRestore() {
        val root = prepareRoot()
        val dirA = File(root, "series").apply { check(mkdir()) }
        val bookA = File(dirA, "book.cbz").apply { writeBytes(createTinyCbzBytes()) }

        // 1. Default cold start -> HOME -> 1 snapshot submitted.
        Robolectric.buildActivity(MainActivity::class.java).create().let { controller ->
            val activity = controller.get()
            val count = installCountingHomeExecutor(activity)
            controller.start().resume().visible()
            awaitHomeSnapshot(activity)
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
            val title = activity.findViewById<TextView>(R.id.tvBrowserTitle)
            assertEquals(1, title.maxLines)
            assertEquals(View.VISIBLE, title.visibility)
            assertFalse(title.typeface.isItalic)
            assertTrue(title.compoundDrawablesRelative.all { it == null })
            assertTrue(activity.findViewById<View>(R.id.layoutHeaderCard).background != null)
            assertNotNull(activity.findViewById<ImageView>(R.id.ivSourceHomeIcon).imageTintList)
            for (id in listOf(R.id.btnHomeRecentAll, R.id.btnHomeFavoritesAll, R.id.btnHomePathsAll)) {
                val action = activity.findViewById<TextView>(id)
                assertNotNull(action.compoundDrawablesRelative[2])
                val heading = (action.parent as ViewGroup).getChildAt(0) as TextView
                assertEquals(View.TEXT_ALIGNMENT_VIEW_START, heading.textAlignment)
                assertNotNull(heading.compoundDrawablesRelative[0])
            }
            assertEquals(1, count.get())
            controller.pause().stop().destroy()
        }

        // 2. Valid EXTRA_CENTER_TARGET_PATH -> LOCAL -> 0 Home snapshots.
        val centerIntent = Intent(app, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_CENTER_TARGET_PATH, bookA.absolutePath)
        Robolectric.buildActivity(MainActivity::class.java, centerIntent).create().let { controller ->
            val activity = controller.get()
            val count = installCountingHomeExecutor(activity)
            controller.start().resume().visible()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).isSelected)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tvBrowserTitle).visibility)
            assertEquals(0, count.get())
            controller.pause().stop().destroy()
        }

        // 3. Restored pendingFileTransfer -> LOCAL -> 0 Home snapshots.
        val transferBundle = Bundle().apply {
            putString("pending_file_transfer_path", bookA.absolutePath)
            putString("pending_file_transfer_mode", FileTransferMode.COPY.name)
            putBoolean("pending_file_transfer_is_directory", false)
        }
        Robolectric.buildActivity(MainActivity::class.java).create(transferBundle).let { controller ->
            val activity = controller.get()
            val count = installCountingHomeExecutor(activity)
            controller.start().resume().visible()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).isSelected)
            assertEquals(0, count.get())
            controller.pause().stop().destroy()
        }

        // 4. Pending PrivacySessionManager normal restore -> LOCAL -> 0 Home snapshots.
        PrivacySessionManager.enterPrivacySpace(dirA.absolutePath, PrivacySessionManager.sessionEpoch)
        PrivacySessionManager.lock()
        Robolectric.buildActivity(MainActivity::class.java).create().let { controller ->
            val activity = controller.get()
            val count = installCountingHomeExecutor(activity)
            controller.start().resume().visible()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).isSelected)
            assertEquals(0, count.get())
            controller.pause().stop().destroy()
        }

        // 5. Restored MainPage.NAS when NAS enabled -> NAS -> 0 Home snapshots.
        NasShareStore.setNasEnabled(app, true)
        val nasBundle = Bundle().apply { putString("selected_page", "NAS") }
        Robolectric.buildActivity(MainActivity::class.java).create(nasBundle).let { controller ->
            val activity = controller.get()
            val count = installCountingHomeExecutor(activity)
            controller.start().resume().visible()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<View>(R.id.btnSourceNas).isSelected)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tvBrowserTitle).visibility)
            assertEquals(0, count.get())
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [33, 36])
    fun smallFontsAllowColdStartWithAndWithoutHome() {
        prepareRoot()
        val original = RuntimeEnvironment.getFontScale()
        try {
            for ((scale, enabled) in listOf(0.85f to true, 0.875f to true, 0.6f to false)) {
                RuntimeEnvironment.setFontScale(scale)
                AppSettings.setHomeEnabled(app, enabled)
                Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                    val activity = controller.get()
                    assertTrue(activity.findViewById<View>(R.id.tvBrowserTitle).isShown)
                    assertEquals(enabled, activity.findViewById<View>(R.id.btnHomeHeroContinue) != null)
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(original)
        }
    }

    @Test
    fun disabledHomeSkipsInitializationAndFallsBackToLocalOnRestoreAndNasDisable() {
        prepareRoot()
        AppSettings.setHomeEnabled(app, false)
        NasShareStore.setNasEnabled(app, false)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).isSelected)
            assertNull(activity.findViewById<View>(R.id.homeContentRoot))
        }
        val saved = android.os.Bundle().apply { putString("selected_page", "HOME") }
        Robolectric.buildActivity(MainActivity::class.java).setup(saved).use { controller ->
            val activity = controller.get()
            val dock = activity.findViewById<View>(R.id.sourceSwitchDock)
            val files = activity.findViewById<ListView>(R.id.listFiles)
            val home = activity.findViewById<View>(R.id.btnSourceHome)
            val local = activity.findViewById<View>(R.id.btnSourceLocal)
            val nas = activity.findViewById<View>(R.id.btnSourceNas)
            assertTrue(local.isSelected)
            assertEquals(View.GONE, dock.visibility)
            assertEquals(0, files.paddingBottom)
            assertEquals(View.GONE, home.visibility)
            home.performClick()
            assertTrue(local.isSelected)
            assertNull(ReflectionHelpers.getField<Any?>(activity, "homeContent"))

            NasShareStore.setNasEnabled(app, true)
            controller.pause().resume()
            assertEquals(View.VISIBLE, dock.visibility)
            assertEquals(dock.layoutParams.height, files.paddingBottom)
            assertEquals(View.VISIBLE, nas.visibility)
            assertEquals(View.GONE, home.visibility)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(194, activity.findViewById<View>(R.id.sourceSwitchTrack).width)
            nas.performClick()
            assertTrue(nas.isSelected)
            NasShareStore.setNasEnabled(app, false)
            controller.pause().resume()
            assertTrue(local.isSelected)
            assertEquals(View.GONE, dock.visibility)
            assertEquals(0, files.paddingBottom)

            AppSettings.setHomeEnabled(app, true)
            controller.pause().resume()
            assertEquals(dock.layoutParams.height, files.paddingBottom)
            assertNull(dock.background)
            assertEquals(View.VISIBLE, home.visibility)
            assertTrue(local.isSelected)
            home.performClick()
            awaitHomeSnapshot(activity)
            assertTrue(home.isSelected)
            assertNotNull(dock.background)
            val homeRoot = activity.findViewById<View>(R.id.homeContentRoot)
            assertTrue(homeRoot.paddingBottom >= dock.layoutParams.height)
            assertEquals(
                androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID,
                (homeRoot.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams).bottomToBottom
            )
            AppSettings.setHomeEnabled(app, false)
            controller.pause().resume()
            assertTrue(local.isSelected)
            assertNull(dock.background)
            assertEquals(View.GONE, dock.visibility)
            assertEquals(0, files.paddingBottom)
            assertEquals(View.GONE, homeRoot.visibility)
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w390dp-h610dp-xxhdpi")
    fun homeDockBlocksTouchesOnCoveredFolderButKeepsTabsClickable() {
        val folder = File(prepareRoot(), "收藏路径").apply { check(mkdir()) }
        val book = File(folder, "book.txt").apply { writeText("one") }
        ReadingHistoryStore.record(app, book)
        ReadingHistoryStore.record(app, File(folder, "hero.txt").apply { writeText("two") })
        FavoriteComicStore.record(app, book)
        FavoritePathStore.record(app, folder)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val main = shadowOf(Looper.getMainLooper())
            val dock = activity.findViewById<View>(R.id.sourceSwitchDock)
            val track = activity.findViewById<View>(R.id.sourceSwitchTrack)
            val home = activity.findViewById<View>(R.id.btnSourceHome)
            val local = activity.findViewById<View>(R.id.btnSourceLocal)
            val scroll = activity.findViewById<ViewGroup>(R.id.homeContentRoot)
            fun dp(value: Int) = Math.round(value * activity.resources.displayMetrics.density)
            fun View.xy() = IntArray(2).also { getLocationInWindow(it) }
            fun tap(x: Int, y: Int) {
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, x.toFloat(), y.toFloat(), 0)
                    try {
                        activity.dispatchTouchEvent(event)
                    } finally {
                        event.recycle()
                    }
                }
                main.idleFor(300, TimeUnit.MILLISECONDS)
            }

            awaitHomeSnapshot(activity)
            activity.findViewById<View>(R.id.main).dispatchApplyWindowInsets(
                WindowInsets.Builder().setInsets(WindowInsets.Type.systemBars(), Insets.of(0, dp(24), 0, dp(24))).build()
            )
            main.idleFor(300, TimeUnit.MILLISECONDS)
            val card = activity.findViewById<RecyclerView>(R.id.listHomePaths).getChildAt(0)
            scroll.scrollTo(0, scroll.getChildAt(0).height)
            assertEquals(dp(12), dock.xy()[1] - card.xy()[1] - card.height)
            // 让可点击的目录卡片移到导航胶囊边缘和渐变底端后方。
            for ((x, y) in listOf(
                track.xy()[0] + dp(2) to track.xy()[1] + track.height / 2,
                dock.width / 2 to dock.xy()[1] + dock.height - dp(3)
            )) {
                scroll.scrollBy(0, card.xy()[1] + card.height / 2 - y)
                assertEquals(y, card.xy()[1] + card.height / 2)
                assertTrue(x in card.xy()[0] until card.xy()[0] + card.width)
                tap(x, y)
                assertTrue(home.isSelected)
            }
            tap(local.xy()[0] + local.width / 2, local.xy()[1] + local.height / 2)
            assertTrue(local.isSelected)
            assertFalse(dock.isClickable)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, dock.importantForAccessibility)
        }
    }

    @Test
    fun bottomSwitcherMeasuresTwoAndThreeTabsClampsNarrowAndAlignsThumbInLtrAndRtl() {
        prepareRoot()
        NasShareStore.setNasEnabled(app, true)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val dock = activity.findViewById<FrameLayout>(R.id.sourceSwitchDock)
            val track = activity.findViewById<FrameLayout>(R.id.sourceSwitchTrack)
            val thumb = activity.findViewById<View>(R.id.sourceSwitchThumb)
            val buttons = activity.findViewById<View>(R.id.sourceSwitchButtons)
            val btnNas = activity.findViewById<View>(R.id.btnSourceNas)
            val btnHome = activity.findViewById<View>(R.id.btnSourceHome)
            val btnLocal = activity.findViewById<View>(R.id.btnSourceLocal)
            val tvLocalLabel = activity.findViewById<TextView>(R.id.tvSourceLocalLabel)

            // Default Robolectric en locale shows "Local"; Chinese locale shows "本地".
            assertEquals("Local", tvLocalLabel.text.toString())
            assertEquals("Local", btnLocal.contentDescription.toString())
            val zhContext = activity.createConfigurationContext(
                android.content.res.Configuration(activity.resources.configuration).apply {
                    setLocale(java.util.Locale.CHINA)
                }
            )
            assertEquals("本地", zhContext.getString(R.string.source_local))

            fun layoutDock(widthPx: Int, layoutDirection: Int) {
                dock.layoutParams = dock.layoutParams.apply { width = widthPx }
                dock.layoutDirection = layoutDirection
                track.layoutDirection = layoutDirection
                buttons.layoutDirection = layoutDirection
                dock.requestLayout()
                shadowOf(Looper.getMainLooper()).idle()
                shadowOf(Looper.getMainLooper()).idle()
                shadowOf(Looper.getMainLooper()).idle()
            }

            // 3 visible tabs at wide width -> ideal 287dp, full 48dp touch height with 40dp inner thumb
            layoutDock(600, View.LAYOUT_DIRECTION_LTR)
            assertEquals(View.VISIBLE, btnNas.visibility)
            assertEquals(287, track.width)
            assertEquals(48, btnNas.height)
            assertEquals(48, btnHome.height)
            assertEquals(48, btnLocal.height)
            assertEquals(40, thumb.height)
            val titleRow = activity.findViewById<View>(R.id.linearLayoutTitle)
            assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, titleRow.layoutParams.height)
            assertTrue(titleRow.minimumHeight >= 28)
            assertEquals(btnHome.width, thumb.width)
            assertEquals(
                (buttons.left + btnHome.left - thumb.left).toFloat(),
                thumb.translationX,
                0.5f
            )

            // RTL alignment with 3 visible tabs
            layoutDock(600, View.LAYOUT_DIRECTION_RTL)
            assertEquals(
                (buttons.left + btnHome.left - thumb.left).toFloat(),
                thumb.translationX,
                0.5f
            )

            // Narrow dock clamps track width without overflowing available width
            layoutDock(220, View.LAYOUT_DIRECTION_LTR)
            val availableNarrow = 220 - dock.paddingStart - dock.paddingEnd
            assertTrue(
                "track.width=${track.width}, params=${track.layoutParams.width}, dock=${dock.width}, avail=$availableNarrow",
                track.width <= availableNarrow
            )
            assertEquals(btnHome.width, thumb.width)

            // Disable NAS -> 2 visible tabs (194dp ideal), btnSourceNas GONE, fallback HOME selected
            assertTrue(btnNas.performClick())
            NasShareStore.setNasEnabled(app, false)
            controller.pause().resume()
            layoutDock(600, View.LAYOUT_DIRECTION_LTR)
            assertEquals(View.GONE, btnNas.visibility)
            assertEquals(View.VISIBLE, dock.visibility)
            assertTrue(btnHome.isSelected)
            assertEquals(194, track.width)
            assertEquals(btnHome.width, thumb.width)
            assertEquals(
                (buttons.left + btnHome.left - thumb.left).toFloat(),
                thumb.translationX,
                0.5f
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun englishLocaleRetainsLocalLabelAndDescription() {
        prepareRoot()
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            assertEquals("Local", activity.findViewById<TextView>(R.id.tvSourceLocalLabel).text.toString())
            assertEquals("Continue", activity.findViewById<TextView>(R.id.btnHomeHeroContinue).text.toString())
            assertEquals("Continue reading", activity.getString(R.string.continue_reading))
            assertEquals("Local", activity.findViewById<View>(R.id.btnSourceLocal).contentDescription.toString())
        }
    }

    @Test
    fun scrimDisablesDockAccessibilityWhilePanelOpenAndBackDismissesPanelThenExitsHome() {
        val root = prepareRoot()
        val book = File(root, "fav.cbz").apply { writeBytes(createTinyCbzBytes()) }
        FavoriteComicStore.record(app, book)

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            awaitHomeSnapshot(activity)
            val dock = activity.findViewById<View>(R.id.sourceSwitchDock)
            val scrim = activity.findViewById<View>(R.id.readingHistoryScrim)

            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, dock.importantForAccessibility)
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isImportantForAccessibility)
            assertTrue(activity.findViewById<View>(R.id.btnHomeFavoritesAll).performClick())
            assertEquals(View.VISIBLE, scrim.visibility)
            assertEquals(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                dock.importantForAccessibility
            )

            // First Back closes the panel without finishing MainActivity.
            activity.onBackPressedDispatcher.onBackPressed()
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, scrim.visibility)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, dock.importantForAccessibility)
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).isImportantForAccessibility)
            assertFalse(activity.isFinishing)

            // Second Back on HOME root exits MainActivity.
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(activity.isFinishing)
        }
    }

    @Test
    fun dec015SingleFlightBlocksDoubleTapCancelsWithoutInterruptingAdjacentTasksAndRetries() {
        val root = prepareRoot()
        val heroBook = File(root, "hero.cbz").apply { writeBytes(createTinyCbzBytes()) }
        ReadingHistoryStore.record(app, heroBook)
        assertTrue(ReaderProgressStore.prepareSave(app, heroBook, 2, 0, totalCount = 5).commit())

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            awaitHomeSnapshot(activity)

            val executor = ReflectionHelpers.getField<ExecutorService>(activity, "nasCacheExecutor")
            val workerReady = CountDownLatch(1)
            val releaseWorker = CountDownLatch(1)
            val adjacentRan = AtomicBoolean(false)
            val adjacentInterrupted = AtomicBoolean(false)
            val workerInterruptedDuringOpen = AtomicBoolean(false)

            // 1. Block shared nasCacheExecutor while clicking hero card + continue button rapidly.
            executor.submit {
                workerReady.countDown()
                check(releaseWorker.await(10, TimeUnit.SECONDS))
                workerInterruptedDuringOpen.set(Thread.currentThread().isInterrupted)
            }
            assertTrue(workerReady.await(5, TimeUnit.SECONDS))

            val heroCard = activity.findViewById<View>(R.id.layoutHomeHeroContent)
            val heroButton = activity.findViewById<View>(R.id.btnHomeHeroContinue)
            assertTrue(heroCard.performClick())
            val firstOp = checkNotNull(ReflectionHelpers.getField<Any?>(activity, "activeHomeOpen"))
            assertTrue(heroButton.performClick())
            assertTrue(ReflectionHelpers.getField<Any?>(activity, "activeHomeOpen") === firstOp)

            // Schedule an adjacent task on the same shared executor, then switch away (cancel(false)).
            val adjacentFuture = executor.submit {
                adjacentInterrupted.set(Thread.currentThread().isInterrupted)
                adjacentRan.set(true)
            }
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            assertNull(ReflectionHelpers.getField<Any?>(activity, "activeHomeOpen"))
            val opCancelled = ReflectionHelpers.getField<AtomicBoolean>(firstOp, "cancelled").get()
            val opFuture = checkNotNull(ReflectionHelpers.getField<Future<*>>(firstOp, "future"))
            assertTrue(opCancelled)
            assertTrue(opFuture.isCancelled)

            releaseWorker.countDown()
            adjacentFuture.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(workerInterruptedDuringOpen.get())
            assertFalse(adjacentInterrupted.get())
            assertTrue(adjacentRan.get())
            assertNull(shadowOf(activity).nextStartedActivity)

            // 2. Return to HOME and retry; launch succeeds ONCE, holding lock until onPause.
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            awaitHomeSnapshot(activity)
            assertTrue(heroCard.performClick())
            awaitHomeSnapshot(activity)
            val started = shadowOf(activity).nextStartedActivity
            assertNotNull(started)
            assertEquals(MangaReaderPrepareActivity::class.java.name, started.component?.className)
            assertEquals(heroBook.absolutePath, started.getStringExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH))
            assertFalse(started.getBooleanExtra(MangaReaderActivity.EXTRA_START_FROM_BEGINNING, true))
            assertFalse(started.hasExtra(MangaReaderActivity.EXTRA_START_PAGE_INDEX))

            // Rapid second tap BEFORE leaving foreground is ignored.
            shadowOf(activity).clearNextStartedActivities()
            assertTrue(heroButton.performClick())
            awaitHomeSnapshot(activity)
            assertNull(shadowOf(activity).nextStartedActivity)

            // Leaving foreground and returning releases the lock so next open works.
            controller.pause().resume()
            awaitHomeSnapshot(activity)
            assertTrue(heroCard.performClick())
            awaitHomeSnapshot(activity)
            assertNotNull(shadowOf(activity).nextStartedActivity)
        }
    }

    @Test
    fun readingRoutesFavoriteProgressAliasAndReplacedFileValidationMatchContract() {
        val root = prepareRoot()
        val sub = File(root, "shelf").apply { check(mkdir()) }
        val cbzHero = File(sub, "hero_cbz.cbz").apply { writeBytes(createTinyCbzBytes()) }
        val pdfFavWithProgress = File(sub, "fav_pdf.pdf").apply { writeBytes(byteArrayOf(0x25, 0x50, 0x44, 0x46)) }
        val epubFavNoProgress = File(sub, "fav_epub.epub").apply { writeBytes(createTinyCbzBytes()) }
        val txtFavWithProgress = File(sub, "fav_txt.txt").apply { writeText("hello") }

        ReadingHistoryStore.record(app, cbzHero)
        FavoriteComicStore.record(app, pdfFavWithProgress)
        FavoriteComicStore.record(app, epubFavNoProgress)
        FavoriteComicStore.record(app, txtFavWithProgress)
        assertTrue(ReaderProgressStore.prepareSave(app, pdfFavWithProgress, 3, -10, totalCount = 10).commit())
        EbookProgressStore.save(app, txtFavWithProgress, EbookProgress(1, 0.5f))

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            awaitHomeSnapshot(activity)

            // 1. Open Favorite PDF with saved progress -> MangaReaderActivity direct read
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "openHomeBook",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                    checkNotNull(
                        com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget(app, pdfFavWithProgress)
                    )
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.browser.HomeBookAction::class.java,
                    com.example.comiclab.ui.browser.HomeBookAction.FAVORITE_OPEN
                )
            )
            awaitHomeSnapshot(activity)
            val pdfIntent = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(MangaReaderActivity::class.java.name, pdfIntent.component?.className)
            assertEquals(pdfFavWithProgress.absolutePath, pdfIntent.getStringExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH))
            assertFalse(pdfIntent.getBooleanExtra(MangaReaderActivity.EXTRA_START_FROM_BEGINNING, true))
            assertFalse(pdfIntent.hasExtra(MangaReaderActivity.EXTRA_START_PAGE_INDEX))
            shadowOf(activity).clearNextStartedActivities()
            controller.pause().resume()
            awaitHomeSnapshot(activity)

            // 2. Open Favorite EPUB without progress -> EbookPreviewActivity
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "openHomeBook",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                    checkNotNull(
                        com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget(app, epubFavNoProgress)
                    )
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.browser.HomeBookAction::class.java,
                    com.example.comiclab.ui.browser.HomeBookAction.FAVORITE_OPEN
                )
            )
            awaitHomeSnapshot(activity)
            val epubPreview = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(EbookPreviewActivity::class.java.name, epubPreview.component?.className)
            assertEquals(epubFavNoProgress.absolutePath, epubPreview.getStringExtra(EbookPreviewActivity.EXTRA_BOOK_PATH))
            shadowOf(activity).clearNextStartedActivities()
            controller.pause().resume()
            awaitHomeSnapshot(activity)

            // 3. Open Favorite TXT with progress -> EbookReaderActivity direct read
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "openHomeBook",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                    checkNotNull(
                        com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget(app, txtFavWithProgress)
                    )
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.browser.HomeBookAction::class.java,
                    com.example.comiclab.ui.browser.HomeBookAction.FAVORITE_OPEN
                )
            )
            awaitHomeSnapshot(activity)
            val txtReader = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(EbookReaderActivity::class.java.name, txtReader.component?.className)
            assertEquals(txtFavWithProgress.absolutePath, txtReader.getStringExtra(EbookReaderActivity.EXTRA_BOOK_PATH))
            assertFalse(txtReader.getBooleanExtra(EbookReaderActivity.EXTRA_START_FROM_BEGINNING, true))
            shadowOf(activity).clearNextStartedActivities()
            controller.pause().resume()
            awaitHomeSnapshot(activity)

            // 4. Long press context menu -> Preview & Locate
            val heroCard = activity.findViewById<View>(R.id.layoutHomeHeroContent)
            assertTrue(heroCard.performLongClick())
            val menuPopup = checkNotNull(shadowOf(app).latestPopupWindow)
            assertTrue(menuPopup.isShowing)
            val menuContent = menuPopup.contentView as android.view.ViewGroup
            val previewAction = checkNotNull(
                (0 until menuContent.childCount)
                    .map { menuContent.getChildAt(it) }
                    .firstOrNull { (it as? android.widget.TextView)?.text == activity.getString(R.string.reader_preview) }
            )
            assertTrue(previewAction.performClick())
            awaitHomeSnapshot(activity)
            val previewIntent = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(MangaPreviewActivity::class.java.name, previewIntent.component?.className)
            shadowOf(activity).clearNextStartedActivities()
            controller.pause().resume()
            awaitHomeSnapshot(activity)

            // 5. External replacement before open rejects launch and leaves replacement bytes untouched.
            val staleTarget = checkNotNull(
                com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget(app, cbzHero)
            )
            cbzHero.writeBytes(byteArrayOf(0x50, 0x4B, 0x05, 0x06, 0x01, 0x02))
            val replacedMtime = cbzHero.lastModified()
            ShadowToast.reset()
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "openHomeBook",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                    staleTarget
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.browser.HomeBookAction::class.java,
                    com.example.comiclab.ui.browser.HomeBookAction.HISTORY_RESUME
                )
            )
            awaitHomeSnapshot(activity)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(replacedMtime, cbzHero.lastModified())
            assertEquals(activity.getString(R.string.home_item_removed_retry), ShadowToast.getTextOfLatestToast())

            // 6. Legal symlink/alias preserves original absolutePath when supported and rejects retargeting.
            val aliasFile = File(root, "alias_link.cbz")
            val symlinkCreated = runCatching {
                Files.createSymbolicLink(aliasFile.toPath(), epubFavNoProgress.toPath())
                true
            }.getOrDefault(false)
            if (symlinkCreated) {
                EbookProgressStore.save(app, aliasFile, EbookProgress(2, 0.7f))
                val aliasTarget = checkNotNull(
                    com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget(app, aliasFile)
                )
                ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "openHomeBook",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                        aliasTarget
                    ),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.ui.browser.HomeBookAction::class.java,
                        com.example.comiclab.ui.browser.HomeBookAction.FAVORITE_OPEN
                    )
                )
                awaitHomeSnapshot(activity)
                val aliasIntent = checkNotNull(shadowOf(activity).nextStartedActivity)
                assertEquals(aliasFile.absolutePath, aliasIntent.getStringExtra(EbookReaderActivity.EXTRA_BOOK_PATH))
                shadowOf(activity).clearNextStartedActivities()
                controller.pause().resume()
                awaitHomeSnapshot(activity)

                assertTrue(aliasFile.delete())
                Files.createSymbolicLink(aliasFile.toPath(), cbzHero.toPath())
                ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "openHomeBook",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                        aliasTarget
                    ),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.ui.browser.HomeBookAction::class.java,
                        com.example.comiclab.ui.browser.HomeBookAction.FAVORITE_OPEN
                    )
                )
                awaitHomeSnapshot(activity)
                assertNull(shadowOf(activity).nextStartedActivity)
            }
        }
    }

    @Test
    fun offlineNasRepairAndMissingCacheHandoffRespectNewVersionAndUnavailableShare() {
        prepareRoot()
        val zipBytes = createTinyCbzBytes()
        val profile = NasShareProfile("s1", "NAS", "127.0.0.1", "comics", "u", false)
        val entryV1 = NasDirectoryEntry("series.cbz", "sub/series.cbz", false, zipBytes.size.toLong(), 1_700_000_000_000L)
        val entryV2 = NasDirectoryEntry("series.cbz", "sub/series.cbz", false, (zipBytes.size + 4).toLong(), 1_700_002_000_000L)
        val cacheRoot = NasShareArchiveDownloader.cacheDirectory(app.cacheDir)
        val fileV1 = NasShareArchiveDownloader.cacheFile(cacheRoot, profile, entryV1).apply {
            parentFile?.mkdirs()
            writeBytes(zipBytes)
        }
        val fileV2 = NasShareArchiveDownloader.cacheFile(cacheRoot, profile, entryV2)

        // 1. Existing NAS cache with skewed timestamp repairs offline even with NAS disabled & opens direct read.
        NasShareStore.save(app, profile, "", rememberPassword = false)
        NasShareStore.setSessionPassword(profile, "pw")
        NasCachedArchiveStore.prepareForReading(app, fileV1, profile, entryV1, downloaded = true)
        assertTrue(ReaderProgressStore.prepareSave(app, fileV1, 4, -20, totalCount = 9).commit())
        val expectedTs = fileV1.lastModified()
        assertTrue(fileV1.setLastModified(expectedTs + 5000L))
        NasShareStore.setNasEnabled(app, false)
        FavoriteComicStore.record(app, fileV1)

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            awaitHomeSnapshot(activity)
            val target = checkNotNull(com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget(app, fileV1))
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "openHomeBook",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                    target
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.browser.HomeBookAction::class.java,
                    com.example.comiclab.ui.browser.HomeBookAction.FAVORITE_OPEN
                )
            )
            awaitHomeSnapshot(activity)
            val launched = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(MangaReaderPrepareActivity::class.java.name, launched.component?.className)
            assertEquals(fileV1.absolutePath, launched.getStringExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH))
            assertEquals(expectedTs, fileV1.lastModified())
            shadowOf(activity).clearNextStartedActivities()
            controller.pause().resume()
            awaitHomeSnapshot(activity)

            // 2. Missing NAS cache while NAS disabled stays on HOME with share unavailable toast.
            assertTrue(fileV1.delete())
            val missingTarget = checkNotNull(com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget(app, fileV1))
            ShadowToast.reset()
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "openHomeBook",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                    missingTarget
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.browser.HomeBookAction::class.java,
                    com.example.comiclab.ui.browser.HomeBookAction.FAVORITE_OPEN
                )
            )
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
            assertEquals(activity.getString(R.string.nas_cache_share_unavailable), ShadowToast.getTextOfLatestToast())
            assertNull(shadowOf(activity).nextStartedActivity)

            // 3. Re-enable NAS -> missing Favorite WITH progress -> downloads V1, returns HOME, launches PrepareActivity.
            NasShareStore.setNasEnabled(app, true)
            NasShareStore.setSessionPassword(profile, "pw")
            controller.pause().resume()
            awaitHomeSnapshot(activity)
            MainActivityNasCacheDialogTest.NasDialogTestHooks.onListDirectory = { _, _, _ -> listOf(entryV1) }
            MainActivityNasCacheDialogTest.NasDialogTestHooks.onDownload = {
                fileV1.parentFile?.mkdirs()
                fileV1.writeBytes(zipBytes)
                fileV1
            }
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "openHomeBook",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                    missingTarget
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.browser.HomeBookAction::class.java,
                    com.example.comiclab.ui.browser.HomeBookAction.FAVORITE_OPEN
                )
            )
            ReflectionHelpers.getField<ExecutorService>(activity, "nasDirectoryExecutor").submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            ReflectionHelpers.getField<ExecutorService>(activity, "nasDownloadExecutor").submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
            val v1Launch = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(MangaReaderPrepareActivity::class.java.name, v1Launch.component?.className)
            assertEquals(fileV1.absolutePath, v1Launch.getStringExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH))
            shadowOf(activity).clearNextStartedActivities()
            controller.pause().resume()
            awaitHomeSnapshot(activity)

            // 4. Missing Favorite with NEW remote version -> confirmation dialog -> downloads V2, returns HOME, forced preview!
            assertTrue(fileV1.delete())
            MainActivityNasCacheDialogTest.NasDialogTestHooks.onListDirectory = { _, _, _ -> listOf(entryV2) }
            MainActivityNasCacheDialogTest.NasDialogTestHooks.onDownload = {
                fileV2.parentFile?.mkdirs()
                fileV2.writeBytes(zipBytes + byteArrayOf(1, 2, 3, 4))
                fileV2
            }
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "openHomeBook",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java,
                    missingTarget
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.browser.HomeBookAction::class.java,
                    com.example.comiclab.ui.browser.HomeBookAction.FAVORITE_OPEN
                )
            )
            ReflectionHelpers.getField<ExecutorService>(activity, "nasDirectoryExecutor").submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            val confirmDialog = checkNotNull(
                ReflectionHelpers.getField<AlertDialog?>(activity, "nasInteractionDialog")
            )
            assertTrue(confirmDialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick())
            ReflectionHelpers.getField<ExecutorService>(activity, "nasDownloadExecutor").submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
            val v2Preview = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(MangaPreviewActivity::class.java.name, v2Preview.component?.className)
            assertEquals(fileV2.absolutePath, v2Preview.getStringExtra(MangaPreviewActivity.EXTRA_ARCHIVE_PATH))
        }
    }

    @Test
    fun homeDirectoryJumpsHidePreviousRowsUntilNewDirectoryIsReady() {
        val root = prepareRoot()
        val folder = File(root, "favorite").apply { check(mkdir()) }
        val book = File(root, "target.cbz").apply { writeBytes(createTinyCbzBytes()) }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val list = activity.findViewById<ListView>(R.id.listFiles)
            fun awaitDirectory() {
                activity.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(View.VISIBLE, list.visibility)
                assertTrue(list.adapter.count > 0)
            }
            fun jump(path: File, action: () -> Unit) {
                activity.findViewById<View>(R.id.btnSourceHome).performClick()
                awaitHomeSnapshot(activity)
                val gate = CountDownLatch(1)
                activity.directoryLoadExecutorForTest.execute { gate.await(10, TimeUnit.SECONDS) }
                try {
                    action()
                    assertEquals(path.absolutePath, activity.currentPathForTest)
                    assertEquals(0, list.adapter.count)
                    assertNotEquals(View.VISIBLE, list.visibility)
                } finally {
                    gate.countDown()
                }
                awaitDirectory()
            }
            activity.findViewById<View>(R.id.btnSourceLocal).performClick()
            awaitDirectory()
            jump(folder) {
                val target = checkNotNull(com.example.comiclab.ui.browser.panels.captureOrdinaryDirectoryTarget(app, folder))
                ReflectionHelpers.callInstanceMethod<Unit>(
                    activity, "openFavoritePathFromHome", ReflectionHelpers.ClassParameter.from(target.javaClass, target)
                )
            }
            jump(root) {
                val target = checkNotNull(com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget(app, book))
                ReflectionHelpers.callInstanceMethod<Unit>(
                    activity, "locateHomeBook", ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryBookRemovalTarget::class.java, target
                    )
                )
            }
        }
    }

    @Test
    fun markingDirectoryPrivateOnLocalRecyclesHiddenHomeCardsBeforeReturning() {
        val folder = File(prepareRoot(), "personal").apply { check(mkdir()) }
        val book = File(folder, "private.txt").apply { writeText("one") }
        ReadingHistoryStore.record(app, book)
        ReadingHistoryStore.record(app, File(folder, "hero.txt").apply { writeText("two") })
        FavoriteComicStore.record(app, book)
        FavoritePathStore.record(app, folder)

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            awaitHomeSnapshot(activity)
            val shelves = listOf(R.id.listHomeRecent, R.id.listHomeFavorites, R.id.listHomePaths)
                .map { activity.findViewById<RecyclerView>(it) }
            val cards = shelves.map { list ->
                assertEquals(1, list.adapter!!.itemCount)
                list.measure(
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.AT_MOST)
                )
                list.layout(0, 0, list.measuredWidth, list.measuredHeight)
                checkNotNull(list.getChildAt(0))
            }
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            assertTrue(shelves.all { !it.isShown && it.childCount == 1 })
            assertTrue(PrivacyStore.addPrivacyDirectory(app, folder))
            shadowOf(Looper.getMainLooper()).idle()

            shelves.forEach {
                assertEquals(0, it.adapter!!.itemCount)
                assertEquals(0, it.childCount)
            }
            cards.forEach { assertNull(it.contentDescription) }
            cards.take(2).forEach { card ->
                assertEquals("", card.findViewById<TextView>(R.id.tvHomeBookTitle).text.toString())
                assertEquals("", card.findViewById<TextView>(R.id.tvHomeBookMeta).text.toString())
                assertEquals("", card.findViewById<TextView>(R.id.tvHomeEbookCover).text.toString())
            }
            assertEquals("", cards.last().findViewById<TextView>(R.id.tvHomePathName).text.toString())
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            awaitHomeSnapshot(activity)
            assertTrue(shelves.all { it.adapter!!.itemCount == 0 })
        }
    }

    @Test
    fun favoritePathJumpNavigatesDirectlyToOrdinaryLocalOrStaysOnHomeWhenInvalid() {
        val root = prepareRoot()
        val validFolder = File(root, "valid_folder").apply { check(mkdir()) }
        File(validFolder, "child.cbz").writeBytes(createTinyCbzBytes())
        val invalidFolder = File(root, "will_hide").apply { check(mkdir()) }
        FavoritePathStore.record(app, validFolder)
        FavoritePathStore.record(app, invalidFolder)

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            awaitHomeSnapshot(activity)

            // 1. Marked private after Home load -> click slot refuses switch, stays HOME, shows toast.
            val staleTarget = checkNotNull(
                com.example.comiclab.ui.browser.panels.captureOrdinaryDirectoryTarget(app, invalidFolder)
            )
            assertTrue(PrivacyStore.addPrivacyDirectory(app, invalidFolder))
            ShadowToast.reset()
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "openFavoritePathFromHome",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.ui.privacy.PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget::class.java,
                    staleTarget
                )
            )
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
            assertEquals(activity.getString(R.string.home_item_removed_retry), ShadowToast.getTextOfLatestToast())
            awaitHomeSnapshot(activity)

            // 2. Valid favorite path click -> jumps once directly to LOCAL directory.
            val paths = activity.findViewById<RecyclerView>(R.id.listHomePaths)
            paths.measure(
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.AT_MOST)
            )
            paths.layout(0, 0, paths.measuredWidth, paths.measuredHeight)
            paths.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
            activity.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).isSelected)
            assertEquals(validFolder.absolutePath, activity.currentPathForTest)
            val list = activity.findViewById<ListView>(R.id.listFiles)
            assertEquals(2, list.adapter.count)
        }
    }

    @Test
    fun interruptedLocalLoadPermissionRevokeAndHomeRecreationScrollRestoreRecoverCleanly() {
        val root = prepareRoot()
        val subDir = File(root, "sub_scroll").apply { check(mkdir()) }
        repeat(30) { idx ->
            File(subDir, "page%02d.cbz".format(idx)).writeBytes(createTinyCbzBytes())
        }
        NasShareStore.setNasEnabled(app, true)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            awaitHomeSnapshot(activity)

            // P1-3 + P2-10: NAS bottom retry & empty hint reserve >= 64dp (70dp at mdpi) and labels are single-line.
            assertTrue(activity.findViewById<View>(R.id.nasStatusPanel).paddingBottom >= 70)
            assertTrue(activity.findViewById<View>(R.id.tvNasEmptyHint).paddingBottom >= 70)
            listOf(R.id.tvSourceNasLabel, R.id.tvSourceHomeLabel, R.id.tvSourceLocalLabel).forEach { id ->
                val label = activity.findViewById<TextView>(id)
                assertEquals(1, label.maxLines)
                assertEquals(android.text.TextUtils.TruncateAt.END, label.ellipsize)
            }

            // P1-2 (initial load interrupted by switching back to HOME): returning to LOCAL reloads instead of staying empty.
            val gate1 = CountDownLatch(1)
            activity.directoryLoadExecutorForTest.execute { gate1.await(10, TimeUnit.SECONDS) }
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            gate1.countDown()
            activity.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)

            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            activity.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            val list = activity.findViewById<ListView>(R.id.listFiles)
            assertTrue(list.adapter.count >= 1)

            // P1-2 (permission revoked while on LOCAL -> return after re-granting): reloads cleanly.
            ShadowManageExternalStorage.allowed = false
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            activity.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, list.adapter.count)
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            ShadowManageExternalStorage.allowed = true
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            activity.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(list.adapter.count >= 1)

            // P1-2 (mid-subfolder navigation interrupted): navigate to subDir while blocked -> HOME -> return LOCAL.
            val gate2 = CountDownLatch(1)
            activity.directoryLoadExecutorForTest.execute { gate2.await(10, TimeUnit.SECONDS) }
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "setCurrentPath",
                ReflectionHelpers.ClassParameter.from(String::class.java, subDir.absolutePath)
            )
            activity.loadCurrentDirectoryForTest()
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            gate2.countDown()
            activity.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            activity.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(subDir.absolutePath, activity.currentPathForTest)
            assertTrue(list.adapter.count >= 30)

            // P2-6: Scroll subDir -> switch HOME -> recreate() -> first switch to LOCAL restores subDir scroll anchor!
            list.measure(
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
            )
            list.layout(0, 0, 800, 500)
            list.setSelectionFromTop(9, -23)
            shadowOf(Looper.getMainLooper()).idle()
            list.layout(0, 0, 800, 500)
            assertEquals(9, list.firstVisiblePosition)
            val expectedTop = (list.getChildAt(0)?.top ?: 0) - list.paddingTop
            val expectedAnchorPath = checkNotNull(
                (list.adapter.getItem(9) as com.example.comiclab.ui.browser.model.FileItem).file?.absolutePath
            )

            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            awaitHomeSnapshot(activity)
            controller.recreate()

            val recreated = controller.get()
            awaitHomeSnapshot(recreated)
            assertTrue(recreated.findViewById<View>(R.id.btnSourceHome).isSelected)
            assertTrue(recreated.findViewById<View>(R.id.btnSourceLocal).performClick())
            recreated.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()

            val recreatedList = recreated.findViewById<ListView>(R.id.listFiles)
            recreatedList.measure(
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
            )
            recreatedList.layout(0, 0, 800, 500)
            shadowOf(Looper.getMainLooper()).idle()
            recreatedList.layout(0, 0, 800, 500)
            assertEquals(subDir.absolutePath, recreated.currentPathForTest)
            assertEquals(expectedTop, recreated.requestedScrollTopForTest)
            assertEquals(9, recreatedList.firstVisiblePosition)
            assertEquals(
                expectedAnchorPath,
                (recreatedList.adapter.getItem(recreatedList.firstVisiblePosition) as com.example.comiclab.ui.browser.model.FileItem)
                    .file?.absolutePath
            )
        } finally {
            app.getSharedPreferences("privacy_prefs", Context.MODE_PRIVATE).edit().clear().commit()
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test
    fun homeOpenExceptionReleasesLockAndBackDuringScrimFadeOutIsNotSwallowed() {
        val root = prepareRoot()
        val dir = File(root, "ex_shelf").apply { check(mkdir()) }
        val heroBook = File(dir, "hero_ex.txt").apply { writeText("hello") }
        ReadingHistoryStore.record(app, heroBook)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            awaitHomeSnapshot(activity)

            // P1-4: click queues openHomeBook on nasCacheExecutor; corrupt privacy_prefs before background executes -> caught & clears activeHomeOpen!
            val homeGate = CountDownLatch(1)
            ReflectionHelpers.getField<ExecutorService>(activity, "nasCacheExecutor").execute {
                homeGate.await(10, TimeUnit.SECONDS)
            }
            val btnContinue = activity.findViewById<View>(R.id.btnHomeHeroContinue)
            assertTrue(btnContinue.performClick())
            assertNotNull(ReflectionHelpers.getField<Any?>(activity, "activeHomeOpen"))

            val marksListener = ReflectionHelpers.getField<android.content.SharedPreferences.OnSharedPreferenceChangeListener?>(
                activity,
                "privacyMarksListener"
            )
            marksListener?.let { PrivacyStore.unregisterDirectoryChangeListener(activity, it) }
            ReflectionHelpers.setField(activity, "privacyMarksListener", null)
            app.getSharedPreferences("privacy_prefs", Context.MODE_PRIVATE)
                .edit()
                .putInt("privacy_directories", 99)
                .commit()

            homeGate.countDown()
            awaitHomeSnapshot(activity)
            assertNull(ReflectionHelpers.getField<Any?>(activity, "activeHomeOpen"))
            assertNull(shadowOf(activity).nextStartedActivity)

            // Clear corrupted prefs -> retry succeeds!
            app.getSharedPreferences("privacy_prefs", Context.MODE_PRIVATE).edit().clear().commit()
            assertTrue(btnContinue.performClick())
            awaitHomeSnapshot(activity)
            val readerIntent = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(EbookReaderActivity::class.java.name, readerIntent.component?.className)
            shadowOf(activity).clearNextStartedActivities()
            controller.pause().resume()
            awaitHomeSnapshot(activity)

            // P2-10: Dismissing panel enters 150ms scrim fade-out where scrim is still VISIBLE; immediate Back finishes HOME!
            assertTrue(activity.findViewById<View>(R.id.btnHomeRecentAll).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val sidePanel = ReflectionHelpers.getField<SidePanelController>(activity, "sidePanelController")
            val scrim = activity.findViewById<View>(R.id.readingHistoryScrim)
            assertTrue(sidePanel.hasActivePanel())
            assertEquals(View.VISIBLE, scrim.visibility)

            sidePanel.dismissSidePanels()
            assertFalse(sidePanel.hasActivePanel())
            assertEquals(View.VISIBLE, scrim.visibility)

            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(activity.isFinishing)
        } finally {
            app.getSharedPreferences("privacy_prefs", Context.MODE_PRIVATE).edit().clear().commit()
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test
    fun homeFavoriteChangesSyncLocalStarMarkersWithoutRescanningDirectory() {
        val root = prepareRoot()
        val favDir = File(root, "fav_dir").apply { check(mkdir()) }
        val favBook = File(root, "fav_book.txt").apply { writeText("hello") }
        assertEquals(FavoritePathStore.RecordResult.ADDED, FavoritePathStore.record(app, favDir))
        assertEquals(FavoriteComicStore.RecordResult.ADDED, FavoriteComicStore.record(app, favBook))

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            awaitHomeSnapshot(activity)
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitLocalDirectoryLoad(activity, root.absolutePath)

            val listView = activity.findViewById<ListView>(R.id.listFiles)
            val adapter = listView.adapter
            assertEquals(View.VISIBLE, favoriteMarkerVisibility(listView, favDir))
            assertEquals(View.VISIBLE, favoriteMarkerVisibility(listView, favBook))

            // 切到首页后再触发长按取消收藏路径与取消收藏作品。
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            awaitHomeSnapshot(activity)
            val generationAfterLeavingLocal =
                ReflectionHelpers.getField<AtomicInteger>(activity, "directoryLoadGeneration").get()

            val pathsRv = activity.findViewById<RecyclerView>(R.id.listHomePaths)
            layoutRecyclerView(pathsRv)
            assertTrue(pathsRv.findViewHolderForAdapterPosition(0)!!.itemView.performLongClick())
            shadowOf(Looper.getMainLooper()).idle()
            val pathMenu = checkNotNull(shadowOf(app).latestPopupWindow)
            clickPopupText(pathMenu.contentView as ViewGroup, activity.getString(R.string.home_menu_remove_favorite))
            awaitHomeSnapshot(activity)

            val favRv = activity.findViewById<RecyclerView>(R.id.listHomeFavorites)
            layoutRecyclerView(favRv)
            assertTrue(favRv.findViewHolderForAdapterPosition(0)!!.itemView.performLongClick())
            shadowOf(Looper.getMainLooper()).idle()
            val comicMenu = checkNotNull(shadowOf(app).latestPopupWindow)
            clickPopupText(comicMenu.contentView as ViewGroup, activity.getString(R.string.home_menu_remove_favorite))
            awaitHomeSnapshot(activity)

            // 切回本地：不重新扫盘，但星标已立即清除。
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val generationAfterReturningLocal =
                ReflectionHelpers.getField<AtomicInteger>(activity, "directoryLoadGeneration").get()
            assertEquals(generationAfterLeavingLocal, generationAfterReturningLocal)
            assertEquals(View.GONE, favoriteMarkerVisibility(listView, favDir))
            assertEquals(View.GONE, favoriteMarkerVisibility(listView, favBook))

            // 模拟从首页进入「全部收藏」面板清空收藏后切回本地，星标同样清除且不重扫盘。
            assertEquals(FavoriteComicStore.RecordResult.ADDED, FavoriteComicStore.record(app, favBook))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, favoriteMarkerVisibility(listView, favBook))

            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            awaitHomeSnapshot(activity)
            val generationBeforeAllFavoritesClear =
                ReflectionHelpers.getField<AtomicInteger>(activity, "directoryLoadGeneration").get()
            assertTrue(activity.findViewById<View>(R.id.btnHomeFavoritesAll).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val favPanel = checkNotNull(shadowOf(app).latestPopupWindow)
            assertTrue(favPanel.contentView.findViewById<View>(R.id.btnClearFavoriteComics).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val confirmDialog = checkNotNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
            assertTrue(confirmDialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            favPanel.dismiss()
            awaitHomeSnapshot(activity)

            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                generationBeforeAllFavoritesClear,
                ReflectionHelpers.getField<AtomicInteger>(activity, "directoryLoadGeneration").get()
            )
            assertEquals(View.GONE, favoriteMarkerVisibility(listView, favBook))

            // 模拟预览页/配置导入直接修改 Store，适配器通过变更监听自动同步星标。
            assertEquals(FavoriteComicStore.RecordResult.ADDED, FavoriteComicStore.record(app, favBook))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, favoriteMarkerVisibility(listView, favBook))

            FavoriteComicStore.clear(app)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, favoriteMarkerVisibility(listView, favBook))
            assertNotNull(adapter)
        } finally {
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test
    fun backgroundStopOnHomeRefreshesStaleLocalDirectoryOnReturn() {
        val root = prepareRoot()
        val original = File(root, "Book.txt").apply { writeText("content") }
        val renamed = File(root, "Other.txt")

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            awaitHomeSnapshot(activity)
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitLocalDirectoryLoad(activity, root.absolutePath)
            assertEquals(listOf("Book.txt"), localFileNames(activity))

            // 正常前台切首页再切回本地：保留缓存不重复扫盘。
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            awaitHomeSnapshot(activity)
            val genBeforeForegroundReturn =
                ReflectionHelpers.getField<AtomicInteger>(activity, "directoryLoadGeneration").get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                genBeforeForegroundReturn,
                ReflectionHelpers.getField<AtomicInteger>(activity, "directoryLoadGeneration").get()
            )

            // 切首页 -> 退后台(onStop) -> 外部改名 -> 返回首页(onResume) -> 切回本地自动刷新。
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            awaitHomeSnapshot(activity)
            controller.pause().stop()
            assertTrue(original.renameTo(renamed))

            controller.start().resume()
            awaitHomeSnapshot(activity)
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitLocalDirectoryLoad(activity, root.absolutePath)
            assertEquals(listOf("Other.txt"), localFileNames(activity))
        } finally {
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    private fun awaitLocalDirectoryLoad(activity: MainActivity, expectedPath: String) {
        val executor = ReflectionHelpers.getField<ExecutorService>(activity, "directoryLoadExecutor")
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            executor.submit(DrainMarker).get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            val inProgress = ReflectionHelpers.getField<Boolean>(activity, "localDirectoryLoadInProgress")
            if (!inProgress && activity.currentPathForTest == expectedPath) {
                return
            }
            Thread.sleep(15)
        }
        assertEquals(expectedPath, activity.currentPathForTest)
    }

    private fun localFileNames(activity: MainActivity): List<String> {
        val items = ReflectionHelpers.getField<List<com.example.comiclab.ui.browser.model.FileItem>>(activity, "fileItems")
        return items.mapNotNull { it.file?.name }
    }

    private fun favoriteMarkerVisibility(listView: ListView, target: File): Int {
        val adapter = listView.adapter
        for (i in 0 until adapter.count) {
            val item = adapter.getItem(i) as com.example.comiclab.ui.browser.model.FileItem
            if (item.file?.absolutePath == target.absolutePath) {
                val view = adapter.getView(i, null, listView)
                return view.findViewById<ImageView>(R.id.imgFavoriteMarker).visibility
            }
        }
        throw AssertionError("File not found in adapter: ${target.name}")
    }

    private fun layoutRecyclerView(rv: RecyclerView) {
        fun pass() {
            rv.measure(
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.AT_MOST)
            )
            rv.layout(0, 0, rv.measuredWidth, rv.measuredHeight)
        }
        pass()
        shadowOf(Looper.getMainLooper()).idle()
        pass()
    }

    private fun clickPopupText(container: ViewGroup, expected: String) {
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child is TextView && child.text.toString() == expected) {
                assertTrue(child.performClick())
                return
            }
            if (child is ViewGroup) {
                clickPopupText(child, expected)
                return
            }
        }
        throw AssertionError("Popup text not found: $expected")
    }
}

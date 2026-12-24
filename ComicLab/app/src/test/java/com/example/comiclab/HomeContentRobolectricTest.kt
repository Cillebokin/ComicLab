package com.example.comiclab

import android.app.Activity
import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.comiclab.core.concurrent.BoundedKeyedTaskQueue
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.nas.NasDirectoryEntry
import com.example.comiclab.core.nas.NasShareArchiveDownloader
import com.example.comiclab.core.nas.NasShareProfile
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.ebook.EbookProgress
import com.example.comiclab.ui.browser.HomeBookAction
import com.example.comiclab.ui.browser.HomeBookEntry
import com.example.comiclab.ui.browser.HomeBookProgress
import com.example.comiclab.ui.browser.HomeContent
import com.example.comiclab.ui.browser.HomePathEntry
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.robolectric.util.ReflectionHelpers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ShadowManageExternalStorage::class])
class HomeContentRobolectricTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var storageRoot: File
    private val context: Context = RuntimeEnvironment.getApplication()
    private val createdExecutors = mutableListOf<ExecutorService>()

    @Before
    fun setUp() {
        storageRoot = temporaryFolder.newFolder("home_storage_${System.nanoTime()}")
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        ShadowManageExternalStorage.allowed = true
        clearAllPrefsAndCaches()
    }

    @After
    fun tearDown() {
        createdExecutors.forEach { it.shutdownNow() }
        createdExecutors.clear()
        clearAllPrefsAndCaches()
        ShadowManageExternalStorage.allowed = true
    }

    @Test
    fun snapshotQueueCancelsQueuedAndRunningTasksCooperativelyWithoutAffectingAdjacentWorkAndCoalesces() {
        val backing = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val spyExecutor = RecordingExecutorService(backing)
        val book1 = validComicFile(storageRoot, "alpha.cbz", pages = 3)
        ReadingHistoryStore.record(context, book1)

        withHomeHost(spyExecutor) { host ->
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val workerInterrupted = AtomicBoolean(false)
            val gateTaskFuture = backing.submit {
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

            // Start 3 coalesced snapshot refreshes while worker thread is held; should queue only 1 snapshot.
            val beforeSubmits = spyExecutor.submitCount.get()
            host.home.onShow()
            host.home.requestRefresh()
            host.home.requestRefresh()
            assertEquals(beforeSubmits + 1, spyExecutor.submitCount.get())

            // Enqueue an adjacent shared task AFTER snapshot submission, then hide -> cancels only home snapshot with cancel(false).
            val adjacentRan = CountDownLatch(1)
            val adjacentFuture = backing.submit {
                workerInterrupted.set(Thread.currentThread().isInterrupted)
                adjacentRan.countDown()
            }

            host.home.onHide()
            assertEquals(listOf(false), spyExecutor.cancelFlags)
            assertFalse(spyExecutor.shutdownCalled.get())

            releaseFirst.countDown()
            gateTaskFuture.get(5, TimeUnit.SECONDS)
            assertTrue(adjacentRan.await(5, TimeUnit.SECONDS))
            adjacentFuture.get(5, TimeUnit.SECONDS)
            assertFalse(workerInterrupted.get())
            shadowOf(Looper.getMainLooper()).idle()
            // Cancelled snapshot must not populate UI while hidden.
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.layoutHomeHeroContent).visibility)

            // Now test interrupting an in-flight snapshot using a second latch + coalescing while running.
            val inFlightEntered = CountDownLatch(1)
            val releaseInFlight = CountDownLatch(1)
            val runningGateExecutor = object : ExecutorService by spyExecutor {
                override fun submit(task: Runnable): Future<*> {
                    return spyExecutor.submit(Runnable {
                        inFlightEntered.countDown()
                        releaseInFlight.await(5, TimeUnit.SECONDS)
                        task.run()
                    })
                }
            }
            val callbacks = RecordingCallbacks()
            val root2 = host.activity.layoutInflater.inflate(R.layout.view_home_content, null)
            val home2 = HomeContent(host.activity, root2, runningGateExecutor, callbacks)
            try {
                home2.onShow()
                assertTrue(inFlightEntered.await(5, TimeUnit.SECONDS))
                // While snapshot 1 is actively running, multiple refreshes coalesce into 1 pending flag without submitting another task yet.
                val countDuringRun = spyExecutor.submitCount.get()
                home2.requestRefresh()
                home2.requestRefresh()
                assertEquals(countDuringRun, spyExecutor.submitCount.get())

                spyExecutor.cancelFlags.clear()
                home2.onStop()
                assertEquals(listOf(false), spyExecutor.cancelFlags)

                releaseInFlight.countDown()
                flushExecutorAndMain(backing)
                assertEquals(View.GONE, root2.findViewById<View>(R.id.layoutHomeHeroContent).visibility)

                // Re-entering works and destroy() is idempotent without shutting down shared executor.
                home2.onShow()
                flushExecutorAndMain(backing)
                assertEquals(View.VISIBLE, root2.findViewById<View>(R.id.layoutHomeHeroContent).visibility)
                home2.destroy()
                home2.destroy()
                assertFalse(backing.isShutdown)
                assertFalse(spyExecutor.shutdownCalled.get())
            } finally {
                home2.destroy()
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun illustrationIsSizedForDisplayAndReleasedWhenHidden() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        withHomeHost(executor) { host ->
            val empty = host.rootView.findViewById<ImageView>(R.id.imgHomeFirstBook)
            val hero = host.rootView.findViewById<ImageView>(R.id.imgHomeHeroCover)
            host.home.onShow()
            flushExecutorAndMain(executor)
            val illustration = (empty.drawable as BitmapDrawable).bitmap
            assertEquals(empty.maxWidth, illustration.width)
            assertEquals(illustration.width, illustration.height)
            host.home.onHide()
            assertNull(empty.drawable)
            assertEquals(View.GONE, empty.visibility)

            ReadingHistoryStore.record(context, File(storageRoot, "hero.txt").apply { writeText("text") })
            host.home.onShow()
            flushExecutorAndMain(executor)
            val cover = (hero.drawable as BitmapDrawable).bitmap
            assertTrue(cover.width in 1..empty.maxWidth)
            assertNull(empty.drawable)
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            assertTrue(cover === (hero.drawable as BitmapDrawable).bitmap)
            host.home.onStop()
            assertFalse(cover === (hero.drawable as? BitmapDrawable)?.bitmap)
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h800dp-xxxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun oversizedIllustrationRequestReusesOriginalOnRefresh() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        withHomeHost(executor) { host ->
            val empty = host.rootView.findViewById<ImageView>(R.id.imgHomeFirstBook)
            host.home.onShow()
            flushExecutorAndMain(executor)
            val original = (empty.drawable as BitmapDrawable).bitmap
            assertTrue(original.width < empty.maxWidth)
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            assertTrue(original === (empty.drawable as BitmapDrawable).bitmap)
            host.home.onHide()
            assertNull(empty.drawable)
        }
    }

    @Test
    @Config(sdk = [33, 36], qualifiers = "zh-rCN-w320dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun continueButtonFitsLargeChineseText() = checkLargeContinueButton()

    @Test
    @Config(sdk = [33, 36], qualifiers = "en-rUS-w320dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun continueButtonFitsLargeEnglishText() = checkLargeContinueButton()

    private fun checkLargeContinueButton() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        ReadingHistoryStore.record(context, File(storageRoot, "story.txt").apply { writeText("one") })
        val original = RuntimeEnvironment.getFontScale()
        try {
            for (scale in listOf(0.85f, 1f, 1.3f, 1.5f, 1.8f, 2f)) {
                RuntimeEnvironment.setFontScale(scale)
                withHomeHost(executor) { host ->
                    host.home.onShow()
                    flushExecutorAndMain(executor)
                    val button = host.rootView.findViewById<Button>(R.id.btnHomeHeroContinue)
                    val arrow = button.compoundDrawablesRelative[2]
                    assertNotNull(arrow)
                    for (width in listOf(320, 260, 240, 280, 300, 360, 390, 420)) {
                        host.rootView.layoutParams = host.rootView.layoutParams.apply { this.width = width * 3 }
                        shadowOf(Looper.getMainLooper()).idleFor(128, TimeUnit.MILLISECONDS)
                        val case = "${button.text} ${width}dp fontScale=$scale"
                        assertEquals(case, width * 3, host.rootView.width)
                        assertTrue(case, button.isShown)
                        assertEquals(case, 1, button.lineCount)
                        assertEquals(case, 0, button.layout.getEllipsisCount(0))
                        assertTrue(case, button.paint.measureText(button.text.toString()) <=
                            button.width - button.compoundPaddingLeft - button.compoundPaddingRight)
                        if (width >= 280) assertSame(case, arrow, button.compoundDrawablesRelative[2])
                    }
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(original)
        }
    }

    @Test
    fun recentAndFavoriteShareOneCoverBeforeMainThreadDelivery() = checkSharedCover(recycleRecent = false)

    @Test
    fun recyclingRecentDoesNotCancelQueuedFavoriteCover() = checkSharedCover(recycleRecent = true)

    private fun checkSharedCover(recycleRecent: Boolean) {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val book = validComicFile(storageRoot, "shared.cbz", 1)
        ReadingHistoryStore.record(context, book)
        ReadingHistoryStore.record(context, File(storageRoot, "hero.txt").apply { writeText("one") })
        FavoriteComicStore.record(context, book)
        withHomeHost(executor) { host ->
            val queue = BoundedKeyedTaskQueue(1)
            ReflectionHelpers.setField(host.home, "coverTasks", queue)
            val release = CountDownLatch(1)
            val drained = CountDownLatch(1)
            queue.execute("hold") { release.await(5, TimeUnit.SECONDS) }
            try {
                host.home.onShow()
                flushExecutorAndMain(executor)
                host.layoutRoot()
                fun cover(id: Int) = host.rootView.findViewById<RecyclerView>(id)
                    .getChildAt(0).findViewById<ImageView>(R.id.imgHomeBookCover)
                val recent = cover(R.id.listHomeRecent)
                val favorite = cover(R.id.listHomeFavorites)
                assertNotNull(recent.tag)
                assertNotNull(favorite.tag)
                if (recycleRecent) host.rootView.findViewById<RecyclerView>(R.id.listHomeRecent).adapter = null
                queue.execute("drain") { drained.countDown() }
                release.countDown()
                assertTrue(drained.await(5, TimeUnit.SECONDS))
                shadowOf(Looper.getMainLooper()).idle()
                val cache = ReflectionHelpers.getField<android.util.LruCache<*, *>>(host.home, "coverCache")
                assertEquals(1, cache.putCount())
                val bitmap = (favorite.drawable as BitmapDrawable).bitmap
                assertSame(cache.snapshot().values.single(), bitmap)
                if (recycleRecent) {
                    assertNull(recent.tag)
                    assertNotSame(bitmap, (recent.drawable as? BitmapDrawable)?.bitmap)
                } else {
                    assertSame(bitmap, (recent.drawable as BitmapDrawable).bitmap)
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun privacyChangeBeforeCoverDeliveryLeavesNoCachedData() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val folder = File(storageRoot, "private").apply { check(mkdir()) }
        ReadingHistoryStore.record(context, validComicFile(folder, "cover.cbz", 1))
        FavoriteComicStore.record(context, validComicFile(folder, "no-cover.cbz", 0))
        withHomeHost(executor) { host ->
            val queue = BoundedKeyedTaskQueue(1)
            ReflectionHelpers.setField(host.home, "coverTasks", queue)
            val release = CountDownLatch(1)
            val drained = CountDownLatch(1)
            queue.execute("hold") { release.await(5, TimeUnit.SECONDS) }
            try {
                host.home.onShow()
                flushExecutorAndMain(executor)
                host.layoutRoot()
                assertEquals("cover", host.rootView.findViewById<TextView>(R.id.tvHomeHeroTitle).text.toString())
                val favorites = host.rootView.findViewById<RecyclerView>(R.id.listHomeFavorites)
                assertNotNull(favorites.getChildAt(0).findViewById<ImageView>(R.id.imgHomeBookCover).tag)
                queue.execute("drain") { drained.countDown() }
                release.countDown()
                assertTrue(drained.await(5, TimeUnit.SECONDS))
                // 后台已完成解码，主线程尚未接收结果，此时目录变为隐私目录。
                assertTrue(PrivacyStore.addPrivacyDirectory(context, folder))
                flushExecutorAndMain(executor)
                assertTrue(host.rootView.findViewById<View>(R.id.layoutHomeHeroEmpty).isShown)
                assertEquals(0, ReflectionHelpers.getField<android.util.LruCache<*, *>>(host.home, "coverCache").size())
                assertEquals(0, ReflectionHelpers.getField<android.util.LruCache<*, *>>(host.home, "pageCounts").size())
                assertTrue(ReflectionHelpers.getField<Set<*>>(host.home, "failedCovers").isEmpty())
                assertTrue(ReflectionHelpers.getField<Map<*, *>>(host.home, "pendingCovers").isEmpty())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun bookDeletedWhileCoverIsQueuedRefreshesHomeWithoutUserAction() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val book = validComicFile(storageRoot, "removed.cbz", 1)
        ReadingHistoryStore.record(context, book)
        withHomeHost(executor) { host ->
            val queue = BoundedKeyedTaskQueue(1)
            ReflectionHelpers.setField(host.home, "coverTasks", queue)
            val release = CountDownLatch(1)
            val drained = CountDownLatch(1)
            queue.execute("hold") { release.await(5, TimeUnit.SECONDS) }
            try {
                host.home.onShow()
                flushExecutorAndMain(executor)
                val title = host.rootView.findViewById<TextView>(R.id.tvHomeHeroTitle)
                assertEquals("removed", title.text.toString())
                assertTrue(book.delete())
                queue.execute("drain") { drained.countDown() }
                release.countDown()
                assertTrue(drained.await(5, TimeUnit.SECONDS))
                flushExecutorAndMain(executor)
                assertEquals("", title.text.toString())
                assertTrue(host.rootView.findViewById<View>(R.id.layoutHomeHeroEmpty).isShown)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun emptyHomeShowsIllustrationAndGrantAboveLocalUntilPermissionGranted() {
        ShadowManageExternalStorage.allowed = false
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val callbacks = RecordingCallbacks(nasEnabled = false)
        withHomeHost(executor, callbacks) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()
            val image = host.rootView.findViewById<ImageView>(R.id.imgHomeFirstBook)
            val title = host.rootView.findViewById<View>(R.id.tvHomeHeroEmptyTitle)
            val grant = host.rootView.findViewById<TextView>(R.id.btnHomeGrantPermission)
            val local = host.rootView.findViewById<TextView>(R.id.btnHomeHeroBrowseLocal)
            val nas = host.rootView.findViewById<View>(R.id.btnHomeHeroBrowseNas)
            assertNotNull(image.drawable)
            assertNotNull(grant.compoundDrawablesRelative[0])
            val views = listOf(image, title, grant, local)
            assertTrue(views.all { it.isShown })
            assertTrue(views.zipWithNext().all { (first, second) ->
                fun y(view: View) = IntArray(2).also { view.getLocationInWindow(it) }[1]
                y(first) + first.height <= y(second)
            })
            assertEquals(View.GONE, nas.visibility)
            grant.performClick()
            assertEquals(1, callbacks.requestPermissionCount)
            assertEquals(0, callbacks.browseLocalCount)

            callbacks.nasEnabled = true
            host.home.onPermissionStateChanged()
            flushExecutorAndMain(executor)
            assertTrue(grant.isShown && nas.isShown)
            ShadowManageExternalStorage.allowed = true
            host.home.onPermissionStateChanged()
            flushExecutorAndMain(executor)
            assertEquals(View.GONE, grant.visibility)
            assertTrue(image.isShown && title.isShown && local.isShown && nas.isShown)
            grant.performClick()
            assertEquals(1, callbacks.requestPermissionCount)
        }
    }

    @Test
    fun projectionHandlesEmptySingleMaxCapacityMixedSourcesUnlockedPrivacyAndPermissionRevoked() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val callbacks = RecordingCallbacks(nasEnabled = true)

        // 1. Empty state with NAS enabled -> both Local & NAS actions visible; disabled -> NAS gone.
        withHomeHost(executor, callbacks) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomeHeroEmpty).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.imgHomeFirstBook).visibility)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.cardHomeRecent).visibility)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.cardHomeFavorites).visibility)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.cardHomePaths).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.btnHomeHeroBrowseLocal).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.btnHomeHeroBrowseNas).visibility)
            host.rootView.findViewById<View>(R.id.btnHomeHeroBrowseLocal).performClick()
            host.rootView.findViewById<View>(R.id.btnHomeHeroBrowseNas).performClick()
            assertEquals(1, callbacks.browseLocalCount)
            assertEquals(1, callbacks.browseNasCount)

            callbacks.nasEnabled = false
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.btnHomeHeroBrowseNas).visibility)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.btnHomeGrantPermission).visibility)
            FavoritePathStore.record(context, storageRoot)
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.imgHomeFirstBook).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.cardHomePaths).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.listHomePaths).visibility)
            FavoritePathStore.clear(context)
        }

        // 2. Single history item -> Hero populated, Recent shows empty, All still enabled & passes [item0].
        val ordinaryDir = File(storageRoot, "shelfA").apply { check(mkdir()) }
        val onlyBook = validComicFile(ordinaryDir, "Single.Volume.01.cbz", pages = 3)
        ReadingHistoryStore.record(context, onlyBook)
        val callbacksSingle = RecordingCallbacks(nasEnabled = true)
        withHomeHost(executor, callbacksSingle) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            assertEquals("Single.Volume.01", host.rootView.findViewById<TextView>(R.id.tvHomeHeroTitle).text.toString())
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.listHomeRecent).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.tvHomeRecentEmpty).visibility)
            val btnRecentAll = host.rootView.findViewById<View>(R.id.btnHomeRecentAll)
            assertTrue(btnRecentAll.isEnabled)
            btnRecentAll.performClick()
            assertEquals(listOf(onlyBook), callbacksSingle.allHistoryCalls.single().map { it.file })
        }

        // 3. Max ordinary capacities (30 history, 100 fav comics, 20 fav paths with duplicate names) + NAS cache + permission revoked.
        clearAllPrefsAndCaches()
        val share = NasShareProfile("s1", "NAS", "127.0.0.1", "comics", "u", false)
        val nasEntry = NasDirectoryEntry("nas_missing.cbz", "dir/nas_missing.cbz", false, 50L, 1_700_000_000_000L)
        val missingNas = NasShareArchiveDownloader.cacheFile(
            NasShareArchiveDownloader.cacheDirectory(context.cacheDir),
            share,
            nasEntry
        ).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04))
            NasCachedArchiveStore.prepareForReading(context, this, share, nasEntry, downloaded = true)
        }
        val historyBooks = (1..99).map { idx ->
            validComicFile(ordinaryDir, "h_$idx.cbz", pages = 2).also { ReadingHistoryStore.record(context, it) }
        }
        ReadingHistoryStore.record(context, missingNas)
        assertTrue(missingNas.delete())

        // 100 favorite ordinary comics (last item in list is ebook TXT for variety).
        val favBooks = (1..99).map { idx ->
            validComicFile(ordinaryDir, "f_$idx.cbz", pages = 2).also { FavoriteComicStore.record(context, it) }
        } + File(ordinaryDir, "novel.txt").apply { writeText("hello") }.also { FavoriteComicStore.record(context, it) }

        // 100 ordinary favorite paths where first two share the same folder name under parentOne / parentTwo.
        val parentOne = File(storageRoot, "parentOne").apply { check(mkdir()) }
        val parentTwo = File(storageRoot, "parentTwo").apply { check(mkdir()) }
        val dupOne = File(parentOne, "SameName").apply { check(mkdir()) }
        val dupTwo = File(parentTwo, "SameName").apply { check(mkdir()) }
        val pathDirs = listOf(dupOne, dupTwo) + (3..100).map { idx ->
            File(storageRoot, "folder_$idx").apply { check(mkdir()) }
        }
        pathDirs.forEach { FavoritePathStore.record(context, it) }

        val callbacksMax = RecordingCallbacks()
        withHomeHost(executor, callbacksMax) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()

            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.btnHomeGrantPermission).visibility)
            // Missing NAS was recorded most recently after historyBooks, so Hero shows it.
            assertEquals("nas_missing", host.rootView.findViewById<TextView>(R.id.tvHomeHeroTitle).text.toString())

            val recentRv = host.rootView.findViewById<RecyclerView>(R.id.listHomeRecent)
            assertEquals(99, recentRv.adapter!!.itemCount)
            val favRv = host.rootView.findViewById<RecyclerView>(R.id.listHomeFavorites)
            assertEquals(100, favRv.adapter!!.itemCount)

            // Clicking Recent item -> HISTORY_RESUME, Favorites item -> FAVORITE_OPEN, Path slot 0 -> onOpenFavoritePath.
            val recentFirst = recentRv.findViewHolderForAdapterPosition(0)!!.itemView
            recentFirst.performClick()
            assertEquals(HomeBookAction.HISTORY_RESUME, callbacksMax.openedBooks.single().second)
            assertEquals(historyBooks.last(), callbacksMax.openedBooks.single().first.file)
            callbacksMax.openedBooks.clear()

            val favFirst = favRv.findViewHolderForAdapterPosition(0)!!.itemView
            favFirst.performClick()
            assertEquals(HomeBookAction.FAVORITE_OPEN, callbacksMax.openedBooks.single().second)
            assertEquals(favBooks.first(), callbacksMax.openedBooks.single().first.file)
            callbacksMax.openedBooks.clear()

            val paths = host.rootView.findViewById<RecyclerView>(R.id.listHomePaths)
            assertEquals(100, paths.adapter!!.itemCount)
            fun pathAt(index: Int) = paths.findViewHolderForAdapterPosition(index)!!.itemView
            val gap = context.resources.getDimensionPixelSize(R.dimen.space_sm)
            assertEquals(pathAt(0).left, pathAt(1).left)
            assertEquals(gap, pathAt(1).top - pathAt(0).bottom)
            assertEquals(gap, pathAt(2).left - pathAt(0).right)
            assertTrue(pathAt(4).left < paths.width && pathAt(4).right > paths.width)
            assertEquals("SameName", pathAt(0).findViewById<TextView>(R.id.tvHomePathName).text.toString())
            assertEquals("parentOne", pathAt(0).findViewById<TextView>(R.id.tvHomePathMeta).text.toString())
            assertEquals("parentTwo", pathAt(1).findViewById<TextView>(R.id.tvHomePathMeta).text.toString())
            assertTrue(pathAt(0).contentDescription.contains(context.getString(R.string.home_source_local)))
            assertTrue(pathAt(0).contentDescription.contains("parentOne"))
            pathAt(0).performClick()
            assertEquals(dupOne, callbacksMax.openedPaths.single().item.directory)
            assertEquals(View.GONE, pathAt(2).findViewById<TextView>(R.id.tvHomePathMeta).visibility)
            assertEquals(View.VISIBLE, pathAt(0).findViewById<TextView>(R.id.tvHomePathMeta).visibility)
            assertEquals(android.text.TextUtils.TruncateAt.MIDDLE, pathAt(2).findViewById<TextView>(R.id.tvHomePathName).ellipsize)
            pathAt(2).performClick()
            assertEquals(pathDirs[2], callbacksMax.openedPaths.last().item.directory)
            paths.scrollToPosition(99)
            host.layoutRoot()
            pathAt(99).performClick()
            assertEquals(pathDirs.last(), callbacksMax.openedPaths.last().item.directory)

            host.rootView.findViewById<View>(R.id.btnHomeRecentAll).performClick()
            host.rootView.findViewById<View>(R.id.btnHomeFavoritesAll).performClick()
            host.rootView.findViewById<View>(R.id.btnHomePathsAll).performClick()
            assertEquals(100, callbacksMax.allHistoryCalls.single().size)
            assertEquals(100, callbacksMax.allFavoritesCalls.single().size)
            assertEquals(100, callbacksMax.allPathsCalls.single().size)

            // Now mix private items while PrivacySessionManager.isUnlocked == true: private items must still be hidden everywhere!
            val hiddenDir = File(storageRoot, "hidden_vault").apply { check(mkdir()) }
            val hiddenBook = validComicFile(hiddenDir, "secret.cbz", pages = 2)
            assertTrue(PrivacyStore.addPrivacyDirectory(context, hiddenDir))
            assertTrue(PrivacySessionManager.enterPrivacySpace(ordinaryDir.path, PrivacySessionManager.sessionEpoch))
            assertTrue(PrivacySessionManager.isUnlocked)
            ReadingHistoryStore.record(context, hiddenBook)
            FavoriteComicStore.clear(context)
            FavoriteComicStore.record(context, favBooks.first())
            FavoriteComicStore.record(context, hiddenBook)
            FavoritePathStore.clear(context)
            FavoritePathStore.record(context, dupOne)
            FavoritePathStore.record(context, hiddenDir)

            callbacksMax.allHistoryCalls.clear()
            callbacksMax.allFavoritesCalls.clear()
            callbacksMax.allPathsCalls.clear()
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            host.layoutRoot()

            assertEquals("nas_missing", host.rootView.findViewById<TextView>(R.id.tvHomeHeroTitle).text.toString())
            assertEquals(98, recentRv.adapter!!.itemCount)
            assertEquals(1, favRv.adapter!!.itemCount)
            assertEquals(1, paths.adapter!!.itemCount)
            assertFalse(paths.canScrollHorizontally(1))
            assertEquals(paths.width, pathAt(0).width)
            host.rootView.findViewById<View>(R.id.btnHomeRecentAll).performClick()
            host.rootView.findViewById<View>(R.id.btnHomeFavoritesAll).performClick()
            host.rootView.findViewById<View>(R.id.btnHomePathsAll).performClick()
            assertFalse(callbacksMax.allHistoryCalls.single().any { it.file == hiddenBook })
            assertFalse(callbacksMax.allFavoritesCalls.single().any { it.file == hiddenBook })
            assertFalse(callbacksMax.allPathsCalls.single().any { it.directory == hiddenDir })

            // Revoke storage permission: grant button visible, local records hidden, NAS cache record remains!
            ShadowManageExternalStorage.allowed = false
            host.home.onPermissionStateChanged()
            flushExecutorAndMain(executor)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.btnHomeGrantPermission).visibility)
            host.rootView.findViewById<View>(R.id.btnHomeGrantPermission).performClick()
            assertEquals(1, callbacksMax.requestPermissionCount)

            // Hero keeps missingNas; Recent becomes empty; Favorites & Paths hide all external local records.
            assertEquals("nas_missing", host.rootView.findViewById<TextView>(R.id.tvHomeHeroTitle).text.toString())
            assertEquals(View.GONE, recentRv.visibility)
            for ((viewId, messageId) in listOf(
                R.id.tvHomeRecentEmpty to R.string.home_recent_empty_message,
                R.id.tvHomeFavoritesEmptyMessage to R.string.home_favorites_empty_message,
                R.id.tvHomePathsEmpty to R.string.home_paths_empty_message
            )) {
                val message = host.rootView.findViewById<TextView>(viewId)
                assertEquals(View.VISIBLE, message.visibility)
                assertEquals(context.getString(messageId), message.text.toString())
            }
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.btnHomeHeroBrowseLocal).visibility)
        }
    }

    @Test
    fun sectionErrorsAreIsolatedAndIndependentRetryDoesNotCorruptPrefs() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val dir = File(storageRoot, "shelf_err").apply { check(mkdir()) }
        val book = validComicFile(dir, "ok.cbz", pages = 2)
        ReadingHistoryStore.record(context, book)
        FavoriteComicStore.record(context, book)
        FavoritePathStore.record(context, dir)

        // Corrupt reading history JSON -> both Hero and Recent show error/retry, All disabled, Favorites & Paths unaffected.
        context.getSharedPreferences("reading_history_prefs", Context.MODE_PRIVATE)
            .edit().putString("reading_history", "{corrupt").commit()

        withHomeHost(executor) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)

            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomeHeroError).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomeRecentError).visibility)
            assertFalse(host.rootView.findViewById<View>(R.id.btnHomeRecentAll).isEnabled)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.layoutHomeFavoritesError).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.listHomeFavorites).visibility)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.layoutHomePathsError).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.listHomePaths).visibility)
            // Corrupt JSON preserved on failure (not overwritten!).
            assertEquals("{corrupt", context.getSharedPreferences("reading_history_prefs", Context.MODE_PRIVATE).getString("reading_history", null))

            // Recover history and corrupt favorites + paths independently.
            ReadingHistoryStore.clear(context)
            ReadingHistoryStore.record(context, book)
            context.getSharedPreferences("favorite_comic_prefs", Context.MODE_PRIVATE)
                .edit().putString("favorite_comics", "[]bad").commit()
            context.getSharedPreferences("favorite_path_prefs", Context.MODE_PRIVATE)
                .edit().putString("favorite_paths", "bad_paths").commit()

            host.rootView.findViewById<View>(R.id.btnHomeHeroRetry).performClick()
            flushExecutorAndMain(executor)

            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomeHeroContent).visibility)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.layoutHomeHeroError).visibility)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomeFavoritesError).visibility)
            assertFalse(host.rootView.findViewById<View>(R.id.btnHomeFavoritesAll).isEnabled)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomePathsError).visibility)
            assertFalse(host.rootView.findViewById<View>(R.id.btnHomePathsAll).isEnabled)

            FavoriteComicStore.clear(context)
            FavoriteComicStore.record(context, book)
            host.rootView.findViewById<View>(R.id.btnHomeFavoritesRetry).performClick()
            flushExecutorAndMain(executor)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.layoutHomeFavoritesError).visibility)
            assertTrue(host.rootView.findViewById<View>(R.id.btnHomeFavoritesAll).isEnabled)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomePathsError).visibility)
        }
    }

    @Test
    fun readOnlyProgressCoversDelayedWritesStopLifecycleAndMissingOrUnpreparedNas() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val dir = File(storageRoot, "progress_books").apply { check(mkdir()) }
        val mangaHero = validComicFile(dir, "hero.cbz", pages = 4)
        val ebookFav = File(dir, "novel.epub").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        val txtRecent = File(dir, "notes.txt").apply { writeText("notes") }

        // NAS cache file whose prepareForReading was interrupted (has archive progress timestamp that differs from file.lastModified()).
        val share = NasShareProfile("s2", "NAS", "127.0.0.1", "comics", "u", false)
        val unpreparedEntry = NasDirectoryEntry("unprepared.cbz", "sub/unprepared.cbz", false, 88L, 1_700_000_123_000L)
        val unpreparedNas = NasShareArchiveDownloader.cacheFile(
            NasShareArchiveDownloader.cacheDirectory(context.cacheDir),
            share,
            unpreparedEntry
        ).apply {
            parentFile?.mkdirs()
            createZipWithOnePng(this, 2)
        }
        val expectedTs = 1_700_000_123_000L
        unpreparedNas.setLastModified(expectedTs)
        ReaderProgressStore.prepareSave(context, unpreparedNas, 1, 0, totalCount = 2).commit()
        val mismatchedTs = 1_700_000_999_000L
        assertTrue(unpreparedNas.setLastModified(mismatchedTs))
        assertEquals(mismatchedTs, unpreparedNas.lastModified())

        // Missing NAS cache
        val missingEntry = NasDirectoryEntry("missing.cbz", "sub/missing.cbz", false, 44L, 1_700_000_222_000L)
        val missingNas = NasShareArchiveDownloader.cacheFile(
            NasShareArchiveDownloader.cacheDirectory(context.cacheDir),
            share,
            missingEntry
        ).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04))
            NasCachedArchiveStore.prepareForReading(context, this, share, missingEntry, downloaded = true)
        }

        ReadingHistoryStore.record(context, txtRecent)
        ReadingHistoryStore.record(context, mangaHero)
        FavoriteComicStore.record(context, missingNas)
        FavoriteComicStore.record(context, unpreparedNas)
        FavoriteComicStore.record(context, ebookFav)
        assertTrue(missingNas.delete())

        withHomeHost(executor) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()

            val heroProgressBar = host.rootView.findViewById<ProgressBar>(R.id.progressHomeHero)
            val heroProgressText = host.rootView.findViewById<TextView>(R.id.tvHomeHeroProgressText)
            assertEquals(View.GONE, heroProgressBar.visibility)
            assertEquals(View.GONE, heroProgressText.visibility)

            // Unprepared NAS keeps timestamp untouched and hides progress; missing NAS hides progress and shows redownload.
            assertEquals(mismatchedTs, unpreparedNas.lastModified())
            val favRv = host.rootView.findViewById<RecyclerView>(R.id.listHomeFavorites)
            // FavoriteComicStore iterates ascending addedAt: missingNas (0), unpreparedNas (1), ebookFav (2).
            val missingHolder = favRv.findViewHolderForAdapterPosition(0)!!
            val unpreparedHolder = favRv.findViewHolderForAdapterPosition(1)!!
            val ebookHolder = favRv.findViewHolderForAdapterPosition(2)!!
            assertEquals(View.GONE, missingHolder.itemView.findViewById<ProgressBar>(R.id.progressHomeBook).visibility)
            val notice = missingHolder.itemView.findViewById<TextView>(R.id.tvHomeBookMeta)
            assertEquals(context.getString(R.string.home_nas_cache_redownload), notice.text.toString())
            assertEquals(0, notice.layout.getEllipsisCount(notice.lineCount - 1))
            assertNull(missingHolder.itemView.findViewById<View>(R.id.imgHomeBookCover).tag)
            assertEquals(View.GONE, unpreparedHolder.itemView.findViewById<ProgressBar>(R.id.progressHomeBook).visibility)
            assertEquals(View.GONE, ebookHolder.itemView.findViewById<ProgressBar>(R.id.progressHomeBook).visibility)
            assertEquals(View.VISIBLE, ebookHolder.itemView.findViewById<View>(R.id.tvHomeEbookCover).visibility)
            assertEquals(View.GONE, missingHolder.itemView.findViewById<View>(R.id.tvHomeEbookCover).visibility)

            // Wait for hero cover decode (4 pages) + test delayed writes to BOTH ReaderProgressStore & EbookProgressStore!
            val deadline = System.currentTimeMillis() + 5000
            while (host.rootView.findViewById<ImageView>(R.id.imgHomeHeroCover).drawable !is BitmapDrawable &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(20)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertTrue(host.rootView.findViewById<ImageView>(R.id.imgHomeHeroCover).drawable is BitmapDrawable)

            // Delayed save with unknown stored totalCount (null) should still use decoded 4-page count for hero!
            ReaderProgressStore.prepareSave(context, mangaHero, 1, 0, totalCount = null).commit()
            EbookProgressStore.save(context, ebookFav, EbookProgress(chapterIndex = 2, scrollFraction = 0.5f), chapterCount = 4)
            flushExecutorAndMain(executor)
            host.layoutRoot()

            assertEquals(View.VISIBLE, heroProgressBar.visibility)
            assertEquals(4, heroProgressBar.max)
            assertEquals(2, heroProgressBar.progress)
            assertEquals(context.getString(R.string.home_progress_pages, 2, 4), heroProgressText.text.toString())

            val ebookAfter = favRv.findViewHolderForAdapterPosition(2)!!
            val ebookBar = ebookAfter.itemView.findViewById<ProgressBar>(R.id.progressHomeBook)
            assertEquals(View.VISIBLE, ebookBar.visibility)
            assertEquals(625, ebookBar.progress)
            assertEquals(context.getString(R.string.home_progress_percent, 63), ebookAfter.itemView.findViewById<TextView>(R.id.tvHomeBookMeta).text.toString())
            // Missing NAS & unprepared NAS remain hidden and timestamp unchanged after refresh.
            assertEquals(mismatchedTs, unpreparedNas.lastModified())
            assertEquals(View.GONE, favRv.findViewHolderForAdapterPosition(1)!!.itemView.findViewById<ProgressBar>(R.id.progressHomeBook).visibility)

            // Hide & Stop Home, then perform delayed writes -> hidden listeners unregistered, content remains GONE & cleared!
            host.home.onHide()
            ReaderProgressStore.prepareSave(context, mangaHero, 3, 0, totalCount = 4).commit()
            flushExecutorAndMain(executor)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.layoutHomeHeroContent).visibility)
            assertEquals(View.GONE, heroProgressBar.visibility)

            host.home.onShow()
            flushExecutorAndMain(executor)
            host.home.onStop()
            EbookProgressStore.save(context, ebookFav, EbookProgress(chapterIndex = 3, scrollFraction = 0.5f), chapterCount = 4)
            flushExecutorAndMain(executor)
            assertEquals(View.GONE, favRv.visibility)
        }
    }

    @Test
    fun visibleHomeResumesBothProgressListenersAfterConceal() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val manga = validComicFile(storageRoot, "sample.cbz", 4)
        val ebook = File(storageRoot, "sample.txt").apply { writeText("hello") }
        ReadingHistoryStore.record(context, manga)
        FavoriteComicStore.record(context, ebook)
        ReaderProgressStore.prepareSave(context, manga, 1, 0, totalCount = 4).commit()
        withHomeHost(executor) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.home.invalidateAndConceal()
            flushExecutorAndMain(executor)
            val progress = host.rootView.findViewById<ProgressBar>(R.id.progressHomeHero)
            assertEquals(2, progress.progress)
            ReaderProgressStore.prepareSave(context, manga, 2, 0, totalCount = 4).commit()
            flushExecutorAndMain(executor)
            assertEquals(3, progress.progress)

            EbookProgressStore.save(context, ebook, EbookProgress(2, 0.5f), chapterCount = 4)
            flushExecutorAndMain(executor)
            host.layoutRoot()
            val shelf = host.rootView.findViewById<RecyclerView>(R.id.listHomeFavorites)
            val item = shelf.findViewHolderForAdapterPosition(0)!!.itemView
            assertEquals(625, item.findViewById<ProgressBar>(R.id.progressHomeBook).progress)
        }
    }

    @Test
    fun longPressOpensMenuWithoutResumeSupportsIndependentSectionRemoveFailureRetryAndVersionIsolation() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val dir = File(storageRoot, "actions_books").apply { check(mkdir()) }
        val bookFirst = validComicFile(dir, "first.cbz", pages = 2)
        val bookSecond = validComicFile(dir, "second.cbz", pages = 2)
        val bookThird = validComicFile(dir, "third.cbz", pages = 2)

        ReadingHistoryStore.record(context, bookThird)
        ReadingHistoryStore.record(context, bookSecond)
        ReadingHistoryStore.record(context, bookFirst)
        FavoriteComicStore.record(context, bookFirst)

        val callbacks = RecordingCallbacks()
        withHomeHost(executor, callbacks) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()

            // Wait for covers in both Hero and Favorites (same bookFirst with distinct per-binding keys!).
            val deadline = System.currentTimeMillis() + 5000
            val favRv = host.rootView.findViewById<RecyclerView>(R.id.listHomeFavorites)
            while ((host.rootView.findViewById<ImageView>(R.id.imgHomeHeroCover).drawable !is BitmapDrawable ||
                    favRv.findViewHolderForAdapterPosition(0)?.itemView?.findViewById<ImageView>(R.id.imgHomeBookCover)?.drawable !is BitmapDrawable) &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(20)
                shadowOf(Looper.getMainLooper()).idle()
            }
            val heroTag = host.rootView.findViewById<ImageView>(R.id.imgHomeHeroCover).tag as String
            val favTag = favRv.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<ImageView>(R.id.imgHomeBookCover).tag as String
            assertNotSame(heroTag, favTag)

            // Long press Hero Continue button & Hero Content must consume event without firing HISTORY_RESUME.
            assertTrue(host.rootView.findViewById<View>(R.id.btnHomeHeroContinue).performLongClick())
            assertTrue(callbacks.openedBooks.isEmpty())
            var menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            assertEquals(3, (menuPopup.contentView as LinearLayout).childCount)
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.reader_preview))
            assertEquals(HomeBookAction.PREVIEW, callbacks.openedBooks.single().second)
            assertEquals(bookFirst, callbacks.openedBooks.single().first.file)
            callbacks.openedBooks.clear()

            // Long press Hero card -> Locate -> LOCATE.
            assertTrue(host.rootView.findViewById<View>(R.id.layoutHomeHeroContent).performLongClick())
            menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.jump_to_path))
            assertEquals(HomeBookAction.LOCATE, callbacks.openedBooks.single().second)
            callbacks.openedBooks.clear()

            // Long press Recent item -> consume & Remove -> removes ONLY bookSecond from history, Hero & Favorites stay!
            val recentRv = host.rootView.findViewById<RecyclerView>(R.id.listHomeRecent)
            assertTrue(recentRv.findViewHolderForAdapterPosition(0)!!.itemView.performLongClick())
            assertTrue(callbacks.openedBooks.isEmpty())
            menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.home_menu_remove_history))
            flushExecutorAndMain(executor)
            host.layoutRoot()
            assertEquals(listOf(bookFirst, bookThird), ReadingHistoryStore.items(context).map { it.file })
            assertEquals("first", host.rootView.findViewById<TextView>(R.id.tvHomeHeroTitle).text.toString())

            // Long press Hero card -> Remove from history -> removes ONLY history (promotes bookThird to Hero), Favorite stays untouched!
            assertTrue(host.rootView.findViewById<View>(R.id.layoutHomeHeroContent).performLongClick())
            menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.home_menu_remove_history))
            flushExecutorAndMain(executor)
            host.layoutRoot()

            assertEquals(listOf(bookThird), ReadingHistoryStore.items(context).map { it.file })
            assertEquals(listOf(bookFirst), FavoriteComicStore.items(context).map { it.file })
            assertEquals("third", host.rootView.findViewById<TextView>(R.id.tvHomeHeroTitle).text.toString())
            assertEquals(1, favRv.adapter!!.itemCount)

            // Failed delete (history pref corrupt when Remove clicked): shows Toast, refreshes to error/retry, Favorites stay untouched!
            assertTrue(host.rootView.findViewById<View>(R.id.layoutHomeHeroContent).performLongClick())
            menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            context.getSharedPreferences("reading_history_prefs", Context.MODE_PRIVATE)
                .edit().putString("reading_history", "{corrupt").commit()
            ShadowToast.reset()
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.home_menu_remove_history))
            assertEquals(context.getString(R.string.home_remove_failed), ShadowToast.getTextOfLatestToast())
            flushExecutorAndMain(executor)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomeHeroError).visibility)
            assertEquals(listOf(bookFirst), FavoriteComicStore.items(context).map { it.file })

            // Restore history and test external replacement at same path: Hero click rejects replaced file and refreshes.
            ReadingHistoryStore.clear(context)
            ReadingHistoryStore.record(context, bookThird)
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            bookThird.writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x09, 0x08))
            ShadowToast.reset()
            host.rootView.findViewById<View>(R.id.btnHomeHeroContinue).performClick()
            assertTrue(callbacks.openedBooks.isEmpty())
            assertEquals(context.getString(R.string.home_item_removed_retry), ShadowToast.getTextOfLatestToast())
            flushExecutorAndMain(executor)

            // Test Favorite long press remove -> keeps History untouched!
            val favItemView = favRv.findViewHolderForAdapterPosition(0)!!.itemView
            assertTrue(favItemView.performLongClick())
            assertTrue(callbacks.openedBooks.isEmpty())
            menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.home_menu_remove_favorite))
            flushExecutorAndMain(executor)
            assertTrue(FavoriteComicStore.items(context).isEmpty())
            assertEquals(listOf(bookThird), ReadingHistoryStore.items(context).map { it.file })

            // Verify different versions at same path don't collide on versionKey when replaced + refreshed.
            val prevTag = host.rootView.findViewById<ImageView>(R.id.imgHomeHeroCover).tag as? String
            assertNotNull(prevTag)
            bookThird.writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x01, 0x02, 0x03))
            bookThird.setLastModified(System.currentTimeMillis() + 5000L)
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            val newTag = host.rootView.findViewById<ImageView>(R.id.imgHomeHeroCover).tag as? String
            assertNotNull(newTag)
            assertNotSame(prevTag, newTag)
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w390dp-h860dp-night-xxhdpi")
    fun pathCardsAdaptToCountAndWindowWidth() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val folders = listOf("连载追更", "完结收藏", "日漫/短篇集", "国漫/短篇集", "画集与设定集", "周末待读")
            .map { File(storageRoot, it).apply { check(mkdirs()) } }
        withHomeHost(executor) { host ->
            val paths = host.rootView.findViewById<RecyclerView>(R.id.listHomePaths)
            val gap = context.resources.getDimensionPixelSize(R.dimen.space_sm)
            fun item(index: Int) = paths.findViewHolderForAdapterPosition(index)!!.itemView
            fun refresh(count: Int) {
                FavoritePathStore.clear(context)
                folders.take(count).forEach { FavoritePathStore.record(context, it) }
                host.home.requestRefresh()
                flushExecutorAndMain(executor)
                host.layoutRoot(1166, 2580)
                assertEquals(count, paths.adapter!!.itemCount)
            }
            host.home.onShow()
            flushExecutorAndMain(executor)
            refresh(6)
            assertTrue(paths.canScrollHorizontally(1))
            val twoRows = paths.height
            assertEquals(item(0).height, item(2).height)
            assertEquals(item(1).bottom, item(3).bottom)
            refresh(4)
            assertFalse(paths.canScrollHorizontally(1))
            assertEquals(paths.width, item(3).right)
            assertEquals(item(1).bottom, item(3).bottom)
            refresh(3)
            assertEquals(twoRows, paths.height)
            assertEquals(item(0).top, item(2).top)
            assertEquals(View.GONE, item(2).findViewById<View>(R.id.tvHomePathMeta).visibility)
            refresh(2)
            assertEquals(item(0).height, paths.height)
            assertEquals(gap, item(1).left - item(0).right)
            assertEquals(paths.width, item(1).right)
            // 先完成上一次刷新，再只改变父容器宽度，避免手动二次布局掩盖问题。
            paths.requestLayout()
            shadowOf(Looper.getMainLooper()).idleFor(64, TimeUnit.MILLISECONDS)
            for (width in listOf(963, 840, 1060)) {
                host.rootView.layoutParams = host.rootView.layoutParams.apply { this.width = width }
                shadowOf(Looper.getMainLooper()).idleFor(128, TimeUnit.MILLISECONDS)
                assertEquals(width, host.rootView.width)
                assertEquals(paths.width, item(1).right)
                assertFalse(paths.canScrollHorizontally(1))
            }
            refresh(1)
            assertEquals(paths.width, item(0).width)
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w390dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowPathCardsKeepFolderNamesAndParentsReadable() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        repeat(6) {
            FavoritePathStore.record(context, File(storageRoot, "父目录$it/短篇集").apply { check(mkdirs()) })
        }
        val original = RuntimeEnvironment.getFontScale()
        try {
            for (scale in listOf(1.6f, 2f)) {
                RuntimeEnvironment.setFontScale(scale)
                withHomeHost(executor) { host ->
                    host.home.onShow()
                    flushExecutorAndMain(executor)
                    val paths = host.rootView.findViewById<RecyclerView>(R.id.listHomePaths)
                    for (width in listOf(320, 260, 240, 390)) {
                        host.rootView.layoutParams = host.rootView.layoutParams.apply { this.width = width * 3 }
                        shadowOf(Looper.getMainLooper()).idleFor(128, TimeUnit.MILLISECONDS)
                        val card = paths.findViewHolderForAdapterPosition(0)!!.itemView
                        for (id in listOf(R.id.tvHomePathName, R.id.tvHomePathMeta)) {
                            val label = card.findViewById<TextView>(id)
                            val case = "${label.text} ${width}dp fontScale=$scale"
                            assertTrue(case, label.isShown)
                            val hidden = label.layout.getEllipsisCount(0)
                            assertTrue(case, hidden < label.text.length)
                            if (width >= 320 && scale == 1.6f) assertEquals(case, 0, hidden)
                        }
                    }
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(original)
        }
    }

    @Test
    fun largeTextKeepsSingleAndDoubleLinePathCardsAligned() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val original = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(1.6f)
            listOf("Series", "Albums", "Manga/Shorts", "Comics/Shorts").forEach {
                FavoritePathStore.record(context, File(storageRoot, it).apply { check(mkdirs()) })
            }
            withHomeHost(executor) { host ->
                host.home.onShow()
                flushExecutorAndMain(executor)
                host.layoutRoot()
                val paths = host.rootView.findViewById<RecyclerView>(R.id.listHomePaths)
                fun item(index: Int) = paths.findViewHolderForAdapterPosition(index)!!.itemView
                assertEquals(item(0).height, item(2).height)
                assertEquals(item(1).bottom, item(3).bottom)
                assertEquals(paths.height, item(3).bottom)
            }
        } finally {
            RuntimeEnvironment.setFontScale(original)
        }
    }

    @Test
    fun rtlRefreshKeepsHorizontalPositionsAndRightOffsets() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        // The first history entry goes to the hero. Leave enough items beyond the anchor.
        repeat(12) { index ->
            val dir = File(storageRoot, "folder_$index").apply { check(mkdir()) }
            val book = validComicFile(dir, "book.cbz", 1)
            FavoritePathStore.record(context, dir)
            ReadingHistoryStore.record(context, book)
            FavoriteComicStore.record(context, book)
        }
        withHomeHost(executor) { host ->
            val rows = listOf(R.id.listHomeRecent, R.id.listHomeFavorites, R.id.listHomePaths).map {
                host.rootView.findViewById<RecyclerView>(it).apply { layoutDirection = View.LAYOUT_DIRECTION_RTL }
            }
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()
            val managers = rows.map { it.layoutManager as LinearLayoutManager }
            managers.forEach { it.scrollToPositionWithOffset(4, -10) }
            host.layoutRoot()
            fun assertAnchors() {
                managers.forEach { manager ->
                    assertEquals(4, manager.findFirstVisibleItemPosition())
                    assertEquals(-10, manager.width - manager.findViewByPosition(4)!!.right)
                }
            }
            assertAnchors()
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            host.layoutRoot()
            assertAnchors()
        }
    }

    @Test
    fun tabReturnReusesOnlyRevalidatedShelvesAndStopDropsHiddenEntries() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val book = File(storageRoot, "shelf.txt").apply { writeText("one") }
        FavoriteComicStore.record(context, book)
        val folder = File(storageRoot, "shelfFolder").apply { check(mkdir()) }
        FavoritePathStore.record(context, folder)
        val callbacks = RecordingCallbacks()
        withHomeHost(executor, callbacks) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()
            val list = host.rootView.findViewById<RecyclerView>(R.id.listHomeFavorites)
            val row = list.findViewHolderForAdapterPosition(0)!!.itemView
            val paths = host.rootView.findViewById<RecyclerView>(R.id.listHomePaths)
            val path = paths.findViewHolderForAdapterPosition(0)!!.itemView
            var changes = 0
            val observer = object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() { changes++ }
            }
            list.adapter!!.registerAdapterDataObserver(observer)
            paths.adapter!!.registerAdapterDataObserver(observer)
            host.home.onHide()
            host.home.onShow()
            assertFalse(list.isShown)
            row.performClick()
            path.performClick()
            assertTrue(callbacks.openedPaths.isEmpty())
            assertTrue(callbacks.openedBooks.isEmpty())
            flushExecutorAndMain(executor)
            host.layoutRoot()
            assertEquals(0, changes)
            row.performClick()
            path.performClick()
            assertEquals(folder, callbacks.openedPaths.single().item.directory)
            assertEquals(book, callbacks.openedBooks.single().first.file)

            host.home.onHide()
            book.appendText("changed")
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()
            assertTrue(changes > 0)
            host.home.onHide()
            assertTrue(PrivacyStore.addPrivacyDirectory(context, folder))
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()
            assertEquals(0, paths.adapter!!.itemCount)
            path.performClick()
            assertEquals(1, callbacks.openedPaths.size)
            host.home.onHide()
            host.home.onStop()
            assertEquals(0, list.adapter!!.itemCount)
        }
    }

    @Test
    fun scrollAnchorsSurviveRefreshAndClampSafelyWhenItemsShrink() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val dir = File(storageRoot, "scroll_books").apply { check(mkdir()) }
        repeat(12) { FavoritePathStore.record(context, File(dir, "folder_$it").apply { check(mkdir()) }) }
        val historyBooks = (1..12).map { idx ->
            validComicFile(dir, "hist_$idx.cbz", pages = 1).also { ReadingHistoryStore.record(context, it) }
        }
        val favBooks = (1..12).map { idx ->
            validComicFile(dir, "fav_$idx.cbz", pages = 1).also { FavoriteComicStore.record(context, it) }
        }

        withHomeHost(executor) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot(width = 360, height = 420)

            val scrollRoot = host.rootView.findViewById<NestedScrollView>(R.id.homeContentRoot)
            val recentRv = host.rootView.findViewById<RecyclerView>(R.id.listHomeRecent)
            val favRv = host.rootView.findViewById<RecyclerView>(R.id.listHomeFavorites)
            val recentLm = recentRv.layoutManager as LinearLayoutManager
            val favLm = favRv.layoutManager as LinearLayoutManager
            val pathsLm = host.rootView.findViewById<RecyclerView>(R.id.listHomePaths).layoutManager as LinearLayoutManager

            scrollRoot.scrollTo(0, 120)
            recentLm.scrollToPositionWithOffset(6, -12)
            favLm.scrollToPositionWithOffset(7, -8)
            pathsLm.scrollToPositionWithOffset(4, -10)
            host.layoutRoot(width = 360, height = 420)
            val expectedVertical = scrollRoot.scrollY
            val expectedRecentPos = recentLm.findFirstVisibleItemPosition()
            val expectedFavPos = favLm.findFirstVisibleItemPosition()
            assertTrue(expectedRecentPos > 0)
            assertTrue(expectedFavPos > 0)

            // Same-size refresh keeps anchors.
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            host.layoutRoot(width = 360, height = 420)
            assertEquals(expectedVertical, scrollRoot.scrollY)
            assertEquals(expectedRecentPos, recentLm.findFirstVisibleItemPosition())
            assertEquals(4, pathsLm.findFirstVisibleItemPosition())
            assertEquals(-10, pathsLm.findViewByPosition(4)!!.left)
            assertEquals(expectedFavPos, favLm.findFirstVisibleItemPosition())

            host.home.onHide()
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot(width = 360, height = 420)
            assertEquals(4, pathsLm.findFirstVisibleItemPosition())
            assertEquals(-10, pathsLm.findViewByPosition(4)!!.left)

            // Shrink items sharply (keep only 3 history, 2 favorites) -> clamps safely without crash.
            ReadingHistoryStore.clear(context)
            historyBooks.take(3).forEach { ReadingHistoryStore.record(context, it) }
            FavoriteComicStore.clear(context)
            favBooks.take(2).forEach { FavoriteComicStore.record(context, it) }

            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            host.layoutRoot(width = 360, height = 420)
            assertEquals(2, recentRv.adapter!!.itemCount)
            assertEquals(2, favRv.adapter!!.itemCount)
            assertTrue(recentLm.findFirstVisibleItemPosition() in 0..1)
            assertTrue(favLm.findFirstVisibleItemPosition() in 0..1)
        }
    }

    @Test
    fun onStopAndOnHidePreserveVerticalScrollAndExceptionRecoverCleansAllLocks() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val dir = File(storageRoot, "scroll_stop_recover").apply { check(mkdir()) }
        val books = (1..12).map { idx ->
            validComicFile(dir, "book_$idx.cbz", pages = 3).also { ReadingHistoryStore.record(context, it) }
        }
        (1..12).forEach { idx ->
            FavoriteComicStore.record(context, validComicFile(dir, "fav_book_$idx.cbz", pages = 1))
        }
        assertTrue(ReaderProgressStore.prepareSave(context, books.last(), 1, -10, totalCount = 0).commit())

        withHomeHost(executor) { host ->
            host.rootView.layoutParams = android.widget.FrameLayout.LayoutParams(360, 410)
            val btnRecentAll = host.rootView.findViewById<View>(R.id.btnHomeRecentAll)
            val btnFavAll = host.rootView.findViewById<View>(R.id.btnHomeFavoritesAll)
            val btnPathsAll = host.rootView.findViewById<View>(R.id.btnHomePathsAll)
            assertFalse(btnRecentAll.isEnabled)
            assertFalse(btnFavAll.isEnabled)
            assertFalse(btnPathsAll.isEnabled)

            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot(width = 360, height = 410)

            assertTrue(btnRecentAll.isEnabled)
            assertTrue(btnFavAll.isEnabled)
            assertTrue(btnPathsAll.isEnabled)

            val scrollRoot = host.rootView.findViewById<NestedScrollView>(R.id.homeContentRoot)
            val recentLm = host.rootView.findViewById<RecyclerView>(R.id.listHomeRecent).layoutManager as LinearLayoutManager
            scrollRoot.scrollTo(0, 120)
            recentLm.scrollToPositionWithOffset(4, -10)
            host.layoutRoot(width = 360, height = 410)
            val expectedVertical = scrollRoot.scrollY
            val expectedRecentPos = recentLm.findFirstVisibleItemPosition()
            assertTrue(expectedVertical > 0)
            assertTrue(expectedRecentPos > 0)

            // P1-1 + P2-1: onStop -> layout clamped/reset at 0 -> onShow preserves vertical & horizontal scroll and evicts cover cache.
            host.home.onStop()
            host.layoutRoot(width = 360, height = 410)
            assertTrue(scrollRoot.scrollY < expectedVertical)
            scrollRoot.scrollTo(0, 0)
            assertEquals(0, scrollRoot.scrollY)
            assertEquals(0, ReflectionHelpers.getField<android.util.LruCache<*, *>>(host.home, "coverCache").size())
            assertTrue(ReflectionHelpers.getField<Set<*>>(host.home, "failedCovers").isEmpty())

            // Calling onStop again while already hidden MUST NOT overwrite savedVerticalScrollY with 0.
            host.home.onStop()
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot(width = 360, height = 410)
            assertEquals(expectedVertical, scrollRoot.scrollY)
            assertEquals(expectedRecentPos, recentLm.findFirstVisibleItemPosition())

            // onHide -> layout at 0 -> onShow preserves scroll as well.
            host.home.onHide()
            host.layoutRoot(width = 360, height = 410)
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot(width = 360, height = 410)
            assertEquals(expectedVertical, scrollRoot.scrollY)

            // P1-4: corrupt privacy_prefs triggers exception in snapshot background -> recovers cleanly and releases lock.
            context.getSharedPreferences("privacy_prefs", Context.MODE_PRIVATE)
                .edit()
                .putInt("privacy_directories", 42)
                .commit()
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            assertNull(ReflectionHelpers.getField<Any?>(host.home, "runningSnapshot"))
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomeHeroError).visibility)
            assertFalse(host.rootView.findViewById<View>(R.id.layoutHomeHeroContent).performClick())

            // Fix prefs -> retry refresh succeeds and P2-9 Hero fallback updates even across a new entry instance.
            context.getSharedPreferences("privacy_prefs", Context.MODE_PRIVATE).edit().clear().commit()
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomeHeroContent).visibility)
        }
    }

    @Test
    fun longPressOnFavoritePathRemovesOrdinaryItemReusesSafelyAndHandlesFailures() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val dirA = File(storageRoot, "path_a").apply { check(mkdir()) }
        val dirB = File(storageRoot, "path_b").apply { check(mkdir()) }
        val dirC = File(storageRoot, "path_c").apply { check(mkdir()) }
        val book = File(storageRoot, "keep_book.txt").apply { writeText("keep") }
        FavoritePathStore.record(context, dirA)
        FavoritePathStore.record(context, dirB)
        FavoritePathStore.record(context, dirC)
        FavoriteComicStore.record(context, book)

        val callbacks = RecordingCallbacks()
        withHomeHost(executor, callbacks) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()

            val pathsRv = host.rootView.findViewById<RecyclerView>(R.id.listHomePaths)
            fun pathCard(index: Int) = pathsRv.findViewHolderForAdapterPosition(index)!!.itemView

            // 1. Long press consumes event without opening path, opens menu, and removes only dirA.
            assertTrue(pathCard(0).performLongClick())
            assertTrue(callbacks.openedPaths.isEmpty())
            var menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            assertTrue(menuPopup.isShowing)
            assertEquals(1, (menuPopup.contentView as LinearLayout).childCount)
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.home_menu_remove_favorite))
            flushExecutorAndMain(executor)
            host.layoutRoot()
            assertEquals(listOf(dirB, dirC), FavoritePathStore.items(context).map { it.directory })
            assertEquals(listOf(book), FavoriteComicStore.items(context).map { it.file })
            assertEquals(1, callbacks.ordinaryDataChangedCount)
            assertEquals(2, pathsRv.adapter!!.itemCount)

            // 2. onHide -> onShow reuses PathAdapter holders: long press ignored before snapshot finishes, works after.
            val reusedCard = pathCard(0)
            host.home.onHide()
            host.home.onShow()
            assertTrue(reusedCard.performLongClick())
            assertFalse(menuPopup.isShowing)
            flushExecutorAndMain(executor)
            host.layoutRoot()
            assertTrue(reusedCard.performLongClick())
            menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            assertTrue(menuPopup.isShowing)

            // 3. onHide dismisses open path context menu cleanly.
            host.home.onHide()
            assertFalse(menuPopup.isShowing)
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()

            // 4. Target invalidated (marked private) before confirming menu click -> rejects removal and refreshes.
            assertTrue(pathCard(0).performLongClick())
            menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            assertTrue(PrivacyStore.addPrivacyDirectory(context, dirB))
            ShadowToast.reset()
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.home_menu_remove_favorite))
            assertEquals(context.getString(R.string.home_item_removed_retry), ShadowToast.getTextOfLatestToast())
            flushExecutorAndMain(executor)
            host.layoutRoot()
            assertEquals(listOf(dirB, dirC), FavoritePathStore.items(context).map { it.directory })
            assertEquals(1, pathsRv.adapter!!.itemCount)
            assertEquals(1, callbacks.ordinaryDataChangedCount)

            // 5. Corrupt favorite_path_prefs before confirming removal -> shows failure Toast, switches to error, preserves prefs.
            assertTrue(pathCard(0).performLongClick())
            menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            context.getSharedPreferences("favorite_path_prefs", Context.MODE_PRIVATE)
                .edit().putString("favorite_paths", "{corrupt").commit()
            ShadowToast.reset()
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.home_menu_remove_favorite))
            assertEquals(context.getString(R.string.home_remove_failed), ShadowToast.getTextOfLatestToast())
            flushExecutorAndMain(executor)
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomePathsError).visibility)
            assertEquals("{corrupt", context.getSharedPreferences("favorite_path_prefs", Context.MODE_PRIVATE).getString("favorite_paths", null))
            assertEquals(listOf(book), FavoriteComicStore.items(context).map { it.file })

            // 6. Restore single ordinary path, remove favorite book, then remove last path -> transitions to empty home & clears listener on recycle.
            FavoritePathStore.clear(context)
            FavoriteComicStore.clear(context)
            FavoritePathStore.record(context, dirC)
            host.home.requestRefresh()
            flushExecutorAndMain(executor)
            host.layoutRoot()
            val lastHolder = pathsRv.findViewHolderForAdapterPosition(0)!!
            assertTrue(lastHolder.itemView.performLongClick())
            menuPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            clickMenuRow(menuPopup.contentView as LinearLayout, context.getString(R.string.home_menu_remove_favorite))
            flushExecutorAndMain(executor)
            host.layoutRoot()
            assertTrue(FavoritePathStore.items(context).isEmpty())
            assertEquals(View.VISIBLE, host.rootView.findViewById<View>(R.id.layoutHomeHeroEmpty).visibility)
            assertEquals(View.GONE, host.rootView.findViewById<View>(R.id.cardHomePaths).visibility)
            assertEquals(2, callbacks.ordinaryDataChangedCount)

            // Directly verify onViewRecycled clears long-click listener.
            @Suppress("UNCHECKED_CAST")
            val adapter = pathsRv.adapter as RecyclerView.Adapter<RecyclerView.ViewHolder>
            adapter.onViewRecycled(lastHolder)
            assertFalse(lastHolder.itemView.hasOnClickListeners())
            assertFalse(lastHolder.itemView.performLongClick())
        }
    }

    @Test
    fun completedBooksUseGreenProgressTintOnHeroAndShelvesWhileInProgressUsesAccent() {
        val executor = Executors.newSingleThreadExecutor().also { createdExecutors.add(it) }
        val accentColor = context.getColor(R.color.comiclab_accent)
        val completeColor = context.getColor(R.color.comiclab_progress_complete)
        val dir = File(storageRoot, "progress_tint_books").apply { check(mkdir()) }
        val completedManga = validComicFile(dir, "done.cbz", pages = 4)
        val readingManga = validComicFile(dir, "reading.cbz", pages = 4)
        val completedEbook = File(dir, "done.epub").apply { writeText("done") }

        ReaderProgressStore.prepareSave(context, readingManga, 1, 0, totalCount = 4).commit()
        ReaderProgressStore.prepareSave(context, completedManga, 3, 0, totalCount = 4).commit()
        EbookProgressStore.save(context, completedEbook, EbookProgress(3, 1.0f), chapterCount = 4)

        ReadingHistoryStore.record(context, readingManga)
        ReadingHistoryStore.record(context, completedManga)
        FavoriteComicStore.record(context, readingManga)
        FavoriteComicStore.record(context, completedEbook)

        withHomeHost(executor) { host ->
            host.home.onShow()
            flushExecutorAndMain(executor)
            host.layoutRoot()

            val heroBar = host.rootView.findViewById<ProgressBar>(R.id.progressHomeHero)
            val recentBar = host.rootView.findViewById<RecyclerView>(R.id.listHomeRecent)
                .findViewHolderForAdapterPosition(0)!!.itemView.findViewById<ProgressBar>(R.id.progressHomeBook)
            val favRv = host.rootView.findViewById<RecyclerView>(R.id.listHomeFavorites)
            val favReadingBar = favRv.findViewHolderForAdapterPosition(0)!!.itemView
                .findViewById<ProgressBar>(R.id.progressHomeBook)
            val favDoneEbookBar = favRv.findViewHolderForAdapterPosition(1)!!.itemView
                .findViewById<ProgressBar>(R.id.progressHomeBook)

            assertEquals(completeColor, heroBar.progressTintList?.defaultColor)
            assertEquals(accentColor, recentBar.progressTintList?.defaultColor)
            assertEquals(accentColor, favReadingBar.progressTintList?.defaultColor)
            assertEquals(completeColor, favDoneEbookBar.progressTintList?.defaultColor)

            // When Hero manga drops back to partial progress, tint resets to accent blue.
            ReaderProgressStore.prepareSave(context, completedManga, 1, 0, totalCount = 4).commit()
            flushExecutorAndMain(executor)
            assertEquals(accentColor, heroBar.progressTintList?.defaultColor)

            // Near-end ebooks (100ch@60% and 3000ch@0%) must show 99% and accent blue, never 100% or green.
            val nearEnd100 = File(dir, "near100.epub").apply { writeText("near100") }
            val nearEnd3000 = File(dir, "near3000.epub").apply { writeText("near3000") }
            EbookProgressStore.save(context, nearEnd100, EbookProgress(99, 0.6f), chapterCount = 100)
            EbookProgressStore.save(context, nearEnd3000, EbookProgress(2_999, 0f), chapterCount = 3_000)
            ReadingHistoryStore.record(context, nearEnd3000)
            FavoriteComicStore.record(context, nearEnd100)
            flushExecutorAndMain(executor)
            host.layoutRoot()

            val heroProgressText = host.rootView.findViewById<TextView>(R.id.tvHomeHeroProgressText)
            assertEquals(context.getString(R.string.home_progress_percent, 99), heroProgressText.text.toString())
            assertEquals(accentColor, heroBar.progressTintList?.defaultColor)

            val near100Card = favRv.findViewHolderForAdapterPosition(2)!!.itemView
            assertEquals(
                context.getString(R.string.home_progress_percent, 99),
                near100Card.findViewById<TextView>(R.id.tvHomeBookMeta).text.toString()
            )
            assertEquals(
                accentColor,
                near100Card.findViewById<ProgressBar>(R.id.progressHomeBook).progressTintList?.defaultColor
            )
        }
    }

    private fun clickMenuRow(container: LinearLayout, label: String) {
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i) as? TextView ?: continue
            if (child.text?.toString() == label) {
                assertTrue(child.performClick())
                shadowOf(Looper.getMainLooper()).idle()
                return
            }
        }
        throw AssertionError("Menu row '$label' not found")
    }

    private fun flushExecutorAndMain(executor: ExecutorService) {
        shadowOf(Looper.getMainLooper()).idle()
        executor.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        executor.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun validComicFile(dir: File, name: String, pages: Int): File =
        createZipWithOnePng(File(dir, name), pages)

    private fun createZipWithOnePng(target: File, pages: Int): File {
        val pngBytes = Base64.decode(TINY_PNG_BASE64, Base64.DEFAULT)
        ZipOutputStream(target.outputStream()).use { zip ->
            repeat(pages) { index ->
                zip.putNextEntry(ZipEntry("page_$index.png"))
                zip.write(pngBytes)
                zip.closeEntry()
            }
        }
        return target
    }

    private fun clearAllPrefsAndCaches() {
        ReadingHistoryStore.clear(context)
        FavoriteComicStore.clear(context)
        FavoritePathStore.clear(context)
        PrivacySessionManager.lock()
        PrivacySessionManager.consumePendingNormalRestorePath()
        PrivacyStore.privacyDirectories(context)
            .forEach { PrivacyStore.removePrivacyDirectory(context, File(it)) }
        NasShareArchiveDownloader.cacheDirectory(context.cacheDir).deleteRecursively()
        context.getSharedPreferences("reader_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("ebook_progress_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("nas_cached_archive_sources", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private data class HomeHostFixture(
        val activity: Activity,
        val rootView: View,
        val home: HomeContent
    ) {
        fun layoutRoot(width: Int = 480, height: Int = 1200) {
            rootView.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            rootView.layout(0, 0, width, height)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun withHomeHost(
        executor: ExecutorService,
        callbacks: RecordingCallbacks = RecordingCallbacks(),
        block: (HomeHostFixture) -> Unit
    ) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_ComicLab)
        val rootView = LayoutInflater.from(activity).inflate(R.layout.view_home_content, null)
        activity.setContentView(rootView)
        val home = HomeContent(activity, rootView, executor, callbacks)
        val fixture = HomeHostFixture(activity, rootView, home)
        try {
            fixture.layoutRoot()
            block(fixture)
        } finally {
            home.destroy()
            controller.pause().stop().destroy()
        }
    }

    private class RecordingCallbacks(
        var active: Boolean = true,
        var nasEnabled: Boolean = true
    ) : HomeContent.Callbacks {
        val openedBooks = mutableListOf<Pair<HomeBookEntry, HomeBookAction>>()
        val openedPaths = mutableListOf<HomePathEntry>()
        val allHistoryCalls = mutableListOf<List<ReadingHistoryStore.Item>>()
        val allFavoritesCalls = mutableListOf<List<FavoriteComicStore.Item>>()
        val allPathsCalls = mutableListOf<List<FavoritePathStore.Item>>()
        var browseLocalCount = 0
        var browseNasCount = 0
        var requestPermissionCount = 0
        var ordinaryDataChangedCount = 0

        override fun isActive(): Boolean = active
        override fun isNasFeatureEnabled(): Boolean = nasEnabled
        override fun onOpenBook(entry: HomeBookEntry, action: HomeBookAction) {
            openedBooks.add(entry to action)
        }
        override fun onOpenFavoritePath(entry: HomePathEntry) {
            openedPaths.add(entry)
        }
        override fun onOpenAllHistory(ordinaryItems: List<ReadingHistoryStore.Item>) {
            allHistoryCalls.add(ordinaryItems)
        }
        override fun onOpenAllFavorites(ordinaryItems: List<FavoriteComicStore.Item>) {
            allFavoritesCalls.add(ordinaryItems)
        }
        override fun onOpenAllPaths(ordinaryItems: List<FavoritePathStore.Item>) {
            allPathsCalls.add(ordinaryItems)
        }
        override fun onBrowseLocal() {
            browseLocalCount++
        }
        override fun onBrowseNas() {
            browseNasCount++
        }
        override fun onRequestStoragePermission() {
            requestPermissionCount++
        }
        override fun onOrdinaryDataChanged() {
            ordinaryDataChangedCount++
        }
    }

    private class RecordingExecutorService(
        private val delegate: ExecutorService
    ) : ExecutorService by delegate {
        val submitCount = AtomicInteger(0)
        val cancelFlags = mutableListOf<Boolean>()
        val shutdownCalled = AtomicBoolean(false)

        override fun submit(task: Runnable): Future<*> {
            submitCount.incrementAndGet()
            val delegateFuture = delegate.submit(task)
            return wrapFuture(delegateFuture)
        }

        override fun <T : Any?> submit(task: Callable<T>): Future<T> {
            submitCount.incrementAndGet()
            return wrapFuture(delegate.submit(task))
        }

        override fun <T : Any?> submit(task: Runnable, result: T): Future<T> {
            submitCount.incrementAndGet()
            return wrapFuture(delegate.submit(task, result))
        }

        override fun shutdown() {
            shutdownCalled.set(true)
            delegate.shutdown()
        }

        override fun shutdownNow(): MutableList<Runnable> {
            shutdownCalled.set(true)
            return delegate.shutdownNow()
        }

        private fun <T> wrapFuture(inner: Future<T>): Future<T> {
            return object : Future<T> by inner {
                override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                    cancelFlags.add(mayInterruptIfRunning)
                    return inner.cancel(mayInterruptIfRunning)
                }
            }
        }
    }

    companion object {
        private const val TINY_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO7+1N8AAAAASUVORK5CYII="
    }
}

package com.example.comiclab

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ListView
import com.example.comiclab.ui.browser.FileListScrollState
import com.example.comiclab.ui.browser.model.FileItem
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.ui.browser.panels.SidePanelController
import com.example.comiclab.ui.privacy.PrivacyAccessGuard.PRIVACY_VIRTUAL_ROOT_PATH
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.util.ReflectionHelpers

@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ShadowManageExternalStorage::class])
class MainActivityNavigationTest {

    companion object {
        // The root is read from the current environment for each Activity instance.
        @ClassRule @JvmField val temporaryFolder = TemporaryFolder()
    }

    @Before
    fun cleanFixture() {
        File(temporaryFolder.root, "storage").deleteRecursively()
    }

    @After
    fun restorePermission() {
        ShadowManageExternalStorage.allowed = true
        PrivacySessionManager.lock()
        PrivacySessionManager.consumePendingNormalRestorePath()
    }

    @Test
    fun explicitOrdinaryIntentAfterPrivacyLockTakesPriorityOverPendingRestore() {
        checkIntentAfterPrivacyLock(targetIsPrivate = false)
    }

    @Test
    fun rejectedPrivateIntentAfterPrivacyLockPreservesPendingRestore() {
        checkIntentAfterPrivacyLock(targetIsPrivate = true)
    }

    private fun checkIntentAfterPrivacyLock(targetIsPrivate: Boolean) {
        val root = temporaryFolder.newFolder("storage")
        val original = File(root, "original ordinary").apply { mkdir() }
        val target = File(root, "explicit target").apply { mkdir() }
        val book = File(target, "target.cbz").apply { writeText("fixture") }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        if (targetIsPrivate) assertTrue(PrivacyStore.addPrivacyDirectory(context, target))
        val prefs = context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("current_path", original.path).putBoolean("storage_permission_prompted", true).commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertEquals(original.path, activity.currentPathForTest)
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectoryLoad(activity)

            controller.pause()
            PrivacySessionManager.lock()
            deliverCenterTarget(activity, book.path)
            controller.resume()
            awaitDirectoryLoad(activity)

            val expected = if (targetIsPrivate) original else target
            assertEquals(expected.path, activity.currentPathForTest)
            assertEquals(expected.path, prefs.getString("current_path", null))
            assertEquals(expected.path, activity.findViewById<EditText>(R.id.etPath).text.toString())
            assertFalse(PrivacySessionManager.isUnlocked)
            assertNull(PrivacySessionManager.consumePendingNormalRestorePath())
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun ordinaryLockDismissesSidebarsAndKeepsDirectoryScrollPosition() {
        val root = temporaryFolder.newFolder("storage")
        val ordinary = File(root, "ordinary").apply { mkdir() }
        repeat(24) { File(ordinary, "page%02d.txt".format(it)).writeText("page") }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("current_path", ordinary.path).putBoolean("storage_permission_prompted", true).commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            val list = activity.findViewById<ListView>(R.id.listFiles)
            list.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 800, 500)
            shadowOf(Looper.getMainLooper()).idle()
            list.setSelectionFromTop(6, -17)
            val panels = ReflectionHelpers.getField<SidePanelController>(activity, "sidePanelController")
            for ((button, popupField) in listOf(
                R.id.btnReadingHistory to "readingHistoryPopupWindow",
                R.id.btnFavoritePaths to "favoritePathsPopupWindow",
                R.id.btnFavoriteComics to "favoriteComicsPopupWindow"
            )) {
                assertTrue(activity.findViewById<View>(button).performClick())
                assertTrue(ReflectionHelpers.getField<Any?>(panels, popupField) != null)
                shadowOf(Looper.getMainLooper()).idle()
                list.layout(0, 0, 800, 500)
                val position = list.firstVisiblePosition
                val offset = list.getChildAt(0).top
                val rows = displayedFiles(list)
                assertTrue(position > 0)
                PrivacySessionManager.lock()
                assertNull(ReflectionHelpers.getField<Any?>(panels, popupField))
                shadowOf(Looper.getMainLooper()).idle()
                list.layout(0, 0, 800, 500)
                assertEquals(ordinary.path, activity.currentPathForTest)
                assertEquals(rows, displayedFiles(list))
                assertEquals(popupField, position, list.firstVisiblePosition)
                assertEquals(popupField, offset, list.getChildAt(0).top)
                assertNull(PrivacySessionManager.consumePendingNormalRestorePath())
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun coldStartRejectsSavedPrivatePathAndLockRestoresNormalDirectoryOnce() {
        val root = temporaryFolder.newFolder("storage")
        val ordinary = File(root, "ordinary").apply { mkdir() }
        val hidden = File(root, "private").apply { mkdir() }
        val nested = File(hidden, "nested").apply { mkdir() }
        File(ordinary, "visible.txt").writeText("page")
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        assertTrue(PrivacyStore.addPrivacyDirectory(context, hidden))
        val prefs = context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("current_path", hidden.path).putBoolean("storage_permission_prompted", true).commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val list = activity.findViewById<ListView>(R.id.listFiles)
            val path = activity.findViewById<EditText>(R.id.etPath)
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertEquals(root.path, activity.currentPathForTest)
            assertEquals(listOf(ordinary), displayedFiles(list))
            clickBrowserRow(list, ordinary)
            awaitDirectoryLoad(activity)

            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectoryLoad(activity)
            assertEquals(activity.getString(R.string.privacy_browser_title), path.text.toString())
            assertEquals(listOf(hidden), displayedFiles(list))
            assertEquals(1, list.adapter.count)
            assertTrue(isSecure(activity))
            clickBrowserRow(list, hidden)
            awaitDirectoryLoad(activity)
            clickBrowserRow(list, nested)
            awaitDirectoryLoad(activity)
            activity.findViewById<View>(R.id.btnBack).performClick()
            awaitDirectoryLoad(activity)
            assertEquals(hidden.path, activity.currentPathForTest)
            activity.onBackPressedDispatcher.onBackPressed()
            awaitDirectoryLoad(activity)
            assertEquals(PRIVACY_VIRTUAL_ROOT_PATH, activity.currentPathForTest)
            clickBrowserRow(list, hidden)
            awaitDirectoryLoad(activity)
            assertEquals(ordinary.path, prefs.getString("current_path", null))
            activity.directoryScrollStateCacheForTest.save(
                FileListScrollState(ordinary.path, 1, -17, File(ordinary, "visible.txt").path, false)
            )

            PrivacySessionManager.lock()
            assertEquals("", path.text.toString())
            assertEquals(0, list.adapter.count)
            assertTrue(isSecure(activity))
            controller.pause().resume()
            awaitDirectoryLoad(activity)
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ordinary.path, activity.currentPathForTest)
            assertEquals(-17, activity.requestedScrollTopForTest)
            assertFalse(isSecure(activity))
            assertNull(PrivacySessionManager.consumePendingNormalRestorePath())
            val before = displayedFiles(list)
            PrivacySessionManager.lock()
            assertEquals(before, displayedFiles(list))
            assertEquals(ordinary.path, path.text.toString())
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun privateSidePanelsAndTheirClearConfirmationsUseSecureWindowsAndCloseOnLock() {
        val root = temporaryFolder.newFolder("storage")
        val hidden = File(root, "private shelf").apply { check(mkdir()) }
        val book = File(hidden, "private book.cbz").apply { writeText("fixture") }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        assertTrue(PrivacyStore.addPrivacyDirectory(context, hidden))
        FavoritePathStore.record(context, hidden)
        FavoriteComicStore.record(context, book)
        ReadingHistoryStore.record(context, book)
        assertTrue(context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
            .putString("current_path", root.path).putBoolean("storage_permission_prompted", true).commit())

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectoryLoad(activity)
            val buttons = listOf(
                R.id.btnReadingHistory to R.id.btnClearReadingHistory,
                R.id.btnFavoriteComics to R.id.btnClearFavoriteComics,
                R.id.btnFavoritePaths to R.id.btnClearFavoritePaths
            )
            for ((button, clear) in buttons) {
                assertTrue(activity.findViewById<View>(button).performClick())
                val latest = ShadowDialog.getLatestDialog()
                assertTrue("Private sidebar must have its own secure window", latest?.isShowing == true)
                val panel = checkNotNull(latest)
                assertTrue(checkNotNull(panel.window).attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                assertTrue(panel.findViewById<View>(clear).performClick())
                val confirmation = ShadowDialog.getLatestDialog() as AlertDialog
                assertTrue(confirmation.isShowing)
                assertTrue(checkNotNull(confirmation.window).attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)

                if (button == R.id.btnFavoritePaths) {
                    PrivacySessionManager.lock()
                    assertFalse(confirmation.isShowing)
                    assertFalse(panel.isShowing)
                } else {
                    assertTrue(confirmation.getButton(AlertDialog.BUTTON_NEGATIVE).performClick())
                    shadowOf(Looper.getMainLooper()).idle()
                    assertFalse(confirmation.isShowing)
                    assertTrue(panel.isShowing)
                }
            }
        }
    }

    @Test
    fun sidebarFiltersAllThreePanelsAndExplicitNormalDirectoryJumpExitsPrivacy() {
        val root = temporaryFolder.newFolder("storage")
        val ordinary = File(root, "ordinary").apply { mkdir() }
        val hidden = File(root, "private").apply { mkdir() }
        val publicBook = File(ordinary, "ordinary.cbz").apply { writeText("fixture") }
        val privateBook = File(hidden, "private.cbz").apply { writeText("fixture") }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        FavoritePathStore.record(context, ordinary)
        FavoritePathStore.record(context, hidden)
        listOf(publicBook, privateBook).forEach {
            ReadingHistoryStore.record(context, it)
            FavoriteComicStore.record(context, it)
        }
        assertTrue(PrivacyStore.addPrivacyDirectory(context, hidden))
        context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("storage_permission_prompted", true).commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            val panels = ReflectionHelpers.getField<SidePanelController>(activity, "sidePanelController")
            fun <T> openPanel(button: Int, adapterName: String): List<T> {
                assertTrue(activity.findViewById<View>(button).performClick())
                val adapter = ReflectionHelpers.getField<Any>(panels, adapterName)
                return ReflectionHelpers.getField<List<T>>(adapter, "items")
            }
            assertEquals(listOf(publicBook), openPanel<ReadingHistoryStore.Item>(R.id.btnReadingHistory, "readingHistoryAdapter").map { it.file })
            assertEquals(listOf(publicBook), openPanel<FavoriteComicStore.Item>(R.id.btnFavoriteComics, "favoriteComicAdapter").map { it.file })
            assertEquals(listOf(ordinary), openPanel<FavoritePathStore.Item>(R.id.btnFavoritePaths, "favoritePathAdapter").map { it.directory })
            assertEquals(2, FavoritePathStore.items(context).size)
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectoryLoad(activity)
            assertEquals(setOf(publicBook, privateBook), openPanel<ReadingHistoryStore.Item>(R.id.btnReadingHistory, "readingHistoryAdapter").map { it.file }.toSet())
            val comics = openPanel<FavoriteComicStore.Item>(R.id.btnFavoriteComics, "favoriteComicAdapter")
            assertEquals(setOf(publicBook, privateBook), comics.map { it.file }.toSet())
            val comicAdapter = ReflectionHelpers.getField<Any>(panels, "favoriteComicAdapter")
            val openComic = ReflectionHelpers.getField<(FavoriteComicStore.Item) -> Unit>(comicAdapter, "onItemClick")
            openComic(comics.single { it.file == publicBook })
            assertTrue(PrivacySessionManager.isUnlocked)
            val ordinaryPreview = shadowOf(activity).nextStartedActivity
            assertEquals(publicBook.path, ordinaryPreview.getStringExtra(MangaPreviewActivity.EXTRA_ARCHIVE_PATH))
            Robolectric.buildActivity(MangaPreviewActivity::class.java, ordinaryPreview).setup().use {
                assertFalse(it.get().isFinishing)
                assertEquals(0, it.get().window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            }
            openComic(comics.single { it.file == privateBook })
            val privatePreview = shadowOf(activity).nextStartedActivity
            assertEquals(privateBook.path, privatePreview.getStringExtra(MangaPreviewActivity.EXTRA_ARCHIVE_PATH))
            Robolectric.buildActivity(MangaPreviewActivity::class.java, privatePreview).setup().use {
                assertFalse(it.get().isFinishing)
                assertTrue(it.get().window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }

            val folders = openPanel<FavoritePathStore.Item>(R.id.btnFavoritePaths, "favoritePathAdapter")
            assertEquals(setOf(ordinary, hidden), folders.map { it.directory }.toSet())
            val folderAdapter = ReflectionHelpers.getField<Any>(panels, "favoritePathAdapter")
            val openFolder = ReflectionHelpers.getField<(FavoritePathStore.Item) -> Unit>(folderAdapter, "onItemClick")
            openFolder(folders.single { it.directory == ordinary })
            awaitDirectoryLoad(activity)
            assertFalse(PrivacySessionManager.isUnlocked)
            assertEquals(ordinary.path, activity.currentPathForTest)
            openFolder(folders.single { it.directory == hidden })
            assertEquals(ordinary.path, activity.currentPathForTest)
            assertNull(PrivacySessionManager.consumePendingNormalRestorePath())
            assertEquals(2, FavoriteComicStore.items(context).size)
            assertEquals(2, ReadingHistoryStore.items(context).size)

            openPanel<FavoritePathStore.Item>(R.id.btnFavoritePaths, "favoritePathAdapter")
            assertTrue(PrivacyStore.addPrivacyDirectory(context, ordinary))
            shadowOf(Looper.getMainLooper()).idle()
            awaitDirectoryLoad(activity)
            assertNull(ReflectionHelpers.getField<Any?>(panels, "favoritePathsPopupWindow"))
            assertEquals(root.path, activity.currentPathForTest)
            assertEquals(emptyList<FavoritePathStore.Item>(),
                openPanel<FavoritePathStore.Item>(R.id.btnFavoritePaths, "favoritePathAdapter"))
            assertEquals(2, FavoritePathStore.items(context).size)

            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            assertTrue(PrivacyStore.removePrivacyDirectory(context, hidden))
            assertTrue(PrivacyStore.removePrivacyDirectory(context, ordinary))
            shadowOf(Looper.getMainLooper()).idle()
            awaitDirectoryLoad(activity)
            assertEquals(PRIVACY_VIRTUAL_ROOT_PATH, activity.currentPathForTest)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tvPrivacyBrowserEmpty).visibility)
            activity.onBackPressedDispatcher.onBackPressed()
            awaitDirectoryLoad(activity)
            assertFalse(PrivacySessionManager.isUnlocked)
            assertEquals(root.path, activity.currentPathForTest)
        } finally { controller.pause().stop().destroy() }
    }

    private fun displayedFiles(list: ListView): List<File> = (0 until list.adapter.count).mapNotNull {
        (list.adapter.getItem(it) as FileItem).file
    }

    private fun clickBrowserRow(list: ListView, file: File) {
        val index = (0 until list.adapter.count).first { (list.adapter.getItem(it) as FileItem).file == file }
        assertTrue(list.performItemClick(View(list.context), index, list.adapter.getItemId(index)))
    }

    private fun isSecure(activity: MainActivity): Boolean =
        activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test
    fun deniedPermissionKeepsSavedPathAndShowsPermissionMessageWithEmptyRows() {
        val storageRoot = temporaryFolder.newFolder("storage")
        val current = File(storageRoot, "current").apply {
            mkdir()
            File(this, "visible.txt").writeText("page")
        }
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        preferences.edit().putString("current_path", current.absolutePath)
            .putBoolean("storage_permission_prompted", true).apply()
        ShadowManageExternalStorage.allowed = true
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            val list = activity.findViewById<ListView>(R.id.listFiles)
            assertTrue(list.adapter.count > 0)

            ShadowManageExternalStorage.allowed = false
            invokeLoadCurrentDirectory(activity)
            assertEquals(activity.getString(R.string.storage_permission_required),
                activity.findViewById<EditText>(R.id.etPath).text.toString())
            assertEquals(0, list.adapter.count)
            assertEquals(current.absolutePath, preferences.getString("current_path", null))
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    @Config(sdk = [33])
    fun invalidCurrentDirectoryFallsBackToRootAndUpdatesPathField() {
        val storageRoot = temporaryFolder.newFolder("storage")
        File(storageRoot, "visible.txt").writeText("page")
        val current = File(storageRoot, "current").apply {
            mkdir()
            File(this, "child.txt").writeText("page")
            File(this, "child2.txt").writeText("page")
        }
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        preferences.edit().putString("current_path", current.absolutePath)
            .putBoolean("storage_permission_prompted", true).apply()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertEquals(3, activity.findViewById<ListView>(R.id.listFiles).adapter.count)
            assertEquals(current.absolutePath,
                activity.findViewById<EditText>(R.id.etPath).text.toString())

            activity.currentPathForTest = File(storageRoot, "missing").absolutePath
            invokeLoadCurrentDirectory(activity)
            awaitDirectoryLoad(activity)

            assertEquals(storageRoot.absolutePath, activity.currentPathForTest)
            assertEquals(storageRoot.absolutePath,
                activity.findViewById<EditText>(R.id.etPath).text.toString())
            assertEquals(storageRoot.absolutePath, preferences.getString("current_path", null))
            assertEquals(2, activity.findViewById<ListView>(R.id.listFiles).adapter.count)
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun externalCenterTargetCannotNavigateOutsideSharedStorageRoot() {
        val storageRoot = temporaryFolder.newFolder("storage")
        val privateDirectory = File(
            RuntimeEnvironment.getApplication().filesDir,
            "p8-private-fixture"
        ).apply { mkdirs() }
        File(privateDirectory, "private.txt").writeText("private")
        val siblingDirectory = File(temporaryFolder.root, "storage-private").apply { mkdirs() }
        File(siblingDirectory, "private.txt").writeText("private")
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        preferences.edit()
            .putString("current_path", storageRoot.absolutePath)
            .putBoolean("storage_permission_prompted", true)
            .apply()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)

            listOf(
                File(privateDirectory, "private.txt").absolutePath,
                File(siblingDirectory, "private.txt").absolutePath,
                File(storageRoot, "../${siblingDirectory.name}/private.txt").path
            ).forEach { targetPath ->
                deliverCenterTarget(activity, targetPath)
                awaitDirectoryLoad(activity)
                assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
                assertEquals(
                    storageRoot.canonicalPath,
                    File(activity.currentPathForTest).canonicalPath
                )
            }
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertEquals(
                storageRoot.canonicalPath,
                File(activity.currentPathForTest).canonicalPath
            )
        } finally {
            controller.pause().stop().destroy()
            privateDirectory.deleteRecursively()
            siblingDirectory.deleteRecursively()
        }
    }

    @Test
    fun externalCenterTargetInsideSharedStorageRemainsSupported() {
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        preferences
            .edit()
            .remove("current_path")
            .putBoolean("storage_permission_prompted", true)
            .apply()

        var targetDirectory: File? = null
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            awaitDirectoryLoad(activity)
            val storageRoot = File(activity.currentPathForTest).apply { mkdirs() }
            val createdTargetDirectory = File(storageRoot, "P8_Comics").apply { mkdirs() }
            targetDirectory = createdTargetDirectory
            val targetFile = File(createdTargetDirectory, "comic.cbz").apply { writeText("fixture") }

            deliverCenterTarget(activity, targetFile.absolutePath)
            awaitDirectoryLoad(activity)

            assertEquals(
                createdTargetDirectory.canonicalPath,
                File(activity.currentPathForTest).canonicalPath
            )
        } finally {
            controller.pause().stop().destroy()
            targetDirectory?.deleteRecursively()
        }
    }

    @Test
    fun coldStartCenterTargetCannotNavigateToAppPrivateDirectory() {
        val storageRoot = temporaryFolder.newFolder("storage")
        val appContext = RuntimeEnvironment.getApplication()
        val privateDirectory = File(appContext.filesDir, "p8-cold-start-private").apply { mkdirs() }
        File(privateDirectory, "private.txt").writeText("private")
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        appContext.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("current_path", storageRoot.absolutePath)
            .putBoolean("storage_permission_prompted", true)
            .apply()

        val launchIntent = Intent(appContext, MainActivity::class.java).putExtra(
            MainActivity.EXTRA_CENTER_TARGET_PATH,
            File(privateDirectory, "private.txt").absolutePath
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
            assertEquals(storageRoot.canonicalPath, File(activity.currentPathForTest).canonicalPath)
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertEquals(storageRoot.canonicalPath, File(activity.currentPathForTest).canonicalPath)
        } finally {
            controller.pause().stop().destroy()
            privateDirectory.deleteRecursively()
        }
    }

    @Test
    fun savedPathFromEarlierExternalIntentCannotRestoreAppPrivateDirectory() {
        val appContext = RuntimeEnvironment.getApplication()
        val privateDirectory = File(appContext.filesDir, "p8-saved-private").apply { mkdirs() }
        File(privateDirectory, "private.txt").writeText("private")
        appContext.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("current_path", privateDirectory.absolutePath)
            .putBoolean("storage_permission_prompted", true)
            .apply()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertTrue(
                File(activity.currentPathForTest).canonicalPath != privateDirectory.canonicalPath
            )
        } finally {
            controller.pause().stop().destroy()
            privateDirectory.deleteRecursively()
        }
    }

    private fun deliverCenterTarget(activity: MainActivity, targetPath: String) {
        MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java).apply {
            isAccessible = true
        }.invoke(
            activity,
            Intent().putExtra(MainActivity.EXTRA_CENTER_TARGET_PATH, targetPath)
        )
    }

    @Test
    fun returningToParentRestoresAnchorPositionAndPixelOffset() {
        val storageRoot = temporaryFolder.newFolder("storage")
        val parent = File(storageRoot, "parent").apply { mkdir() }
        val current = File(parent, "current").apply { mkdir() }
        repeat(30) { File(parent, "page%02d.txt".format(it)).writeText("page") }
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        preferences.edit().putString("current_path", current.absolutePath)
            .putBoolean("storage_permission_prompted", true).apply()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            val list = activity.findViewById<ListView>(R.id.listFiles)
            list.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 800, 500)
            activity.directoryScrollStateCacheForTest.save(
                FileListScrollState(parent.absolutePath, 3, -17,
                    File(parent, "page12.txt").absolutePath, false))
            activity.findViewById<View>(R.id.btnBack).performClick()
            awaitDirectoryLoad(activity)
            // Robolectric lays rows out at zero; inspect the offset requested by the Activity.
            val requestedTop = activity.requestedScrollTopForTest
            assertEquals(-17, requestedTop)
            list.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 800, 500)
            shadowOf(Looper.getMainLooper()).idle()
            list.layout(0, 0, 800, 500)
            assertEquals(parent.absolutePath, preferences.getString("current_path", null))
            assertEquals(14, list.firstVisiblePosition)
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun activityRecreationRestoresCurrentDirectoryAndScrollAnchor() {
        val storageRoot = temporaryFolder.newFolder("storage")
        val current = File(storageRoot, "current").apply {
            mkdir()
            repeat(30) { File(this, "page%02d.txt".format(it)).writeText("page") }
        }
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        preferences.edit().putString("current_path", current.absolutePath)
            .putBoolean("storage_permission_prompted", true).apply()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val originalActivity = controller.get()
            assertTrue(originalActivity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(originalActivity)
            val originalList = originalActivity.findViewById<ListView>(R.id.listFiles)
            originalList.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
            originalList.layout(0, 0, 800, 500)
            originalList.setSelectionFromTop(9, -23)
            shadowOf(Looper.getMainLooper()).idle()
            originalList.layout(0, 0, 800, 500)
            assertEquals(9, originalList.firstVisiblePosition)
            val expectedAnchorPath = checkNotNull(
                (originalList.adapter.getItem(9) as FileItem).file?.absolutePath
            )

            controller.recreate()

            val recreatedActivity = controller.get()
            assertTrue("configuration recreation must replace the Activity",
                originalActivity !== recreatedActivity)
            awaitDirectoryLoad(recreatedActivity)
            val recreatedList = recreatedActivity.findViewById<ListView>(R.id.listFiles)
            recreatedList.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
            recreatedList.layout(0, 0, 800, 500)
            shadowOf(Looper.getMainLooper()).idle()
            recreatedList.layout(0, 0, 800, 500)

            assertEquals(current.absolutePath,
                recreatedActivity.findViewById<EditText>(R.id.etPath).text.toString())
            assertEquals(9, recreatedList.firstVisiblePosition)
            assertEquals(expectedAnchorPath,
                (recreatedList.adapter.getItem(recreatedList.firstVisiblePosition) as FileItem)
                    .file?.absolutePath)
        } finally {
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    private fun awaitDirectoryLoad(activity: MainActivity) {
        val barrier = CountDownLatch(1)
        activity.directoryLoadExecutorForTest.execute { barrier.countDown() }
        assertTrue(barrier.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun invokeLoadCurrentDirectory(activity: MainActivity) {
        activity.loadCurrentDirectoryForTest()
    }

    @Test
    fun topBackButtonReturnsToParentDirectory() {
        val storageRoot = temporaryFolder.newFolder("storage")
        val parentDirectory = File(storageRoot, "parent").apply { mkdir() }
        val currentDirectory = File(parentDirectory, "current").apply { mkdir() }
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())

        val application = RuntimeEnvironment.getApplication()
        val preferences = application.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        preferences.edit()
            .putString("current_path", currentDirectory.absolutePath)
            .putBoolean("storage_permission_prompted", true)
            .apply()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            activity.findViewById<View>(R.id.btnBack).performClick()

            assertEquals(
                parentDirectory.absolutePath,
                preferences.getString("current_path", null)
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun ordinarySidePanelsRequireValidContractsAndIsolateUnlockedState() {
        val root = temporaryFolder.newFolder("storage_ordinary_panel_${System.nanoTime()}")
        val ordinaryDir = File(root, "ordinary").apply { check(mkdir()) }
        val hiddenDir = File(root, "hidden").apply { check(mkdir()) }
        val ordinaryBook = File(ordinaryDir, "pub.cbz").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        val privateBook = File(hiddenDir, "priv.cbz").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        assertTrue(PrivacyStore.addPrivacyDirectory(context, hiddenDir))

        val share = com.example.comiclab.core.nas.NasShareProfile("s1", "NAS", "127.0.0.1", "comics", "u", false)
        val missingEntry = com.example.comiclab.core.nas.NasDirectoryEntry("missing.cbz", "sub/missing.cbz", false, 64L, 1_700_000_000_000L)
        val missingCache = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(
            com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(context.cacheDir),
            share,
            missingEntry
        ).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04))
            com.example.comiclab.core.nas.NasCachedArchiveStore.prepareForReading(context, this, share, missingEntry, downloaded = true)
        }

        ReadingHistoryStore.record(context, ordinaryBook)
        ReadingHistoryStore.record(context, privateBook)
        ReadingHistoryStore.record(context, missingCache)
        FavoriteComicStore.record(context, ordinaryBook)
        FavoriteComicStore.record(context, privateBook)
        FavoriteComicStore.record(context, missingCache)
        assertTrue(missingCache.delete())
        FavoritePathStore.record(context, ordinaryDir)
        FavoritePathStore.record(context, hiddenDir)

        assertTrue(
            context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
                .putString("current_path", root.path)
                .putBoolean("storage_permission_prompted", true)
                .commit()
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            val panels = ReflectionHelpers.getField<SidePanelController>(activity, "sidePanelController")

            // 1. Missing required parameters or isSourceValid() == false refuses to open panel.
            panels.showReadingHistoryPanel(ordinaryOnly = true)
            panels.showFavoriteComicsPanel(ordinaryOnly = true)
            panels.showFavoritePathsPanel(ordinaryOnly = true)
            assertNull(ReflectionHelpers.getField<Any?>(panels, "readingHistoryAdapter"))
            assertNull(ReflectionHelpers.getField<Any?>(panels, "favoriteComicAdapter"))
            assertNull(ReflectionHelpers.getField<Any?>(panels, "favoritePathAdapter"))

            panels.showReadingHistoryPanel(
                ordinaryOnly = true,
                ordinaryItems = ReadingHistoryStore.items(context),
                isSourceValid = { false },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = {},
                isOrdinaryProgressAvailable = { true }
            )
            assertNull(ReflectionHelpers.getField<Any?>(panels, "readingHistoryAdapter"))
            assertFalse(activity.findViewById<View>(R.id.readingHistoryScrim).visibility == View.VISIBLE)

            // 2. While PrivacySessionManager.isUnlocked == true, ordinaryOnly panels filter out private items
            //    and clear only verified ordinary items using FLAG_SECURE windows, preserving private store records.
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectoryLoad(activity)
            assertTrue(PrivacySessionManager.isUnlocked)

            var historyChangedCount = 0
            val mixedHistory = ReadingHistoryStore.items(context)
            panels.showReadingHistoryPanel(
                ordinaryOnly = true,
                ordinaryItems = mixedHistory,
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { historyChangedCount++ },
                isOrdinaryProgressAvailable = { true }
            )
            val historyPanel = checkNotNull(ShadowDialog.getLatestDialog())
            assertTrue(historyPanel.isShowing)
            assertTrue(checkNotNull(historyPanel.window).attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            val historyAdapter = ReflectionHelpers.getField<Any>(panels, "readingHistoryAdapter")
            val shownHistory = ReflectionHelpers.getField<List<ReadingHistoryStore.Item>>(historyAdapter, "items")
            assertEquals(setOf(ordinaryBook, missingCache), shownHistory.map { it.file }.toSet())

            assertTrue(historyPanel.findViewById<View>(R.id.btnClearReadingHistory).performClick())
            val historyConfirm = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(checkNotNull(historyConfirm.window).attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertTrue(historyConfirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, historyChangedCount)
            assertEquals(listOf(privateBook), ReadingHistoryStore.items(context).map { it.file })

            // Lock closes protected panel & clear confirmation immediately.
            var favChangedCount = 0
            panels.showFavoriteComicsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoriteComicStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { favChangedCount++ },
                isOrdinaryProgressAvailable = { true }
            )
            val favPanel = checkNotNull(ShadowDialog.getLatestDialog())
            val favAdapter = ReflectionHelpers.getField<Any>(panels, "favoriteComicAdapter")
            val shownFavs = ReflectionHelpers.getField<List<FavoriteComicStore.Item>>(favAdapter, "items")
            assertEquals(setOf(ordinaryBook, missingCache), shownFavs.map { it.file }.toSet())
            assertTrue(favPanel.findViewById<View>(R.id.btnClearFavoriteComics).performClick())
            val favConfirm = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(favConfirm.isShowing)
            PrivacySessionManager.lock()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(favConfirm.isShowing)
            assertFalse(favPanel.isShowing)
            assertEquals(3, FavoriteComicStore.items(context).size)

            // Re-unlock and clear FavoriteComics & FavoritePaths in ordinaryOnly mode.
            controller.pause().resume()
            awaitDirectoryLoad(activity)
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectoryLoad(activity)
            panels.showFavoriteComicsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoriteComicStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { favChangedCount++ },
                isOrdinaryProgressAvailable = { true }
            )
            val favPanel2 = checkNotNull(ShadowDialog.getLatestDialog())
            assertTrue(favPanel2.findViewById<View>(R.id.btnClearFavoriteComics).performClick())
            assertTrue((ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(privateBook), FavoriteComicStore.items(context).map { it.file })

            var pathChangedCount = 0
            panels.showFavoritePathsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoritePathStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryDataChanged = { pathChangedCount++ }
            )
            val pathPanel = checkNotNull(ShadowDialog.getLatestDialog())
            val pathAdapter = ReflectionHelpers.getField<Any>(panels, "favoritePathAdapter")
            val shownPaths = ReflectionHelpers.getField<List<FavoritePathStore.Item>>(pathAdapter, "items")
            assertEquals(listOf(ordinaryDir), shownPaths.map { it.directory })
            assertTrue(pathPanel.findViewById<View>(R.id.btnClearFavoritePaths).performClick())
            assertTrue((ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, pathChangedCount)
            assertEquals(listOf(hiddenDir), FavoritePathStore.items(context).map { it.directory })
        } finally {
            controller.pause().stop().destroy()
            ReadingHistoryStore.clear(context)
            FavoriteComicStore.clear(context)
            FavoritePathStore.clear(context)
            PrivacyStore.privacyDirectories(context).forEach { PrivacyStore.removePrivacyDirectory(context, File(it)) }
            com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(context.cacheDir).deleteRecursively()
        }
    }

    @Test
    fun ordinarySidePanelsCoalesceMutationsDismissalsAndProtectNewPanels() {
        val root = temporaryFolder.newFolder("storage_coalesce_${System.nanoTime()}")
        val bookA = File(root, "a.cbz").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        val bookB = File(root, "b.cbz").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        val dirA = File(root, "dirA").apply { check(mkdir()) }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()

        ReadingHistoryStore.record(context, bookA)
        ReadingHistoryStore.record(context, bookB)
        FavoriteComicStore.record(context, bookA)
        FavoriteComicStore.record(context, bookB)
        FavoritePathStore.record(context, dirA)

        assertTrue(
            context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
                .putString("current_path", root.path)
                .putBoolean("storage_permission_prompted", true)
                .commit()
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            val panels = ReflectionHelpers.getField<SidePanelController>(activity, "sidePanelController")

            // 1. Closing History PopupWindow without mutations notifies once.
            var histChanges = 0
            panels.showReadingHistoryPanel(
                ordinaryOnly = true,
                ordinaryItems = ReadingHistoryStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { histChanges++ },
                isOrdinaryProgressAvailable = { true }
            )
            val popupA = checkNotNull(ReflectionHelpers.getField<android.widget.PopupWindow?>(panels, "readingHistoryPopupWindow"))
            popupA.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, histChanges)

            // 2. Opening History, deleting one non-last item, then dismissing merges into a single notification.
            var histCoalesced = 0
            panels.showReadingHistoryPanel(
                ordinaryOnly = true,
                ordinaryItems = ReadingHistoryStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { histCoalesced++ },
                isOrdinaryProgressAvailable = { true }
            )
            val histAdapter = ReflectionHelpers.getField<Any>(panels, "readingHistoryAdapter")
            val histItem = ReflectionHelpers.getField<List<ReadingHistoryStore.Item>>(histAdapter, "items").first()
            ReflectionHelpers.callInstanceMethod<Unit>(
                histAdapter,
                "removeItem",
                ReflectionHelpers.ClassParameter.from(ReadingHistoryStore.Item::class.java, histItem)
            )
            assertEquals(1, histCoalesced)
            panels.dismissSidePanels()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, histCoalesced)

            // 3. Replacing FavoriteComics PopupWindow with FavoritePaths PopupWindow: stale dismiss listener
            //    from the replaced PopupWindow must neither close FavoritePaths nor re-trigger its dismissal.
            var comicReplacedChanges = 0
            var pathKeepChanges = 0
            panels.showFavoriteComicsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoriteComicStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { comicReplacedChanges++ },
                isOrdinaryProgressAvailable = { true }
            )
            val oldPopup = checkNotNull(ReflectionHelpers.getField<android.widget.PopupWindow?>(panels, "favoriteComicsPopupWindow"))
            val oldDismissListener = ReflectionHelpers.getField<android.widget.PopupWindow.OnDismissListener>(oldPopup, "mOnDismissListener")

            panels.showFavoritePathsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoritePathStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryDataChanged = { pathKeepChanges++ }
            )
            val newPopup = checkNotNull(ReflectionHelpers.getField<android.widget.PopupWindow?>(panels, "favoritePathsPopupWindow"))
            assertTrue(newPopup.isShowing)
            val changesAfterReplace = comicReplacedChanges

            oldDismissListener.onDismiss()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(newPopup.isShowing)
            assertEquals(changesAfterReplace, comicReplacedChanges)
            assertEquals(0, pathKeepChanges)

            // Same coalescing & ProtectedPanel dismissal check while unlocked.
            panels.dismissSidePanels()
            assertEquals(1, pathKeepChanges)
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectoryLoad(activity)
            var protectedHistChanges = 0
            panels.showReadingHistoryPanel(
                ordinaryOnly = true,
                ordinaryItems = ReadingHistoryStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { protectedHistChanges++ },
                isOrdinaryProgressAvailable = { true }
            )
            checkNotNull(ShadowDialog.getLatestDialog()).dismiss()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, protectedHistChanges)
        } finally {
            controller.pause().stop().destroy()
            ReadingHistoryStore.clear(context)
            FavoriteComicStore.clear(context)
            FavoritePathStore.clear(context)
        }
    }

    @Test
    fun ordinarySidePanelsVerifyAcceptedClicksAndCloseOnFailedDeleteOrClear() {
        val root = temporaryFolder.newFolder("storage_click_fail_${System.nanoTime()}")
        val folderA = File(root, "folderA").apply { check(mkdir()) }
        val book = File(folderA, "comic.cbz").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()

        ReadingHistoryStore.record(context, book)
        FavoriteComicStore.record(context, book)
        FavoritePathStore.record(context, folderA)

        assertTrue(
            context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
                .putString("current_path", root.path)
                .putBoolean("storage_permission_prompted", true)
                .commit()
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            awaitDirectoryLoad(activity)
            val panels = ReflectionHelpers.getField<SidePanelController>(activity, "sidePanelController")

            // 1. Accepted history click closes panel and delivers callback WITHOUT close-refresh cancelling it.
            val clickedHistory = mutableListOf<File>()
            val jumpedHistory = mutableListOf<File>()
            var historyRefreshCount = 0
            panels.showReadingHistoryPanel(
                ordinaryOnly = true,
                ordinaryItems = ReadingHistoryStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = { clickedHistory.add(it.file) },
                onOrdinaryJumpToPath = { jumpedHistory.add(it.file) },
                onOrdinaryDataChanged = { historyRefreshCount++ },
                isOrdinaryProgressAvailable = { true }
            )
            val histAdapter = ReflectionHelpers.getField<Any>(panels, "readingHistoryAdapter")
            val onHistClick = ReflectionHelpers.getField<(ReadingHistoryStore.Item) -> Unit>(histAdapter, "onItemClick")
            val histSnapshot = ReflectionHelpers.getField<List<ReadingHistoryStore.Item>>(histAdapter, "items")
            onHistClick(histSnapshot.single())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(book), clickedHistory)
            assertEquals(0, historyRefreshCount)

            // 2. Accepted FavoriteComic jump-to-path delivers distinct jump callback without close-refresh.
            var favJumpRefresh = 0
            panels.showFavoriteComicsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoriteComicStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = { jumpedHistory.add(it.file) },
                onOrdinaryDataChanged = { favJumpRefresh++ },
                isOrdinaryProgressAvailable = { true }
            )
            val favAdapter = ReflectionHelpers.getField<Any>(panels, "favoriteComicAdapter")
            val onFavJump = ReflectionHelpers.getField<(FavoriteComicStore.Item) -> Unit>(favAdapter, "onJumpToPath")
            onFavJump(ReflectionHelpers.getField<List<FavoriteComicStore.Item>>(favAdapter, "items").single())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(book), jumpedHistory)
            assertEquals(0, favJumpRefresh)

            // 3. Accepted FavoritePath click delivers directory callback without close-refresh.
            val clickedPaths = mutableListOf<File>()
            var pathRefresh = 0
            panels.showFavoritePathsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoritePathStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = { clickedPaths.add(it.directory) },
                onOrdinaryDataChanged = { pathRefresh++ }
            )
            val pathAdapter = ReflectionHelpers.getField<Any>(panels, "favoritePathAdapter")
            val onPathClick = ReflectionHelpers.getField<(FavoritePathStore.Item) -> Unit>(pathAdapter, "onItemClick")
            onPathClick(ReflectionHelpers.getField<List<FavoritePathStore.Item>>(pathAdapter, "items").single())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(folderA), clickedPaths)
            assertEquals(0, pathRefresh)

            // 4. Failed Clear (target file is replaced before confirmation) shows Toast, closes stale panel, refreshes host.
            var failedClearRefresh = 0
            panels.showFavoriteComicsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoriteComicStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { failedClearRefresh++ },
                isOrdinaryProgressAvailable = { true }
            )
            shadowOf(Looper.getMainLooper()).idle()
            val popup = checkNotNull(ReflectionHelpers.getField<android.widget.PopupWindow?>(panels, "favoriteComicsPopupWindow"))
            val btnClear = popup.contentView.findViewById<View>(R.id.btnClearFavoriteComics)
            assertTrue(btnClear.performClick())
            val confirmDialog = ShadowDialog.getLatestDialog() as AlertDialog
            book.writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x01, 0x02))
            org.robolectric.shadows.ShadowToast.reset()
            assertTrue(confirmDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(popup.isShowing)
            assertEquals(1, failedClearRefresh)
            assertEquals(
                context.getString(R.string.home_item_removed_retry),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
            )
            assertEquals(1, FavoriteComicStore.items(context).size)

            // 5. Partial Clear (bookA intact, book modified externally) removes bookA, keeps book, reports exact counts.
            val bookA = File(root, "bookA.cbz").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
            val bookB = File(root, "bookB.cbz").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
            FavoriteComicStore.clear(context)
            assertEquals(FavoriteComicStore.RecordResult.ADDED, FavoriteComicStore.record(context, bookA))
            assertEquals(FavoriteComicStore.RecordResult.ADDED, FavoriteComicStore.record(context, bookB))
            var partialClearRefresh = 0
            panels.showFavoriteComicsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoriteComicStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { partialClearRefresh++ },
                isOrdinaryProgressAvailable = { true }
            )
            shadowOf(Looper.getMainLooper()).idle()
            val partialPopup = checkNotNull(ReflectionHelpers.getField<android.widget.PopupWindow?>(panels, "favoriteComicsPopupWindow"))
            assertTrue(partialPopup.contentView.findViewById<View>(R.id.btnClearFavoriteComics).performClick())
            val partialConfirm = ShadowDialog.getLatestDialog() as AlertDialog
            bookB.writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x09, 0x09))
            org.robolectric.shadows.ShadowToast.reset()
            assertTrue(partialConfirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(partialPopup.isShowing)
            assertEquals(1, partialClearRefresh)
            assertEquals(
                context.getString(R.string.ordinary_clear_partial, 1, 1),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
            )
            assertEquals(listOf(bookB.absolutePath), FavoriteComicStore.items(context).map { it.file.absolutePath })

            // 6. Corrupted store before confirmation reports read failure and preserves raw storage.
            var readFailedRefresh = 0
            panels.showFavoriteComicsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoriteComicStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = { readFailedRefresh++ },
                isOrdinaryProgressAvailable = { true }
            )
            shadowOf(Looper.getMainLooper()).idle()
            val corruptPopup = checkNotNull(ReflectionHelpers.getField<android.widget.PopupWindow?>(panels, "favoriteComicsPopupWindow"))
            assertTrue(corruptPopup.contentView.findViewById<View>(R.id.btnClearFavoriteComics).performClick())
            val corruptConfirm = ShadowDialog.getLatestDialog() as AlertDialog
            context.getSharedPreferences("favorite_comic_prefs", Context.MODE_PRIVATE).edit()
                .putString("favorite_comics", "{corrupted").commit()
            org.robolectric.shadows.ShadowToast.reset()
            assertTrue(corruptConfirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(corruptPopup.isShowing)
            assertEquals(1, readFailedRefresh)
            assertEquals(
                context.getString(R.string.favorite_comics_read_failed),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
            )
            assertEquals(
                "{corrupted",
                context.getSharedPreferences("favorite_comic_prefs", Context.MODE_PRIVATE)
                    .getString("favorite_comics", null)
            )

            // 7. Partial Clear for reading history and favorite paths report exact counts too.
            ReadingHistoryStore.clear(context)
            ReadingHistoryStore.record(context, bookA)
            ReadingHistoryStore.record(context, bookB)
            panels.showReadingHistoryPanel(
                ordinaryOnly = true,
                ordinaryItems = ReadingHistoryStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryJumpToPath = {},
                onOrdinaryDataChanged = {},
                isOrdinaryProgressAvailable = { true }
            )
            shadowOf(Looper.getMainLooper()).idle()
            val historyPopup = checkNotNull(ReflectionHelpers.getField<android.widget.PopupWindow?>(panels, "readingHistoryPopupWindow"))
            assertTrue(historyPopup.contentView.findViewById<View>(R.id.btnClearReadingHistory).performClick())
            val historyConfirm = ShadowDialog.getLatestDialog() as AlertDialog
            bookB.writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x07, 0x07, 0x07))
            org.robolectric.shadows.ShadowToast.reset()
            assertTrue(historyConfirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                context.getString(R.string.ordinary_clear_partial, 1, 1),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
            )
            assertEquals(listOf(bookB.absolutePath), ReadingHistoryStore.items(context).map { it.file.absolutePath })

            val folderB = File(root, "folderB").apply { check(mkdir()) }
            FavoritePathStore.clear(context)
            assertEquals(FavoritePathStore.RecordResult.ADDED, FavoritePathStore.record(context, folderA))
            assertEquals(FavoritePathStore.RecordResult.ADDED, FavoritePathStore.record(context, folderB))
            panels.showFavoritePathsPanel(
                ordinaryOnly = true,
                ordinaryItems = FavoritePathStore.items(context),
                isSourceValid = { true },
                onOrdinaryItemClick = {},
                onOrdinaryDataChanged = {}
            )
            shadowOf(Looper.getMainLooper()).idle()
            val pathPopup = checkNotNull(ReflectionHelpers.getField<android.widget.PopupWindow?>(panels, "favoritePathsPopupWindow"))
            assertTrue(pathPopup.contentView.findViewById<View>(R.id.btnClearFavoritePaths).performClick())
            val pathConfirm = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(folderB.delete())
            org.robolectric.shadows.ShadowToast.reset()
            assertTrue(pathConfirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                context.getString(R.string.ordinary_clear_partial, 1, 1),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
            )
            assertEquals(listOf(folderB.absolutePath), FavoritePathStore.storedDirectoryPaths(context).toList())
        } finally {
            controller.pause().stop().destroy()
            ReadingHistoryStore.clear(context)
            FavoriteComicStore.clear(context)
            FavoritePathStore.clear(context)
            PrivacyStore.privacyDirectories(context).forEach { PrivacyStore.removePrivacyDirectory(context, File(it)) }
        }
    }

    @Test
    fun centerTargetIsConsumedOnceClearedFromIntentAndNeverReplayedOnRecreate() {
        val root = temporaryFolder.newFolder("storage_center_once_${System.nanoTime()}")
        val targetDir = File(root, "seriesA").apply { check(mkdir()) }
        val otherDir = File(root, "seriesB").apply { check(mkdir()) }
        val targetBook = File(targetDir, "book1.cbz").apply { writeText("fixture") }
        val privateDir = File(root, "hidden").apply { check(mkdir()) }
        val privateBook = File(privateDir, "secret.cbz").apply { writeText("fixture") }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDir))
        com.example.comiclab.core.nas.NasShareStore.setNasEnabled(context, true)
        context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
            .putString("current_path", otherDir.path)
            .putBoolean("storage_permission_prompted", true)
            .commit()

        try {
            val launchIntent = Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_CENTER_TARGET_PATH, targetBook.path)
            val controller = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
            try {
                val activity = controller.get()
                awaitDirectoryLoad(activity)
                assertEquals(targetDir.path, activity.currentPathForTest)
                assertFalse(activity.intent.hasExtra(MainActivity.EXTRA_CENTER_TARGET_PATH))
                assertFalse(activity.intent.hasExtra(MainActivity.EXTRA_CENTER_TARGET_PRIVACY_EPOCH))
                assertNull(ReflectionHelpers.getField<String?>(activity, "pendingCenterTargetPath"))

                // Switch to NAS and recreate; old center target must not hijack back to LOCAL.
                assertTrue(activity.findViewById<View>(R.id.btnSourceNas).performClick())
                controller.recreate()
                val recreated = controller.get()
                assertTrue(recreated.findViewById<View>(R.id.btnSourceNas).isSelected)
                assertEquals(View.VISIBLE, recreated.findViewById<View>(R.id.nasEmptyState).visibility)
                assertNull(ReflectionHelpers.getField<String?>(recreated, "pendingCenterTargetPath"))

                // Rejected target while on NAS clears Intent extras & does not replay across recreate.
                val rejectedIntent = Intent(context, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_CENTER_TARGET_PATH, privateBook.path)
                    .putExtra(MainActivity.EXTRA_CENTER_TARGET_PRIVACY_EPOCH, 987654L)
                controller.newIntent(rejectedIntent)
                assertFalse(recreated.intent.hasExtra(MainActivity.EXTRA_CENTER_TARGET_PATH))
                assertFalse(recreated.intent.hasExtra(MainActivity.EXTRA_CENTER_TARGET_PRIVACY_EPOCH))
                assertTrue(recreated.findViewById<View>(R.id.btnSourceNas).isSelected)
                controller.recreate()
                val afterRejectedRecreate = controller.get()
                assertTrue(afterRejectedRecreate.findViewById<View>(R.id.btnSourceNas).isSelected)
                org.junit.Assert.assertNotEquals(privateDir.path, afterRejectedRecreate.currentPathForTest)
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            PrivacyStore.privacyDirectories(context).forEach { PrivacyStore.removePrivacyDirectory(context, File(it)) }
            com.example.comiclab.core.nas.NasShareStore.setNasEnabled(context, false)
        }
    }

    @Test
    fun ungrantedPendingCenterTargetSurvivesRecreateOnlyForOrdinaryTargets() {
        val root = temporaryFolder.newFolder("storage_center_perm_${System.nanoTime()}")
        val targetDir = File(root, "ordinaryDir").apply { check(mkdir()) }
        val ordinaryBook = File(targetDir, "book1.cbz").apply { writeText("fixture") }
        val privateDir = File(root, "privateDir").apply { check(mkdir()) }
        val privateBook = File(privateDir, "secret.cbz").apply { writeText("fixture") }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDir))
        context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
            .putString("current_path", root.path)
            .putBoolean("storage_permission_prompted", true)
            .commit()

        try {
            // 1. Ordinary center target survives recreate while ungranted, then navigates once permission returns.
            ShadowManageExternalStorage.allowed = false
            val ordinaryIntent = Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_CENTER_TARGET_PATH, ordinaryBook.path)
            val ordinaryController = Robolectric.buildActivity(MainActivity::class.java, ordinaryIntent).setup()
            try {
                val activity = ordinaryController.get()
                assertFalse(activity.intent.hasExtra(MainActivity.EXTRA_CENTER_TARGET_PATH))
                assertEquals(ordinaryBook.path, ReflectionHelpers.getField<String?>(activity, "pendingCenterTargetPath"))

                ordinaryController.recreate()
                val recreated = ordinaryController.get()
                assertEquals(ordinaryBook.path, ReflectionHelpers.getField<String?>(recreated, "pendingCenterTargetPath"))
                assertNull(ReflectionHelpers.getField<Long?>(recreated, "pendingCenterTargetPrivacyEpoch"))

                ShadowManageExternalStorage.allowed = true
                ordinaryController.pause().resume()
                awaitDirectoryLoad(recreated)
                assertEquals(targetDir.path, recreated.currentPathForTest)
                assertNull(ReflectionHelpers.getField<String?>(recreated, "pendingCenterTargetPath"))
            } finally {
                ordinaryController.pause().stop().destroy()
            }

            // 2. Private/epoch target while ungranted is rejected immediately and never persisted in saved state.
            context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
                .putString("current_path", root.path)
                .commit()
            ShadowManageExternalStorage.allowed = false
            val privateIntent = Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_CENTER_TARGET_PATH, privateBook.path)
                .putExtra(MainActivity.EXTRA_CENTER_TARGET_PRIVACY_EPOCH, 123L)
            val privateController = Robolectric.buildActivity(MainActivity::class.java, privateIntent).setup()
            try {
                val activity = privateController.get()
                assertNull(ReflectionHelpers.getField<String?>(activity, "pendingCenterTargetPath"))
                assertNull(ReflectionHelpers.getField<Long?>(activity, "pendingCenterTargetPrivacyEpoch"))

                val savedBundle = android.os.Bundle()
                privateController.pause().stop().saveInstanceState(savedBundle)
                assertNull(savedBundle.getString("pending_center_target_path"))
                privateController.destroy()

                ShadowManageExternalStorage.allowed = true
                val restoredController = Robolectric.buildActivity(MainActivity::class.java, null).setup(savedBundle)
                try {
                    val restored = restoredController.get()
                    awaitDirectoryLoad(restored)
                    assertEquals(root.path, restored.currentPathForTest)
                } finally {
                    restoredController.pause().stop().destroy()
                }
            } finally {
                PrivacySessionManager.lock()
            }
        } finally {
            ShadowManageExternalStorage.allowed = true
            PrivacyStore.privacyDirectories(context).forEach { PrivacyStore.removePrivacyDirectory(context, File(it)) }
        }
    }

    @Test
    fun hiddenLocalPageRejectsAsyncCallbacksInvalidatesMarksAndProtectsSavedPath() {
        val root = temporaryFolder.newFolder("storage_hidden_local_${System.nanoTime()}")
        val initialDir = File(root, "initial").apply { check(mkdir()) }
        val otherDir = File(root, "other").apply { check(mkdir()) }
        val subFolder = File(initialDir, "soonHidden").apply { check(mkdir()) }
        File(subFolder, "book.cbz").writeText("fixture")
        val keptFolder = File(initialDir, "staysVisible").apply { check(mkdir()) }
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        com.example.comiclab.core.nas.NasShareStore.setNasEnabled(context, true)
        val prefs = context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("current_path", initialDir.path)
            .putBoolean("storage_permission_prompted", true)
            .commit()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            val list = activity.findViewById<ListView>(R.id.listFiles)
            val etPath = activity.findViewById<EditText>(R.id.etPath)
            assertTrue(displayedFiles(list).contains(subFolder))

            // 1. Direct controller test: stale Loaded / PermissionRequired / childCount callbacks arriving after
            //    leaving LOCAL are dropped before mutating path/UI/callbacks.
            val staleItems = mutableListOf<FileItem>()
            var resolvedPathApplied: String? = null
            var notifyCount = 0
            var displayedCallbackCount = 0
            var adapterProviderCalls = 0
            var localPageActive = true
            var dropOnSecondActiveRead = false
            val isolatedExecutor = java.util.concurrent.ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                java.util.concurrent.LinkedBlockingQueue()
            )
            val isolatedCountExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val realAdapter = ReflectionHelpers.getField<com.example.comiclab.ui.browser.FileListAdapter>(
                    activity,
                    "fileListAdapter"
                )
                val fakeGen = java.util.concurrent.atomic.AtomicInteger(0)
                val directoryController = com.example.comiclab.ui.browser.DirectoryBrowserController(
                    storageRootPath = root.path,
                    loadDispatcher = com.example.comiclab.core.concurrent.LatestTaskDispatcher(isolatedExecutor),
                    childCountExecutor = isolatedCountExecutor,
                    loadGeneration = fakeGen,
                    childCountCache = ReflectionHelpers.getField(activity, "directoryChildCountCache"),
                    scrollStateCache = com.example.comiclab.ui.browser.DirectoryScrollStateCache(),
                    pendingChildPaths = java.util.Collections.synchronizedSet(hashSetOf()),
                    context = activity
                )
                val fakeListView = ListView(activity)
                fakeListView.adapter = realAdapter
                val etMirror = EditText(activity).apply { setText("NAS://marker") }
                val refreshController = com.example.comiclab.ui.browser.refresh.DirectoryRefreshController(
                    activity = activity,
                    directoryBrowserController = directoryController,
                    directoryLoadGeneration = fakeGen,
                    sortOrderProvider = { com.example.comiclab.ui.browser.DirectorySortOrder.NAME_ASC },
                    listViewOrNull = { fakeListView },
                    fileListAdapterProvider = {
                        adapterProviderCalls++
                        realAdapter
                    },
                    pathInputProvider = { etMirror },
                    fileItems = staleItems,
                    currentPathProvider = { initialDir.path },
                    applyResolvedPath = { resolvedPathApplied = it },
                    notifyListChanged = { notifyCount++ },
                    onDirectoryDisplayed = { displayedCallbackCount++ },
                    isLocalPageActive = {
                        val active = localPageActive
                        if (dropOnSecondActiveRead) {
                            localPageActive = false
                        }
                        active
                    }
                )

                // Async Loaded callback arrives on UI thread AFTER user already switched off LOCAL.
                refreshController.loadCurrentDirectory()
                isolatedExecutor.submit {}.get(5, TimeUnit.SECONDS)
                localPageActive = false
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(resolvedPathApplied)
                assertEquals(0, notifyCount)
                assertEquals(0, displayedCallbackCount)
                assertEquals(0, adapterProviderCalls)
                assertTrue(staleItems.isEmpty())
                assertEquals("NAS://marker", etMirror.text.toString())

                // Synchronous PermissionRequired callback rejected if page deactivated before commit.
                localPageActive = true
                dropOnSecondActiveRead = true
                ShadowManageExternalStorage.allowed = false
                refreshController.loadCurrentDirectory()
                ShadowManageExternalStorage.allowed = true
                dropOnSecondActiveRead = false
                assertEquals("NAS://marker", etMirror.text.toString())
                assertEquals(0, notifyCount)
                assertEquals(0, displayedCallbackCount)

                // Also verify child count callback posted to UI thread is ignored once hidden.
                localPageActive = true
                refreshController.requestDirectoryChildCount(keptFolder)
                isolatedCountExecutor.submit {}.get(5, TimeUnit.SECONDS)
                localPageActive = false
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, adapterProviderCalls)
            } finally {
                ShadowManageExternalStorage.allowed = true
                isolatedExecutor.shutdownNow()
                isolatedCountExecutor.shutdownNow()
            }

            // 2. Switching to NAS protects KEY_CURRENT_PATH and defers privacy mark invalidation until return.
            assertTrue(activity.findViewById<View>(R.id.btnSourceNas).performClick())
            val nasPathText = etPath.text.toString()
            val generation = ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicInteger>(
                activity,
                "directoryLoadGeneration"
            )
            val genOnNas = generation.get()

            assertTrue(PrivacyStore.addPrivacyDirectory(context, subFolder))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(genOnNas, generation.get())
            assertEquals(nasPathText, etPath.text.toString())
            assertTrue(ReflectionHelpers.getField<Boolean>(activity, "localDirectoryInvalidatedWhileHidden"))

            // Paused while on NAS with changed in-memory path must not overwrite KEY_CURRENT_PATH.
            activity.currentPathForTest = otherDir.path
            controller.pause()
            assertEquals(initialDir.path, prefs.getString("current_path", null))
            controller.resume()

            // Return to LOCAL must trigger reload with updated marks & preserve initialDir.
            activity.currentPathForTest = initialDir.path
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertTrue(generation.get() > genOnNas)
            assertFalse(ReflectionHelpers.getField<Boolean>(activity, "localDirectoryInvalidatedWhileHidden"))
            assertFalse(displayedFiles(list).contains(subFolder))
            assertTrue(displayedFiles(list).contains(keptFolder))
        } finally {
            controller.pause().stop().destroy()
            PrivacyStore.privacyDirectories(context).forEach { PrivacyStore.removePrivacyDirectory(context, File(it)) }
            com.example.comiclab.core.nas.NasShareStore.setNasEnabled(context, false)
        }
    }

    @Test
    fun safePrivacyDrawHoldsProtectionWhilePausedAndRecoversOnResumeOrPermissionDenied() {
        val root = temporaryFolder.newFolder("storage_safe_draw_${System.nanoTime()}")
        val privateDir = File(root, "privateBox").apply { check(mkdir()) }
        File(privateDir, "secret.cbz").writeText("fixture")
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDir))
        com.example.comiclab.core.nas.NasShareStore.setNasEnabled(context, true)
        context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
            .putString("current_path", root.path)
            .putBoolean("storage_permission_prompted", true)
            .commit()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            fun isSecureWindow(): Boolean =
                activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0

            // 1. Exit privacy directly to NAS, pause BEFORE pre-draw completes, verify FLAG_SECURE held,
            //    then resume -> pre-draw + idle clears FLAG_SECURE.
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectoryLoad(activity)
            assertTrue(isSecureWindow())

            assertTrue(activity.findViewById<View>(R.id.btnSourceNas).performClick())
            assertTrue(ReflectionHelpers.getField<Boolean>(activity, "waitingForSafePrivacyDraw"))
            assertFalse(ReflectionHelpers.getField<Boolean>(activity, "replacingPrivateBrowser"))
            assertTrue(isSecureWindow())

            controller.pause()
            assertFalse(ReflectionHelpers.getField<Boolean>(activity, "safePrivacyDrawScheduled"))
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(ReflectionHelpers.getField<Boolean>(activity, "waitingForSafePrivacyDraw"))
            assertTrue(isSecureWindow())

            controller.resume()
            assertTrue(ReflectionHelpers.getField<Boolean>(activity, "safePrivacyDrawScheduled"))
            assertTrue(isSecureWindow())
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(ReflectionHelpers.getField<Boolean>(activity, "waitingForSafePrivacyDraw"))
            assertFalse(isSecureWindow())

            // 2. Permission revoked in privacy mode recovers via permission-required view safe pre-draw.
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectoryLoad(activity)
            assertTrue(isSecureWindow())

            ShadowManageExternalStorage.allowed = false
            controller.pause().resume()
            assertTrue(isSecureWindow())
            assertEquals(
                context.getString(R.string.storage_permission_required),
                activity.findViewById<EditText>(R.id.etPath).text.toString()
            )
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(ReflectionHelpers.getField<Boolean>(activity, "waitingForSafePrivacyDraw"))
            assertFalse(isSecureWindow())
        } finally {
            ShadowManageExternalStorage.allowed = true
            PrivacySessionManager.lock()
            controller.pause().stop().destroy()
            PrivacyStore.privacyDirectories(context).forEach { PrivacyStore.removePrivacyDirectory(context, File(it)) }
            com.example.comiclab.core.nas.NasShareStore.setNasEnabled(context, false)
        }
    }

    @Test
    fun coldStartOnLocalSkipsNasCacheSummaryUntilSwitchingToNas() {
        val root = temporaryFolder.newFolder("storage_cold_nas_skip_${System.nanoTime()}")
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val context = RuntimeEnvironment.getApplication()
        com.example.comiclab.core.nas.NasShareStore.setNasEnabled(context, true)
        context.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE).edit()
            .putString("current_path", root.path)
            .putBoolean("storage_permission_prompted", true)
            .commit()

        val share = com.example.comiclab.core.nas.NasShareProfile("cold-share", "NAS", "127.0.0.1", "comics", "u", false)
        val entry = com.example.comiclab.core.nas.NasDirectoryEntry("book.cbz", "book.cbz", false, 64L, 1_700_000_000_000L)
        val cachedFile = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(
            com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(context.cacheDir),
            share,
            entry
        ).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(64) { 1 })
        }

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val cacheButton = activity.findViewById<android.widget.TextView>(R.id.btnNasCacheManagement)
            val emptyCacheButton = activity.findViewById<android.widget.TextView>(R.id.btnNasCacheManagementEmpty)
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
            assertEquals(context.getString(R.string.nas_cache_button_empty), cacheButton.text.toString())
            assertEquals(View.GONE, cacheButton.visibility)
            assertEquals(View.GONE, emptyCacheButton.visibility)

            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectoryLoad(activity)
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).isSelected)
            assertEquals(context.getString(R.string.nas_cache_button_empty), cacheButton.text.toString())
            assertEquals(View.GONE, cacheButton.visibility)
            assertEquals(View.GONE, emptyCacheButton.visibility)

            assertTrue(activity.findViewById<View>(R.id.btnSourceNas).performClick())
            assertTrue(activity.findViewById<View>(R.id.btnSourceNas).isSelected)
            org.junit.Assert.assertNotEquals(
                context.getString(R.string.nas_cache_button_empty),
                cacheButton.text.toString()
            )
            assertEquals(View.VISIBLE, emptyCacheButton.visibility)
        } finally {
            controller.pause().stop().destroy()
            cachedFile.delete()
            com.example.comiclab.core.nas.NasShareStore.setNasEnabled(context, false)
        }
    }
}

@Implements(Environment::class)
class ShadowManageExternalStorage : ShadowEnvironment() {
    companion object {
        var allowed = true
        @Implementation
        @JvmStatic
        fun isExternalStorageManager(): Boolean = allowed
    }
}

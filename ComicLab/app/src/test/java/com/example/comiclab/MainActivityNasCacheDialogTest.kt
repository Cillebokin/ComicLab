package com.example.comiclab

import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(
    sdk = [36],
    shadows = [
        ShadowManageExternalStorage::class,
        MainActivityNasCacheDialogTest.ShadowNasDialogDownloader::class,
        MainActivityNasCacheDialogTest.ShadowNasDialogDirectoryBrowser::class
    ]
)
class MainActivityNasCacheDialogTest {

    @org.junit.Rule
    @JvmField
    val tempFolder = org.junit.rules.TemporaryFolder()

    @org.junit.After
    fun tearDown() {
        NasDialogTestHooks.reset()
        com.example.comiclab.ui.privacy.PrivacySessionManager.lock()
        com.example.comiclab.ui.privacy.PrivacySessionManager.consumePendingNormalRestorePath()
    }

    @Test
    fun sessionPasswordDialogValidatesEmptyInputCleansUpOnCancelAndReplacesSafely() {
        val (profile, _) = setupNasEnv()
        val entry = com.example.comiclab.core.nas.NasDirectoryEntry("book1.cbz", "book1.cbz", false, 512L, 1000L)
        val entry2 = com.example.comiclab.core.nas.NasDirectoryEntry("book2.cbz", "book2.cbz", false, 512L, 2000L)

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedPage", MainActivity.MainPage.NAS)
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedNasProfile", profile)
            org.robolectric.util.ReflectionHelpers.setField(activity, "currentNasRelativePath", "")

            invokeStartNasArchiveDownload(activity, entry, false, null)
            val passwordDialog = checkNotNull(
                org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
            )
            val input = checkNotNull(
                org.robolectric.util.ReflectionHelpers.getField<android.widget.EditText?>(activity, "nasInteractionDialogInput")
            )
            assertTrue(passwordDialog.isShowing)
            assertFalse(input.isSaveEnabled)

            // Empty password keeps dialog open and does not persist session password.
            passwordDialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            assertTrue(passwordDialog.isShowing)
            org.junit.Assert.assertNotNull(input.error)
            org.junit.Assert.assertNull(com.example.comiclab.core.nas.NasShareStore.accessPassword(profile))

            // Replacement wipes previous password text, dismisses old dialog, and tracks only the new dialog.
            input.setText("secret-old-password")
            invokeStartNasArchiveDownload(activity, entry2, false, null)
            shadowOf(Looper.getMainLooper()).idle()
            val secondDialog = checkNotNull(
                org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
            )
            val secondInput = checkNotNull(
                org.robolectric.util.ReflectionHelpers.getField<android.widget.EditText?>(activity, "nasInteractionDialogInput")
            )
            assertFalse(passwordDialog.isShowing)
            org.junit.Assert.assertNotSame(passwordDialog, secondDialog)
            org.junit.Assert.assertEquals("", input.text.toString())
            assertTrue(secondDialog.isShowing)

            // Clicking stale first dialog button must neither touch secondDialog nor save old password.
            passwordDialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            assertTrue(secondDialog.isShowing)
            org.junit.Assert.assertNull(com.example.comiclab.core.nas.NasShareStore.accessPassword(profile))

            // Canceling active dialog clears refs, wipes input, advances generation, and saves nothing.
            val genBeforeCancel = org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasActionGeneration")
            secondInput.setText("secret-second-password")
            secondDialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(secondDialog.isShowing)
            org.junit.Assert.assertEquals("", secondInput.text.toString())
            org.junit.Assert.assertNull(
                org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
            )
            org.junit.Assert.assertNull(
                org.robolectric.util.ReflectionHelpers.getField<android.widget.EditText?>(activity, "nasInteractionDialogInput")
            )
            org.junit.Assert.assertNull(
                org.robolectric.util.ReflectionHelpers.getField<Int?>(activity, "activeNasActionGeneration")
            )
            assertTrue(
                org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasActionGeneration") > genBeforeCancel
            )
            org.junit.Assert.assertNull(com.example.comiclab.core.nas.NasShareStore.accessPassword(profile))
        }
    }

    @Test
    fun allThreeNasDialogTypesInvalidateOnShareDirectorySourceChangeStopDestroyAndDoNotRestore() {
        val (profileA, _) = setupNasEnv()
        val profileB = com.example.comiclab.core.nas.NasShareStore
            .load(RuntimeEnvironment.getApplication())
            .first { it.id == "nasB" }
        val zipBytes = createTinyCbzBytes()
        val entryInSeries = com.example.comiclab.core.nas.NasDirectoryEntry(
            "vol1.cbz",
            "series/vol1.cbz",
            false,
            zipBytes.size.toLong(),
            2000L
        )
        val entryV2 = com.example.comiclab.core.nas.NasDirectoryEntry(
            "vol1.cbz",
            "series/vol1.cbz",
            false,
            zipBytes.size.toLong(),
            3000L
        )
        val dirGenSnapshot: (MainActivity) -> Int = { activity ->
            org.robolectric.util.ReflectionHelpers
                .getField<java.util.concurrent.atomic.AtomicInteger>(activity, "nasDirectoryLoadGeneration")
                .get()
        }

        // Helper to show each of the 3 dialog types cleanly on a fresh controller.
        fun openSessionPasswordDialog(activity: MainActivity): Pair<android.app.AlertDialog, android.widget.EditText> {
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedPage", MainActivity.MainPage.NAS)
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedNasProfile", profileA)
            org.robolectric.util.ReflectionHelpers.setField(activity, "currentNasRelativePath", "series")
            invokeStartNasArchiveDownload(activity, entryInSeries, false, null)
            val dlg = checkNotNull(
                org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
            )
            val edt = checkNotNull(
                org.robolectric.util.ReflectionHelpers.getField<android.widget.EditText?>(activity, "nasInteractionDialogInput")
            )
            edt.setText("ephemeral-pw")
            return dlg to edt
        }

        fun openUpdateConfirmDialog(activity: MainActivity): android.app.AlertDialog {
            val cacheRoot = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(activity.cacheDir)
            val oldFile = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(cacheRoot, profileA, entryInSeries)
            oldFile.parentFile?.mkdirs()
            oldFile.writeBytes(zipBytes)
            com.example.comiclab.core.nas.NasCachedArchiveStore.prepareForReading(
                RuntimeEnvironment.getApplication(),
                oldFile,
                profileA,
                entryInSeries,
                downloaded = false
            )
            com.example.comiclab.core.nas.NasShareStore.setSessionPassword(profileA, "pwA")
            NasDialogTestHooks.onListDirectory = { _, _, _ -> listOf(entryV2) }
            invokeReopenNasArchive(activity, oldFile, true, null)
            awaitNasDirectory(activity)
            val dlg = checkNotNull(
                org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
            )
            NasDialogTestHooks.onListDirectory = null
            return dlg
        }

        fun openRemoteChangedRefreshDialog(activity: MainActivity): android.app.AlertDialog {
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedPage", MainActivity.MainPage.NAS)
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedNasProfile", profileA)
            org.robolectric.util.ReflectionHelpers.setField(activity, "currentNasRelativePath", "series")
            com.example.comiclab.core.nas.NasShareStore.setSessionPassword(profileA, "pwA")
            NasDialogTestHooks.onDownload = {
                throw com.example.comiclab.core.nas.NasShareArchiveDownloader.RemoteVersionChangedException()
            }
            invokeStartNasArchiveDownload(activity, entryInSeries, false, null)
            awaitNasDownload(activity)
            val dlg = checkNotNull(
                org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
            )
            NasDialogTestHooks.onDownload = null
            return dlg
        }

        for (dialogKind in 0..2) {
            // 1. Share change invalidates & stale confirm click does not mutate share password, download, or reload.
            NasDialogTestHooks.reset()
            com.example.comiclab.core.nas.NasShareStore.discardRejectedSessionPassword(profileA, "pwA")
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val dialog = when (dialogKind) {
                    0 -> openSessionPasswordDialog(activity).first
                    1 -> openUpdateConfirmDialog(activity)
                    else -> openRemoteChangedRefreshDialog(activity)
                }
                val positive = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                assertTrue(dialog.isShowing)

                NasDialogTestHooks.onListDirectory = { _, _, _ -> emptyList() }
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "selectNasProfile",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.core.nas.NasShareProfile::class.java,
                        profileB
                    )
                )
                awaitNasDirectory(activity)
                assertFalse(dialog.isShowing)
                org.junit.Assert.assertNull(
                    org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
                )
                val genDirBefore = dirGenSnapshot(activity)
                val dlGenBefore = org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasDownloadGeneration")
                positive.performClick()
                org.junit.Assert.assertEquals(genDirBefore, dirGenSnapshot(activity))
                org.junit.Assert.assertEquals(
                    dlGenBefore,
                    org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasDownloadGeneration")
                )
                if (dialogKind == 0) {
                    org.junit.Assert.assertNull(com.example.comiclab.core.nas.NasShareStore.accessPassword(profileA))
                }
            }

            // 2. goParent (directory navigation) & onStop invalidate dialog; onStart/onResume does NOT restore it.
            NasDialogTestHooks.reset()
            com.example.comiclab.core.nas.NasShareStore.discardRejectedSessionPassword(profileA, "pwA")
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val dialog = when (dialogKind) {
                    0 -> openSessionPasswordDialog(activity).first
                    1 -> openUpdateConfirmDialog(activity)
                    else -> openRemoteChangedRefreshDialog(activity)
                }
                NasDialogTestHooks.onListDirectory = { _, _, _ -> emptyList() }
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "goParent")
                awaitNasDirectory(activity)
                assertFalse(dialog.isShowing)
                org.junit.Assert.assertNull(
                    org.robolectric.util.ReflectionHelpers.getField<Any?>(activity, "pendingNasArchiveReopen")
                )

                // Re-open dialog, then test onStop + resume non-restoration.
                com.example.comiclab.core.nas.NasShareStore.discardRejectedSessionPassword(profileA, "pwA")
                val dialog2 = when (dialogKind) {
                    0 -> openSessionPasswordDialog(activity).first
                    1 -> openUpdateConfirmDialog(activity)
                    else -> openRemoteChangedRefreshDialog(activity)
                }
                assertTrue(dialog2.isShowing)
                controller.pause().stop()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(dialog2.isShowing)
                assertFalse(
                    org.robolectric.util.ReflectionHelpers.getField<Boolean>(activity, "nasActivityForeground")
                )
                org.junit.Assert.assertNull(
                    org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
                )
                controller.start().resume()
                awaitNasDirectory(activity)
                assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)

                // Re-open dialog, then verify switching back to local source dismisses and invalidates.
                com.example.comiclab.core.nas.NasShareStore.discardRejectedSessionPassword(profileA, "pwA")
                val dialog3 = when (dialogKind) {
                    0 -> openSessionPasswordDialog(activity).first
                    1 -> openUpdateConfirmDialog(activity)
                    else -> openRemoteChangedRefreshDialog(activity)
                }
                assertTrue(dialog3.isShowing)
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "selectFileSource",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(MainActivity.MainPage::class.java, MainActivity.MainPage.LOCAL)
                )
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(dialog3.isShowing)
                org.junit.Assert.assertNull(
                    org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
                )
                org.junit.Assert.assertNull(
                    org.robolectric.util.ReflectionHelpers.getField<Any?>(activity, "pendingNasArchiveReopen")
                )
            }

            // 3. onDestroy + savedInstanceState recreation does not restore dialog or password input.
            NasDialogTestHooks.reset()
            com.example.comiclab.core.nas.NasShareStore.discardRejectedSessionPassword(profileA, "pwA")
            val savedBundle = android.os.Bundle()
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val dialog = when (dialogKind) {
                    0 -> openSessionPasswordDialog(activity).first
                    1 -> openUpdateConfirmDialog(activity)
                    else -> openRemoteChangedRefreshDialog(activity)
                }
                assertTrue(dialog.isShowing)
                controller.pause().stop().saveInstanceState(savedBundle).destroy()
                assertFalse(dialog.isShowing)
                org.junit.Assert.assertNull(
                    org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
                )
            }
            Robolectric.buildActivity(MainActivity::class.java, null).setup(savedBundle).use { recreated ->
                val activity = recreated.get()
                assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
                org.junit.Assert.assertNull(
                    org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
                )
                org.junit.Assert.assertNull(
                    org.robolectric.util.ReflectionHelpers.getField<android.widget.EditText?>(activity, "nasInteractionDialogInput")
                )
            }
        }
    }

    @Test
    fun homeReopenHandlesSameAndNewVersionProgressAndNeverFallsBackToPreviewWhenInvalidated() {
        val (profile, localDir) = setupNasEnv()
        val zipBytes = createTinyCbzBytes()
        val entryV1 = com.example.comiclab.core.nas.NasDirectoryEntry("saga.cbz", "saga.cbz", false, zipBytes.size.toLong(), 1000L)
        val entryV2 = com.example.comiclab.core.nas.NasDirectoryEntry("saga.cbz", "saga.cbz", false, zipBytes.size.toLong(), 2000L)

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val cacheRoot = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(activity.cacheDir)
            val fileV1 = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(cacheRoot, profile, entryV1)
            val fileV2 = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(cacheRoot, profile, entryV2)
            fileV1.parentFile?.mkdirs()
            fileV1.writeBytes(zipBytes)
            check(fileV1.setLastModified(1_700_000_000_000L))
            com.example.comiclab.core.nas.NasCachedArchiveStore.prepareForReading(
                RuntimeEnvironment.getApplication(),
                fileV1,
                profile,
                entryV1,
                downloaded = false
            )
            assertTrue(com.example.comiclab.core.store.ReaderProgressStore.prepareSave(activity, fileV1, 5, -10).commit())
            com.example.comiclab.core.nas.NasShareStore.setSessionPassword(profile, "pw")

            // 1. HOME_FAVORITE_OPEN same version -> onHomeReady receives hasSavedProgress = true.
            var sameResult: MainActivity.NasPreparedOpenResult? = null
            NasDialogTestHooks.onListDirectory = { _, _, _ -> listOf(entryV1) }
            NasDialogTestHooks.onDownload = {
                fileV1.parentFile?.mkdirs()
                fileV1.writeBytes(zipBytes)
                fileV1
            }
            invokeReopenNasArchive(
                activity,
                fileV1,
                true,
                MainActivity.NasReopenOptions(
                    origin = MainActivity.NasOpenOrigin.HOME,
                    purpose = MainActivity.NasOpenPurpose.HOME_FAVORITE_OPEN,
                    onHomeReady = { sameResult = it }
                )
            )
            awaitNasDirectory(activity)
            awaitNasDownload(activity)
            org.junit.Assert.assertEquals(
                MainActivity.NasPreparedOpenResult(fileV1, hasSavedProgress = true),
                sameResult
            )

            // 2. HOME_FAVORITE_OPEN new version confirmed -> hasSavedProgress = false.
            var updatedResult: MainActivity.NasPreparedOpenResult? = null
            NasDialogTestHooks.onListDirectory = { _, _, _ -> listOf(entryV2) }
            NasDialogTestHooks.onDownload = {
                fileV2.parentFile?.mkdirs()
                fileV2.writeBytes(zipBytes)
                fileV2
            }
            invokeReopenNasArchive(
                activity,
                fileV1,
                true,
                MainActivity.NasReopenOptions(
                    origin = MainActivity.NasOpenOrigin.HOME,
                    purpose = MainActivity.NasOpenPurpose.HOME_FAVORITE_OPEN,
                    onHomeReady = { updatedResult = it }
                )
            )
            awaitNasDirectory(activity)
            val updateDialog = checkNotNull(
                org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "nasInteractionDialog")
            )
            updateDialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            awaitNasDownload(activity)
            org.junit.Assert.assertEquals(
                MainActivity.NasPreparedOpenResult(fileV2, hasSavedProgress = false),
                updatedResult
            )

            // 3. Invalidated HOME request (via onNewIntent replacement) neither calls onHomeReady nor opens preview.
            val targetBook = File(localDir, "local.cbz").apply { writeBytes(zipBytes) }
            var expiredCalled = false
            val genBefore = org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasActionGeneration") + 1
            org.robolectric.util.ReflectionHelpers.setField(activity, "nasActionGeneration", genBefore)
            val homeReq = MainActivity.NasArchiveOpenRequest(
                actionGeneration = genBefore,
                origin = MainActivity.NasOpenOrigin.HOME,
                purpose = MainActivity.NasOpenPurpose.HOME_FAVORITE_OPEN,
                shareId = profile.id,
                host = profile.host,
                shareName = profile.shareName,
                username = profile.username,
                directory = "",
                relativePath = entryV1.relativePath,
                expectedVersionSizeBytes = entryV1.sizeBytes,
                expectedVersionModifiedAt = entryV1.modifiedAt,
                isNewVersion = false,
                privacyEpoch = null,
                onHomeReady = { expiredCalled = true }
            )
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app).clearNextStartedActivities()
            NasDialogTestHooks.onDownload = {
                activity.runOnUiThread {
                    val intent = android.content.Intent(activity, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_CENTER_TARGET_PATH, targetBook.path)
                    org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                        activity,
                        "onNewIntent",
                        org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                            android.content.Intent::class.java,
                            intent
                        )
                    )
                }
                fileV1
            }
            invokeStartNasArchiveDownload(activity, entryV1, false, homeReq)
            awaitNasDownload(activity)
            assertFalse(expiredCalled)
            org.junit.Assert.assertNull(shadowOf(app).nextStartedActivity)

            // 4. Invalidated HOME request (via onPrivacyBrowserLocked) neither calls onHomeReady nor opens preview.
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedPage", MainActivity.MainPage.NAS)
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedNasProfile", profile)
            org.robolectric.util.ReflectionHelpers.setField(activity, "currentNasRelativePath", "")
            var lockExpiredCalled = false
            val genLock = org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasActionGeneration") + 1
            org.robolectric.util.ReflectionHelpers.setField(activity, "nasActionGeneration", genLock)
            val lockHomeReq = homeReq.copy(actionGeneration = genLock, onHomeReady = { lockExpiredCalled = true })
            shadowOf(app).clearNextStartedActivities()
            NasDialogTestHooks.onDownload = {
                activity.runOnUiThread {
                    org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "onPrivacyBrowserLocked")
                }
                fileV1
            }
            invokeStartNasArchiveDownload(activity, entryV1, false, lockHomeReq)
            awaitNasDownload(activity)
            assertFalse(lockExpiredCalled)
            org.junit.Assert.assertNull(shadowOf(app).nextStartedActivity)

            // 5. Invalidated HOME request (via onStop) neither calls onHomeReady nor opens preview.
            var stopExpiredCalled = false
            val genStop = org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasActionGeneration") + 1
            org.robolectric.util.ReflectionHelpers.setField(activity, "nasActionGeneration", genStop)
            val stopHomeReq = homeReq.copy(actionGeneration = genStop, onHomeReady = { stopExpiredCalled = true })
            shadowOf(app).clearNextStartedActivities()
            NasDialogTestHooks.onDownload = {
                activity.runOnUiThread {
                    controller.pause().stop()
                }
                fileV1
            }
            invokeStartNasArchiveDownload(activity, entryV1, false, stopHomeReq)
            awaitNasDownload(activity)
            assertFalse(stopExpiredCalled)
            org.junit.Assert.assertNull(shadowOf(app).nextStartedActivity)
        }
    }

    @Test
    fun expiredDownloadErrorsDoNotReplaceCurrentUiOrSkipCleanup() {
        val (profile, _) = setupNasEnv()
        val entry = com.example.comiclab.core.nas.NasDirectoryEntry("old.cbz", "old.cbz", false, 100L, 1000L)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            ReflectionHelpers.setField(activity, "selectedPage", MainActivity.MainPage.NAS)
            ReflectionHelpers.setField(activity, "selectedNasProfile", profile)
            com.example.comiclab.core.nas.NasShareStore.setSessionPassword(profile, "fixture")
            fun download(error: Exception, invalidate: Boolean) {
                NasDialogTestHooks.onDownload = {
                    if (invalidate) activity.runOnUiThread {
                        ReflectionHelpers.callInstanceMethod<Unit>(activity, "invalidateNasInteractions")
                    }
                    throw error
                }
                invokeStartNasArchiveDownload(activity, entry, false, null)
                awaitNasDownload(activity)
                assertFalse(ReflectionHelpers.getField(activity, "nasDownloadInProgress"))
                org.junit.Assert.assertNull(ReflectionHelpers.getField<Any?>(activity, "nasDownloadProgressDialog"))
            }
            download(java.io.IOException(), true)
            assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
            download(com.example.comiclab.core.nas.NasShareArchiveDownloader.RemoteVersionChangedException(), true)
            assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
            download(java.io.IOException(), false)
            assertTrue(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
        }
    }

    @Test
    fun mainActivityLogsSanitizedNasDiagnosticsWithoutPathsOrThrowables() {
        val (profile, _) = setupNasEnv()
        val zipBytes = createTinyCbzBytes()
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedPage", MainActivity.MainPage.NAS)
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedNasProfile", profile)
            org.robolectric.util.ReflectionHelpers.setField(activity, "currentNasRelativePath", "")
            com.example.comiclab.core.nas.NasShareStore.setSessionPassword(profile, "top-secret-credential")

            org.robolectric.shadows.ShadowLog.clear()

            // 1. Invalid NAS archive path
            val badEntry = com.example.comiclab.core.nas.NasDirectoryEntry(
                "../evil.cbz",
                "secret-folder/../evil.cbz",
                false,
                100L,
                1000L
            )
            invokeStartNasArchiveDownload(activity, badEntry, false, null)
            ShadowAlertDialog.getLatestAlertDialog()?.dismiss()

            // 2. Download failure with sensitive path and message
            val goodEntry = com.example.comiclab.core.nas.NasDirectoryEntry(
                "secret-book.cbz",
                "private-share/secret-book.cbz",
                false,
                zipBytes.size.toLong(),
                1000L
            )
            NasDialogTestHooks.onDownload = {
                throw java.io.IOException("smb://10.0.0.9/private-share/secret-book.cbz bad-token")
            }
            invokeStartNasArchiveDownload(activity, goodEntry, false, null)
            awaitNasDownload(activity)
            ShadowAlertDialog.getLatestAlertDialog()?.dismiss()
            NasDialogTestHooks.onDownload = null

            // 3. Could not prepare NAS download directory (cacheRoot blocked by regular file)
            val cacheRoot = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(activity.cacheDir)
            cacheRoot.deleteRecursively()
            check(cacheRoot.createNewFile())
            invokeStartNasArchiveDownload(activity, goodEntry, false, null)
            ShadowAlertDialog.getLatestAlertDialog()?.dismiss()

            val logs = org.robolectric.shadows.ShadowLog.getLogsForTag("ComicLabNAS")
            org.junit.Assert.assertEquals(3, logs.size)
            assertTrue(logs[0].msg.startsWith("Invalid NAS archive path ("))
            assertTrue(logs[1].msg.startsWith("NAS archive download failed ("))
            assertTrue(logs[2].msg.startsWith("Could not prepare NAS download directory ("))
            for (item in logs) {
                org.junit.Assert.assertEquals(android.util.Log.ERROR, item.type)
                org.junit.Assert.assertNull(item.throwable)
                assertFalse(item.msg.contains("evil.cbz"))
                assertFalse(item.msg.contains("secret-folder"))
                assertFalse(item.msg.contains("secret-book.cbz"))
                assertFalse(item.msg.contains("private-share"))
                assertFalse(item.msg.contains("10.0.0.9"))
                assertFalse(item.msg.contains("bad-token"))
                assertFalse(item.msg.contains("top-secret-credential"))
            }
        }
    }

    private fun setupNasEnv(): Pair<com.example.comiclab.core.nas.NasShareProfile, File> {
        val app = RuntimeEnvironment.getApplication()
        val root = tempFolder.newFolder("storage_${System.nanoTime()}")
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val localDir = File(root, "ordinary").apply { check(mkdir()) }
        com.example.comiclab.core.nas.NasShareStore.setNasEnabled(app, true)
        val profileA = com.example.comiclab.core.nas.NasShareProfile(
            "nasA", "ShareA", "127.0.0.1", "comics", "userA", false
        )
        val profileB = com.example.comiclab.core.nas.NasShareProfile(
            "nasB", "ShareB", "127.0.0.2", "comicsB", "userB", false
        )
        com.example.comiclab.core.nas.NasShareStore.save(app, profileA, "", rememberPassword = false)
        com.example.comiclab.core.nas.NasShareStore.save(app, profileB, "", rememberPassword = false)
        com.example.comiclab.core.nas.NasShareStore.setActiveShare(app, profileA.id)
        assertTrue(
            app.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("current_path", localDir.path)
                .putBoolean("storage_permission_prompted", true)
                .commit()
        )
        return profileA to localDir
    }

    private fun createTinyCbzBytes(): ByteArray {
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("001.png"))
            zip.write(byteArrayOf(1, 2, 3, 4))
            zip.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun invokeReopenNasArchive(
        activity: MainActivity,
        file: File,
        openArchive: Boolean,
        openOptions: MainActivity.NasReopenOptions?
    ) {
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "reopenNasArchive",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(File::class.java, file),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, openArchive),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(MainActivity.NasReopenOptions::class.java, openOptions)
        )
    }

    private fun invokeStartNasArchiveDownload(
        activity: MainActivity,
        entry: com.example.comiclab.core.nas.NasDirectoryEntry,
        saveToLocal: Boolean,
        openRequest: MainActivity.NasArchiveOpenRequest?
    ) {
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "startNasArchiveDownload",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                com.example.comiclab.core.nas.NasDirectoryEntry::class.java,
                entry
            ),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, saveToLocal),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                MainActivity.NasArchiveOpenRequest::class.java,
                openRequest
            )
        )
    }

    private fun awaitNasDirectory(activity: MainActivity) {
        val pending = org.robolectric.util.ReflectionHelpers.getField<java.util.concurrent.Future<*>?>(
            activity,
            "nasDirectoryRequest"
        )
        pending?.get(10, java.util.concurrent.TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitNasDownload(activity: MainActivity) {
        val executor = org.robolectric.util.ReflectionHelpers.getField<java.util.concurrent.ExecutorService>(
            activity,
            "nasDownloadExecutor"
        )
        executor.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    internal object NasDialogTestHooks {
        var onListDirectory: (
            (
                profile: com.example.comiclab.core.nas.NasShareProfile,
                password: String,
                relativePath: String
            ) -> List<com.example.comiclab.core.nas.NasDirectoryEntry>
        )? = null
        var onDownload: (() -> File)? = null

        fun reset() {
            onListDirectory = null
            onDownload = null
        }
    }

    @org.robolectric.annotation.Implements(com.example.comiclab.core.nas.NasShareArchiveDownloader::class)
    internal class ShadowNasDialogDownloader {
        @org.robolectric.annotation.RealObject
        internal lateinit var realObject: com.example.comiclab.core.nas.NasShareArchiveDownloader

        @org.robolectric.annotation.Implementation
        @JvmName("download")
        internal fun download(
            profile: com.example.comiclab.core.nas.NasShareProfile,
            password: String,
            entry: com.example.comiclab.core.nas.NasDirectoryEntry,
            destination: File,
            cancellation: com.example.comiclab.core.nas.NasDownloadCancellation,
            cleanupRoot: File?,
            replaceExisting: Boolean,
            publicParts: com.example.comiclab.core.nas.NasPublicDownloadPartJournal?,
            onProgress: kotlin.jvm.functions.Function2<Long, Long, Unit>
        ): File {
            val hook = NasDialogTestHooks.onDownload
            if (hook != null) {
                return hook()
            }
            return org.robolectric.shadow.api.Shadow.directlyOn<File, com.example.comiclab.core.nas.NasShareArchiveDownloader>(
                realObject,
                com.example.comiclab.core.nas.NasShareArchiveDownloader::class.java,
                "download",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.core.nas.NasShareProfile::class.java,
                    profile
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, password),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.core.nas.NasDirectoryEntry::class.java,
                    entry
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(File::class.java, destination),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.core.nas.NasDownloadCancellation::class.java,
                    cancellation
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(File::class.java, cleanupRoot),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, replaceExisting),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.core.nas.NasPublicDownloadPartJournal::class.java,
                    publicParts
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(kotlin.jvm.functions.Function2::class.java, onProgress)
            )
        }
    }

    @org.robolectric.annotation.Implements(com.example.comiclab.core.nas.NasShareDirectoryBrowser::class)
    internal class ShadowNasDialogDirectoryBrowser {
        @org.robolectric.annotation.RealObject
        internal lateinit var realObject: com.example.comiclab.core.nas.NasShareDirectoryBrowser

        @org.robolectric.annotation.Implementation
        @JvmName("list")
        internal fun list(
            profile: com.example.comiclab.core.nas.NasShareProfile,
            password: String,
            relativePath: String
        ): List<com.example.comiclab.core.nas.NasDirectoryEntry> {
            val hook = NasDialogTestHooks.onListDirectory
            if (hook != null) {
                return hook(profile, password, relativePath)
            }
            return org.robolectric.shadow.api.Shadow.directlyOn<
                List<com.example.comiclab.core.nas.NasDirectoryEntry>,
                com.example.comiclab.core.nas.NasShareDirectoryBrowser
            >(
                realObject,
                com.example.comiclab.core.nas.NasShareDirectoryBrowser::class.java,
                "list",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    com.example.comiclab.core.nas.NasShareProfile::class.java,
                    profile
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, password),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, relativePath)
            )
        }
    }

    @Test
    fun selectingCachedArchiveDefersConfirmationUntilPickerDismissalFinishes() {
        val application = RuntimeEnvironment.getApplication()
        application.getSharedPreferences("saf_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("storage_permission_prompted", true)
            .apply()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val archive = File(activity.cacheDir, "nas-comics/${"a".repeat(64)}/comic.zip")
            .apply {
                parentFile?.mkdirs()
                writeText("comic")
            }

        try {
            MainActivity::class.java.getDeclaredMethod("showNasCachedArchivePickerDialog")
                .apply { isAccessible = true }
                .invoke(activity)
            val picker = checkNotNull(ShadowAlertDialog.getLatestAlertDialog())

            picker.listView.performItemClick(
                picker.listView.getChildAt(0),
                0,
                picker.listView.adapter.getItemId(0)
            )

            assertFalse(picker.isShowing)
            assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
            assertTrue(archive.isFile)

            shadowOf(Looper.getMainLooper()).idle()

            val confirmation = checkNotNull(ShadowAlertDialog.getLatestAlertDialog())
            assertTrue(confirmation.isShowing)
            assertTrue(archive.isFile)
            confirmation.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            assertTrue(archive.isFile)
        } finally {
            controller.pause().stop().destroy()
            File(activity.cacheDir, "nas-comics").deleteRecursively()
        }
    }
}

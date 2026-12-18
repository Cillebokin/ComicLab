package com.example.comiclab

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.descendants
import com.example.comiclab.core.nas.NasShareStore
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.core.transfer.FileOperationProgress
import com.example.comiclab.ui.browser.model.FileItem
import com.example.comiclab.ui.browser.transfer.FileTransferMode
import com.example.comiclab.ui.browser.transfer.FileTransferWorkflowController
import com.example.comiclab.ui.privacy.PatternLockView
import com.example.comiclab.ui.privacy.PrivacyAccessGuard.PRIVACY_VIRTUAL_ROOT_PATH
import com.example.comiclab.ui.privacy.PrivacyAuthDialogController
import com.example.comiclab.ui.privacy.PrivacyPullDownLayout
import com.example.comiclab.ui.privacy.PrivacySessionManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowView
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ShadowManageExternalStorage::class])
class PrivacyEntryRobolectricTest {
    @get:Rule val folder = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val pin = "012345"
    private val pattern = listOf(0, 1, 2, 5)
    private val otherPattern = listOf(0, 3, 6, 7)
    private val settingsIntent get() = Intent(app, SettingsActivity::class.java)
        .putExtra(SettingsActivity.EXTRA_SETTINGS_SECTION, SettingsActivity.SETTINGS_SECTION_PRIVACY)

    @After fun resetPrivacy() {
        ShadowManageExternalStorage.allowed = true
        PrivacySessionManager.lock()
        PrivacySessionManager.consumePendingNormalRestorePath()
    }

    @Test fun settingsShowsAnIndependentPrivacySectionAndLockClosesCredentialDialog() {
        Robolectric.buildActivity(SettingsActivity::class.java, settingsIntent).setup().use { controller ->
            val activity = controller.get()
            val setup = activity.findViewById<View>(R.id.btnPrivacySetupCredentials)
            assertTrue(setup.isShown)
            assertTrue(setup.performClick())
            val dialog = authDialog()
            assertTrue(isSecure(activity.window))
            assertTrue(isSecure(checkNotNull(dialog.window)))
            PrivacySessionManager.lock()
            assertFalse(dialog.isShowing)
            assertFalse(isSecure(activity.window))
            assertEquals(PrivacyStore.CredentialState.UNINITIALIZED, PrivacyStore.credentialState(app))
        }
    }

    @Test fun pinAcceptsImeDigitsWithoutAddingAppHapticFeedback() {
        Robolectric.buildActivity(SettingsActivity::class.java, settingsIntent).setup().use { controller ->
            controller.get().findViewById<View>(R.id.btnPrivacySetupCredentials).performClick()
            val input = authDialog().findViewById<EditText>(R.id.inputPrivacyPin)
            assertTrue(input.hasFocus())

            val connection = checkNotNull(input.onCreateInputConnection(EditorInfo()))
            assertEquals(-1, hapticAfter(input) { assertTrue(connection.commitText("1", 1)) })
            assertEquals(-1, hapticAfter(input) { assertTrue(connection.commitText("2", 1)) })
            assertEquals("12", input.text.toString())
        }
    }

    @Test fun patternProvidesHapticFeedbackOnlyWhenSelectingNewNodes() = withPatternView { _, view ->
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, hapticAfter(view) {
            withTouch(MotionEvent.ACTION_DOWN, 50f, 50f, view::onTouchEvent)
        })
        assertEquals(-1, hapticAfter(view) {
            withTouch(MotionEvent.ACTION_MOVE, 50f, 80f, view::onTouchEvent)
        })
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, hapticAfter(view) {
            withTouch(MotionEvent.ACTION_MOVE, 150f, 50f, view::onTouchEvent)
        })
        assertEquals(-1, hapticAfter(view) {
            withTouch(MotionEvent.ACTION_MOVE, 50f, 50f, view::onTouchEvent)
        })
    }

    @Test fun settingPatternReservesSpaceForStatusBeforeAnErrorAppears() = withPatternView { activity, _ ->
        val message = authDialog().findViewById<TextView>(R.id.tvPrivacyCredentialMessage)
        val initialHeight = measureCredentialContent(message)
        draw(pattern.take(3))
        assertEquals(activity.getString(R.string.privacy_pattern_length), status())
        assertEquals(initialHeight, measureCredentialContent(message))
    }

    @Test
    @Config(qualifiers = "en-rUS")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun verifyingPatternKeepsHeightAcrossShortAndWrappedStatusMessages() {
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        withMain(root()) { activity ->
            assertTrue(pull(activity))
            awaitAuth(activity)
            val message = authDialog().findViewById<TextView>(R.id.tvPrivacyCredentialMessage)
            message.setTextSize(TypedValue.COMPLEX_UNIT_PX, message.textSize * 1.6f)
            val initialHeight = measureCredentialContent(message)

            authDialog().findViewById<PatternLockView>(R.id.privacyPattern).onPatternComplete(otherPattern)
            assertEquals(activity.getString(R.string.privacy_checking), status())
            assertEquals(initialHeight, measureCredentialContent(message))
            awaitAuth(activity)
            assertEquals(activity.getString(R.string.privacy_wrong_credential), status())
            assertEquals(initialHeight, measureCredentialContent(message))

            message.setText(R.string.privacy_credentials_write_failed)
            assertEquals(initialHeight, measureCredentialContent(message))
            assertTrue(message.lineCount >= 2)
        }
    }

    @Test
    @Config(shadows = [HapticCountingViewShadow::class])
    fun patternSpacesFeedbackForEveryNewNodeInOneBatchedMove() = withPatternView { _, view ->
        val ticks = Shadow.extract<HapticCountingViewShadow>(view).clockTicks
        var completed = emptyList<Int>()
        view.onPatternComplete = { completed = it }
        withTouch(MotionEvent.ACTION_DOWN, 50f, 50f, view::onTouchEvent)
        withTouch(MotionEvent.ACTION_MOVE, 250f, 50f) { event ->
            event.addBatch(event.eventTime + 1, 250f, 150f, 1f, 1f, 0)
            view.onTouchEvent(event)
        }
        withTouch(MotionEvent.ACTION_UP, 250f, 150f, view::onTouchEvent)

        assertTrue(completed.isEmpty())
        assertEquals(1, ticks.size)
        shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
        assertEquals(listOf(0, 1, 2, 5), completed)
        assertEquals(completed.size, ticks.size)
        assertTrue(ticks.zipWithNext().all { (first, second) -> second - first >= 35 })
    }

    @Test
    @Config(shadows = [HapticCountingViewShadow::class])
    fun patternDiscardsPendingFeedbackOnCancelAndLock() = withPatternView { _, view ->
        val ticks = Shadow.extract<HapticCountingViewShadow>(view).clockTicks
        val main = shadowOf(Looper.getMainLooper())
        withTouch(MotionEvent.ACTION_DOWN, 50f, 50f, view::onTouchEvent)
        withTouch(MotionEvent.ACTION_MOVE, 250f, 50f, view::onTouchEvent)
        withTouch(MotionEvent.ACTION_CANCEL, 250f, 50f, view::onTouchEvent)

        main.idleFor(350, TimeUnit.MILLISECONDS)
        assertEquals(1, ticks.size)

        var completed = false
        view.onPatternComplete = { completed = true }
        withTouch(MotionEvent.ACTION_DOWN, 50f, 50f, view::onTouchEvent)
        withTouch(MotionEvent.ACTION_MOVE, 250f, 50f, view::onTouchEvent)
        withTouch(MotionEvent.ACTION_UP, 250f, 150f, view::onTouchEvent)
        PrivacySessionManager.lock()

        main.idleFor(350, TimeUnit.MILLISECONDS)
        assertEquals(2, ticks.size)
        assertFalse(completed)
    }

    @Test
    @Config(shadows = [HapticCountingViewShadow::class])
    fun firstSetupShowsProgressImmediatelyAndPublishesAfterPendingTicks() = withPatternView { activity, _ ->
        draw(pattern)
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(350, TimeUnit.MILLISECONDS)
        val confirmation = authDialog()
        val view = confirmation.findViewById<PatternLockView>(R.id.privacyPattern)
        val ticks = Shadow.extract<HapticCountingViewShadow>(view).clockTicks

        draw(pattern)
        assertEquals(1, ticks.size)
        assertEquals(activity.getString(R.string.privacy_checking), status())
        val nextTick = holdPendingHapticTick(view)
        awaitAuth(activity)
        assertTrue(confirmation.isShowing)
        assertEquals(PrivacyStore.CredentialState.UNINITIALIZED, PrivacyStore.credentialState(app))
        assertEquals(1, ticks.size)

        view.post(nextTick)
        main.idleFor(350, TimeUnit.MILLISECONDS)
        awaitAuth(activity)
        assertEquals(4, ticks.size)
        assertFalse(confirmation.isShowing)
        assertEquals(PrivacyStore.CredentialState.READY, PrivacyStore.credentialState(app))
        assertEquals(activity.getString(R.string.privacy_credentials_ready),
            activity.findViewById<TextView>(R.id.tvPrivacyCredentialState).text.toString())
    }

    @Test
    @Config(shadows = [HapticCountingViewShadow::class])
    fun lockDuringFirstSetupDiscardsPreparedCredentialsBeforeTheyCanBeWritten() = withPatternView { activity, _ ->
        draw(pattern)
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(350, TimeUnit.MILLISECONDS)
        val confirmation = authDialog()
        val view = confirmation.findViewById<PatternLockView>(R.id.privacyPattern)
        val ticks = Shadow.extract<HapticCountingViewShadow>(view).clockTicks

        draw(pattern)
        assertEquals(activity.getString(R.string.privacy_checking), status())
        val nextTick = holdPendingHapticTick(view)
        awaitAuth(activity)
        view.post(nextTick)
        PrivacySessionManager.lock()
        main.idleFor(350, TimeUnit.MILLISECONDS)
        awaitAuth(activity)

        assertEquals(1, ticks.size)
        assertFalse(confirmation.isShowing)
        assertEquals(PrivacyStore.CredentialState.UNINITIALIZED, PrivacyStore.credentialState(app))
    }

    @Test fun hidingFirstSetupDiscardsCredentialsAlreadyWaitingForFeedback() {
        assertHiddenSetupAllowsRetry(preparationAlreadyDelivered = true)
    }

    @Test fun hidingAndRestoringFirstSetupDiscardsTheLatePreparationResult() {
        assertHiddenSetupAllowsRetry(preparationAlreadyDelivered = false)
    }

    private fun assertHiddenSetupAllowsRetry(preparationAlreadyDelivered: Boolean) = withPatternView { activity, _ ->
        val main = shadowOf(Looper.getMainLooper())
        draw(pattern)
        main.idleFor(350, TimeUnit.MILLISECONDS)
        val confirmation = authDialog()
        val view = confirmation.findViewById<PatternLockView>(R.id.privacyPattern)
        draw(pattern)
        val pendingTick = holdPendingHapticTick(view)
        if (preparationAlreadyDelivered) awaitAuth(activity) else awaitAuthWorker(activity)

        val attachment = ReflectionHelpers.getField<Any>(view, "mAttachInfo")
        ReflectionHelpers.setField(attachment, "mWindowVisibility", View.GONE)
        assertTrue(confirmation.isShowing)
        if (preparationAlreadyDelivered) {
            pendingTick.run()
            repeat(2) { awaitAuth(activity) }
        } else {
            view.postDelayed(pendingTick, 100)
            view.dispatchWindowVisibilityChanged(View.GONE)
        }
        ReflectionHelpers.setField(attachment, "mWindowVisibility", View.VISIBLE)
        view.dispatchWindowVisibilityChanged(View.VISIBLE)
        if (!preparationAlreadyDelivered) {
            main.idleFor(350, TimeUnit.MILLISECONDS)
            repeat(2) { awaitAuth(activity) }
        }

        assertEquals(PrivacyStore.CredentialState.UNINITIALIZED, PrivacyStore.credentialState(app))
        assertTrue(confirmation.isShowing)
        assertTrue(view.isEnabled)

        draw(pattern)
        main.idleFor(350, TimeUnit.MILLISECONDS)
        repeat(2) { awaitAuth(activity) }
        assertEquals(PrivacyStore.CredentialState.READY, PrivacyStore.credentialState(app))
        assertFalse(confirmation.isShowing)
    }

    @Test fun setupAndCredentialChangesRequireConfirmationAndTheCurrentCredential() {
        Robolectric.buildActivity(SettingsActivity::class.java, settingsIntent).setup().use { controller ->
            val activity = controller.get()
            activity.findViewById<View>(R.id.btnPrivacySetupCredentials).performClick()
            initializeFromDialogs(activity)
            assertTrue(activity.findViewById<View>(R.id.btnPrivacyChangePin).isShown)
            assertTrue(activity.findViewById<View>(R.id.btnPrivacyChangePattern).isShown)
            assertTrue(activity.findViewById<View>(R.id.tvPrivacyResetHelp).isShown)

            activity.findViewById<View>(R.id.btnPrivacyChangePin).performClick()
            awaitAuth(activity)
            typePin("999999")
            awaitAuth(activity)
            assertEquals(activity.getString(R.string.privacy_wrong_credential), status())
            typePin(pin)
            awaitAuth(activity)
            typePin("654321")
            typePin("654321")
            awaitAuth(activity)
            assertEquals(PrivacyStore.VerifyResult.SUCCESS, PrivacyStore.verifyPin(app, "654321"))

            activity.findViewById<View>(R.id.btnPrivacyChangePattern).performClick()
            awaitAuth(activity)
            draw(pattern)
            awaitAuth(activity)
            draw(otherPattern)
            draw(otherPattern)
            awaitAuth(activity)
            assertEquals(PrivacyStore.VerifyResult.SUCCESS, PrivacyStore.verifyPattern(app, otherPattern))
            assertFalse(PrivacySessionManager.isUnlocked)
        }
    }

    @Test fun recoverableSettingsUsesPinAndCorruptedSettingsOffersNoResetAction() {
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        val prefs = app.getSharedPreferences("privacy_prefs", 0)
        assertTrue(prefs.edit().remove("pattern_hash").commit())
        Robolectric.buildActivity(SettingsActivity::class.java, settingsIntent).setup().use { controller ->
            val activity = controller.get()
            assertFalse(activity.findViewById<View>(R.id.btnPrivacySetupCredentials).isShown)
            val repair = activity.findViewById<View>(R.id.btnPrivacyRepairPattern)
            assertTrue(repair.isShown)
            repair.performClick()
            awaitAuth(activity)
            typePin(pin)
            awaitAuth(activity)
            draw(otherPattern)
            draw(otherPattern)
            awaitAuth(activity)
            assertFalse(repair.isShown)
            assertTrue(activity.findViewById<View>(R.id.btnPrivacyChangePattern).isShown)
            assertFalse(PrivacySessionManager.isUnlocked)
        }
        assertTrue(prefs.edit().remove("pin_hash").commit())
        Robolectric.buildActivity(SettingsActivity::class.java, settingsIntent).setup().use { controller ->
            val activity = controller.get()
            for (id in listOf(R.id.btnPrivacySetupCredentials, R.id.btnPrivacyRepairPattern,
                R.id.btnPrivacyChangePin, R.id.btnPrivacyChangePattern)) {
                assertFalse(activity.findViewById<View>(id).isShown)
            }
            assertEquals(activity.getString(R.string.privacy_credentials_corrupted),
                activity.findViewById<TextView>(R.id.tvPrivacyCredentialState).text.toString())
        }
        withMain(root()) { activity ->
            assertTrue(pull(activity))
            val blocked = authDialog()
            assertEquals(activity.getString(R.string.privacy_credentials_corrupted),
                blocked.findViewById<TextView>(android.R.id.message).text.toString())
            assertNull(blocked.findViewById<View>(R.id.inputPrivacyPin))
            assertFalse(PrivacySessionManager.isUnlocked)
        }
    }

    @Test fun markingFromTheDirectoryMenuKeepsTheBrowserResponsiveDuringExport() {
        val root = root()
        val directory = File(root, "pending private shelf").apply { check(mkdir()) }
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        withConfigurationOutputPaused { finishExport ->
            withMain(root) { activity ->
                assertTrue(privacyDirectoryAction(activity, directory).performClick())
                assertTrue(listedFiles(activity).contains(directory))
                assertTrue(PrivacyStore.privacyDirectories(app).isEmpty())

                finishExport()
                awaitPrivacyMark(activity)
                awaitDirectory(activity)
                assertEquals(setOf(directory.canonicalPath), PrivacyStore.privacyDirectories(app))
                assertFalse(listedFiles(activity).contains(directory))
            }
        }
    }

    @Test fun delayedPrivacyMarkLeavesAnOverlappingPendingCutAlone() {
        val root = root()
        val directory = File(root, "pending private shelf").apply { check(mkdir()) }
        val source = File(directory, "child shelf").apply { check(mkdir()) }
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        withConfigurationOutputPaused { finishExport ->
            withMain(root) { activity ->
                assertTrue(privacyDirectoryAction(activity, directory).performClick())
                activity.beginFileTransferForTest(source, FileTransferMode.CUT)
                val pending = checkNotNull(activity.fileTransferControllerForTest.pendingTransfer)

                finishExport()
                awaitPrivacyMark(activity)
                assertTrue(PrivacyStore.privacyDirectories(app).isEmpty())
                assertEquals(pending, activity.fileTransferControllerForTest.pendingTransfer)
                assertEquals(activity.getString(R.string.file_transfer_source_in_use), ShadowToast.getTextOfLatestToast())
            }
        }
    }

    @Test fun delayedPrivacyMarkDoesNotCommitWhileItsDirectoryIsAnActivePasteDestination() =
        verifyMarkDuringPaste(markDestination = true)

    @Test fun delayedPrivacyMarkCanCommitDuringAnUnrelatedPaste() = verifyMarkDuringPaste(markDestination = false)

    @Test fun newFolderShowsAReasonForAReservedPrivateNameAndAnInvalidPath() {
        val root = root()
        val destination = File(root, "ordinary destination").apply { check(mkdir()) }
        val reserved = File(destination, "former private shelf").apply { check(mkdir()) }
        val source = File(root, "comic.cbz").apply { writeText("ordinary content") }
        assertTrue(PrivacyStore.addPrivacyDirectory(app, reserved))
        assertTrue(reserved.delete())

        withMain(destination) { activity ->
            activity.beginFileTransferForTest(source, FileTransferMode.COPY)
            val namesAndMessages = listOf(
                reserved.name to R.string.privacy_operation_denied,
                "../${destination.name}/${reserved.name}" to R.string.create_directory_name_invalid
            )
            for ((name, message) in namesAndMessages) {
                val dialog = newFolderDialog(activity, name)
                assertTrue(dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
                idle()
                assertEquals(activity.getString(message), ShadowToast.getTextOfLatestToast())
                assertFalse(reserved.exists())
                assertEquals(setOf(reserved.canonicalPath), PrivacyStore.privacyDirectories(app))
            }
        }
    }

    @Test fun dismissedNewFolderDialogIgnoresALateConfirmation() {
        val root = root()
        val target = File(root, "stale folder")
        val source = File(root, "comic.cbz").apply { writeText("ordinary content") }
        withMain(root) { activity ->
            activity.beginFileTransferForTest(source, FileTransferMode.COPY)
            val dialog = newFolderDialog(activity, target.name)
            val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            dialog.dismiss()
            idle()

            val previousToast = ShadowToast.getTextOfLatestToast()
            assertTrue(confirm.performClick())
            idle()
            assertFalse(target.exists())
            assertEquals(previousToast, ShadowToast.getTextOfLatestToast())
        }
    }

    @Test fun locatingAFileClosesTheNewFolderDialogOnlyWhenTheDirectoryChanges() {
        val root = root()
        val first = File(root, "first").apply { check(mkdir()) }
        val second = File(root, "second").apply { check(mkdir()) }
        val firstComic = File(first, "first.cbz").apply { writeText("comic") }
        val secondComic = File(second, "second.cbz").apply { writeText("comic") }
        withMain(first) { activity ->
            activity.beginFileTransferForTest(firstComic, FileTransferMode.COPY)
            val folderName = "new shelf"
            val oldDialog = newFolderDialog(activity, folderName)
            val oldConfirm = oldDialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun locate(comic: File) {
                val intent = Intent().putExtra(MainActivity.EXTRA_CENTER_TARGET_PATH, comic.path)
                ReflectionHelpers.callInstanceMethod<Unit>(activity, "onNewIntent",
                    ReflectionHelpers.ClassParameter.from(Intent::class.java, intent))
                awaitDirectory(activity)
            }

            locate(firstComic)
            assertTrue(oldDialog.isShowing)
            locate(secondComic)
            assertEquals(second.canonicalPath, activity.currentPathForTest)
            assertFalse(oldDialog.isShowing)

            val previousToast = ShadowToast.getTextOfLatestToast()
            assertTrue(oldConfirm.performClick())
            idle()
            assertFalse(File(first, folderName).exists())
            assertFalse(File(second, folderName).exists())
            assertEquals(previousToast, ShadowToast.getTextOfLatestToast())

            val newDialog = newFolderDialog(activity, folderName)
            assertTrue(newDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            awaitDirectory(activity)
            assertTrue(File(second, folderName).isDirectory)
            assertFalse(File(first, folderName).exists())
        }
    }

    @Test fun directoryReloadClosesTheNewFolderDialogWhenItFallsBackToRoot() {
        val root = root()
        val directory = File(root, "removed directory").apply { check(mkdir()) }
        val source = File(root, "comic.cbz").apply { writeText("comic") }
        withMain(directory) { activity ->
            activity.beginFileTransferForTest(source, FileTransferMode.COPY)
            val dialog = newFolderDialog(activity, "stale folder")
            assertTrue(directory.delete())

            activity.loadCurrentDirectoryForTest()
            awaitDirectory(activity)
            assertEquals(root.canonicalPath, File(activity.currentPathForTest).canonicalPath)
            assertFalse(dialog.isShowing)
        }
    }

    private fun newFolderDialog(activity: MainActivity, name: String): AlertDialog {
        assertTrue(activity.findViewById<View>(R.id.btnCreateTransferDirectory).performClick())
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        checkNotNull(dialog.findViewById<ViewGroup>(android.R.id.content)).descendants
            .filterIsInstance<EditText>().single().setText(name)
        return dialog
    }

    @Test fun queuedPrivacyMarkFromDestroyedBrowserKeepsNewBrowsersPendingCut() {
        val root = root()
        val directory = File(root, "pending private shelf").apply { check(mkdir()) }
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        assertTrue(app.getSharedPreferences("saf_prefs", 0).edit()
            .putString("current_path", root.path).putBoolean("storage_permission_prompted", true).commit())
        val writer = ReflectionHelpers.getStaticField<ExecutorService>(PrivacyStore::class.java, "writer")
        val markLock = ReflectionHelpers.getStaticField<ReentrantLock>(PrivacyStore::class.java, "directoryAdditionLock")
        val releaseWrite = CountDownLatch(1)
        val pausedWrite = writer.submit { check(releaseWrite.await(10, TimeUnit.SECONDS)) }
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { browser ->
                val oldActivity = browser.get()
                val oldMarks = ReflectionHelpers.getField<ExecutorService>(oldActivity, "privacyMarkExecutor")
                assertTrue(oldActivity.findViewById<View>(R.id.btnSourceLocal).performClick())
                awaitDirectory(oldActivity)
                assertTrue(privacyDirectoryAction(oldActivity, directory).performClick())
                // Acquiring this lock means the mark can reach the writer even when its Activity shuts down.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!markLock.isLocked && System.nanoTime() < deadline) Thread.sleep(1)
                assertTrue("The old browser's mark must have acquired the additions lock", markLock.isLocked)

                browser.recreate()
                assertTrue(oldActivity.isDestroyed)
                val activity = browser.get()
                awaitDirectory(activity)
                activity.beginFileTransferForTest(directory, FileTransferMode.CUT)
                val pending = checkNotNull(activity.fileTransferControllerForTest.pendingTransfer)

                releaseWrite.countDown()
                assertTrue(oldMarks.awaitTermination(10, TimeUnit.SECONDS))
                idle()
                assertTrue(PrivacyStore.privacyDirectories(app).isEmpty())
                assertEquals(pending, activity.fileTransferControllerForTest.pendingTransfer)
            }
        } finally {
            releaseWrite.countDown()
            pausedWrite.get(10, TimeUnit.SECONDS)
        }
    }

    @Test fun delayedPrivacyMarkDoesNotInterruptStagedDirectoryCutPublication() {
        val root = root()
        val destination = File(root, "pending private shelf").apply { check(mkdir()) }
        val source = File(root, "comic shelf").apply { check(mkdir()) }
        File(source, "comic.cbz").writeText("ordinary content")
        val target = File(destination, source.name)
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))

        withConfigurationOutputPaused { finishExport ->
            withMain(root) { activity ->
                assertTrue(privacyDirectoryAction(activity, destination).performClick())
                val atPublication = CountDownLatch(1)
                val releasePublication = CountDownLatch(1)
                val workflow = ReflectionHelpers.callInstanceMethod<FileTransferWorkflowController>(
                    activity, "getFileTransferWorkflowController"
                )
                val progressReporter: (MainActivity.FileOperationProgressViews) -> (FileOperationProgress) -> Unit = {
                    { progress ->
                        if (progress.phase == FileOperationProgress.Phase.PUBLISHING) {
                            atPublication.countDown()
                            check(releasePublication.await(10, TimeUnit.SECONDS))
                        }
                    }
                }
                ReflectionHelpers.setField(workflow, "createProgressReporterCallback", progressReporter)

                try {
                    activity.currentPathForTest = destination.path
                    activity.beginFileTransferForTest(source, FileTransferMode.CUT)
                    assertTrue(activity.findViewById<View>(R.id.btnPasteFile).performClick())
                    assertTrue("The directory cut must reach staged publication", atPublication.await(5, TimeUnit.SECONDS))
                    assertTrue(source.isDirectory)
                    assertFalse(target.exists())

                    finishExport()
                    awaitPrivacyMark(activity)
                    assertTrue(PrivacyStore.privacyDirectories(app).isEmpty())
                    assertEquals(activity.getString(R.string.file_transfer_in_progress), ShadowToast.getTextOfLatestToast())
                } finally {
                    releasePublication.countDown()
                    activity.fileTransferExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
                    idle()
                }
                assertEquals("ordinary content", File(target, "comic.cbz").readText())
                assertFalse(source.exists())
                assertEquals(setOf(target.name), destination.list().orEmpty().toSet())

                assertCanMarkAfterPaste(activity, root, destination)
            }
        }
    }

    @Test fun delayedPrivacyMarkDoesNotCommitAfterEnteringPrivacySpace() {
        val root = root()
        val directory = File(root, "pending private shelf").apply { check(mkdir()) }
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        withConfigurationOutputPaused { finishExport ->
            withMain(root) { activity ->
                assertTrue(privacyDirectoryAction(activity, directory).performClick())
                assertTrue(pull(activity))
                awaitAuth(activity)
                draw(pattern)
                awaitAuth(activity)
                assertTrue(PrivacySessionManager.isInPrivacySpace)

                finishExport()
                awaitPrivacyMark(activity)
                assertTrue(PrivacyStore.privacyDirectories(app).isEmpty())
                assertEquals(PRIVACY_VIRTUAL_ROOT_PATH, activity.currentPathForTest)
            }
        }
    }

    @Test fun firstPrivacyMarkDoesNotCommitWhenItsDirectoryIsSelectedAfterHashing() {
        val root = root()
        val directory = File(root, "pending private shelf").apply { check(mkdir()) }
        withMain(root) { activity ->
            assertTrue(privacyDirectoryAction(activity, directory).performClick())
            typePin(pin)
            typePin(pin)
            draw(pattern)
            draw(pattern)
            awaitAuthWorker(activity)

            activity.beginFileTransferForTest(directory, FileTransferMode.COPY)
            val pending = checkNotNull(activity.fileTransferControllerForTest.pendingTransfer)
            idle()
            awaitAuth(activity)
            assertEquals(PrivacyStore.CredentialState.UNINITIALIZED, PrivacyStore.credentialState(app))
            assertTrue(PrivacyStore.privacyDirectories(app).isEmpty())
            assertEquals(pending, activity.fileTransferControllerForTest.pendingTransfer)
        }
    }

    private fun verifyMarkDuringPaste(markDestination: Boolean) {
        val root = root()
        val directory = File(root, "pending private shelf").apply { check(mkdir()) }
        val destination = if (markDestination) File(directory, "paste destination") else File(root, "${directory.name} other")
        check(destination.mkdir())
        val source = File(root, "comic.cbz").apply { writeText("ordinary content") }
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        withConfigurationOutputPaused { finishExport ->
            withMain(root) { activity ->
                assertTrue(privacyDirectoryAction(activity, directory).performClick())
                activity.currentPathForTest = destination.path
                activity.beginFileTransferForTest(source, FileTransferMode.COPY)
                val releasePaste = CountDownLatch(1)
                activity.fileTransferExecutorForTest.execute { check(releasePaste.await(10, TimeUnit.SECONDS)) }
                try {
                    assertTrue(activity.findViewById<View>(R.id.btnPasteFile).performClick())
                    assertTrue(activity.fileTransferControllerForTest.isTransferInProgress)
                    finishExport()
                    awaitPrivacyMark(activity)
                    assertEquals(if (markDestination) emptySet<String>() else setOf(directory.canonicalPath),
                        PrivacyStore.privacyDirectories(app))
                } finally {
                    releasePaste.countDown()
                    activity.fileTransferExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
                    idle()
                }
                assertEquals("ordinary content", File(destination, source.name).readText())
                assertFalse(activity.fileTransferControllerForTest.isTransferInProgress)
                if (markDestination) assertCanMarkAfterPaste(activity, root, directory)
            }
        }
    }

    private fun assertCanMarkAfterPaste(activity: MainActivity, parent: File, directory: File) {
        activity.currentPathForTest = parent.path
        activity.loadCurrentDirectoryForTest()
        awaitDirectory(activity)
        assertTrue(privacyDirectoryAction(activity, directory).performClick())
        awaitPrivacyMark(activity)
        assertEquals(setOf(directory.canonicalPath), PrivacyStore.privacyDirectories(app))
    }

    private fun withConfigurationOutputPaused(test: (finishExport: () -> Unit) -> Unit) {
        val exporter = Executors.newSingleThreadExecutor()
        val writing = CountDownLatch(1)
        val finishWriting = CountDownLatch(1)
        val export = exporter.submit {
            PrivacyStore.withStableDirectoryAdditions {
                writing.countDown()
                check(finishWriting.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(writing.await(10, TimeUnit.SECONDS))
            test {
                finishWriting.countDown()
                export.get(10, TimeUnit.SECONDS)
            }
        } finally {
            finishWriting.countDown()
            exporter.shutdownNow()
        }
    }

    private fun awaitPrivacyMark(activity: MainActivity) {
        val markExecutor = ReflectionHelpers.getField<ExecutorService>(activity, "privacyMarkExecutor")
        markExecutor.submit {}.get(10, TimeUnit.SECONDS)
        idle()
    }

    @Test fun directoryMenuInitializesAtomicallyAndUnlockAllowsRemovingOnlyTheTopLevelMark() {
        val root = root()
        val privateFolder = File(root, "private shelf").apply { check(mkdir()) }
        val nested = File(privateFolder, "independent child").apply { check(mkdir()) }
        withMain(root) { activity ->
            assertFalse(pull(activity))
            privacyDirectoryAction(activity, privateFolder).performClick()
            typePin(pin)
            typePin(pin)
            draw(pattern)
            authDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            idle()
            assertEquals(PrivacyStore.CredentialState.UNINITIALIZED, PrivacyStore.credentialState(app))
            assertTrue(PrivacyStore.privacyDirectories(app).isEmpty())

            privacyDirectoryAction(activity, privateFolder).performClick()
            initializeFromDialogs(activity)
            awaitDirectory(activity)
            assertEquals(setOf(privateFolder.canonicalPath), PrivacyStore.privacyDirectories(app))
            assertFalse(listedFiles(activity).contains(privateFolder))
            assertTrue(PrivacyStore.addPrivacyDirectory(app, nested))
            idle()
            awaitDirectory(activity)

            assertTrue(pull(activity))
            awaitAuth(activity)
            draw(pattern)
            awaitAuth(activity)
            awaitDirectory(activity)
            assertEquals(PRIVACY_VIRTUAL_ROOT_PATH, activity.currentPathForTest)
            assertTrue(PrivacySessionManager.isUnlocked)
            assertTrue(isSecure(activity.window))
            assertEquals(listOf(privateFolder), listedFiles(activity))
            assertEquals(View.GONE, activity.findViewById<View>(R.id.btnClassify).visibility)

            val list = activity.findViewById<ListView>(R.id.listFiles)
            assertTrue(list.performItemClick(null, 0, list.getItemIdAtPosition(0)))
            awaitDirectory(activity)
            val clearIndependent = privacyDirectoryAction(activity, nested)
            assertEquals(activity.getString(R.string.privacy_clear_independent_mark), clearIndependent.text.toString())
            clearIndependent.performClick()
            awaitDirectory(activity)
            assertEquals(setOf(privateFolder.canonicalPath), PrivacyStore.privacyDirectories(app))
            assertTrue(PrivacyStore.isUnderPrivacyDirectory(app, nested))
            assertTrue(PrivacyStore.addPrivacyDirectory(app, nested))
            idle()
            awaitDirectory(activity)
            activity.onBackPressedDispatcher.onBackPressed()
            awaitDirectory(activity)
            assertEquals(PRIVACY_VIRTUAL_ROOT_PATH, activity.currentPathForTest)

            val remove = privacyDirectoryAction(activity, privateFolder)
            assertEquals(activity.getString(R.string.privacy_remove_directory), remove.text.toString())
            assertTrue(isSecure(checkNotNull(currentMenu(activity).window)))
            remove.performClick()
            awaitDirectory(activity)
            assertEquals(setOf(nested.canonicalPath), PrivacyStore.privacyDirectories(app))
            assertEquals(listOf(nested), listedFiles(activity))

            activity.findViewById<View>(R.id.btnBack).performClick()
            assertFalse(PrivacySessionManager.isUnlocked)
            assertTrue(isSecure(activity.window))
            awaitDirectory(activity)
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            idle()
            assertEquals(root.path, activity.currentPathForTest)
            assertFalse(isSecure(activity.window))
        }
    }

    @Test fun forgotPatternVerifiesPinAndUnlocksOnlyAfterTheReplacementIsConfirmed() {
        val root = root()
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        withMain(root) { activity ->
            assertTrue(pull(activity))
            awaitAuth(activity)
            authDialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            awaitAuth(activity)
            typePin(pin)
            awaitAuth(activity)
            draw(otherPattern)
            assertFalse(PrivacySessionManager.isUnlocked)
            draw(otherPattern)
            awaitAuth(activity)
            awaitDirectory(activity)
            assertEquals(PRIVACY_VIRTUAL_ROOT_PATH, activity.currentPathForTest)
            assertTrue(PrivacySessionManager.isUnlocked)
            assertEquals(PrivacyStore.VerifyResult.SUCCESS, PrivacyStore.verifyPattern(app, otherPattern))
        }
    }

    @Test fun lockDiscardsAVerifiedPatternResultQueuedForTheUi() {
        val root = root()
        val original = File(root, "ordinary").apply { check(mkdir()) }
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        withMain(original) { activity ->
            assertTrue(pull(activity))
            awaitAuth(activity)
            val dialog = authDialog()
            draw(pattern)
            awaitAuthWorker(activity)
            PrivacySessionManager.lock()
            assertFalse(dialog.isShowing)
            idle()
            assertFalse(PrivacySessionManager.isUnlocked)
            assertEquals(original.path, activity.currentPathForTest)
            assertFalse(isSecure(activity.window))
        }
    }

    @Test fun systemBackCancelsQueuedInitializationAndTheDirectoryMark() {
        val root = root()
        val candidate = File(root, "private shelf").apply { check(mkdir()) }
        withMain(root) { activity ->
            privacyDirectoryAction(activity, candidate).performClick()
            typePin(pin)
            typePin(pin)
            draw(pattern)

            cancelQueuedAuthWithSystemBack(activity) { draw(pattern) }

            assertEquals(PrivacyStore.CredentialState.UNINITIALIZED, PrivacyStore.credentialState(app))
            assertTrue(PrivacyStore.privacyDirectories(app).isEmpty())
            assertTrue(listedFiles(activity).contains(candidate))
            assertFalse(isSecure(activity.window))
        }
    }

    @Test fun systemBackCancelsAQueuedPinReplacement() {
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        Robolectric.buildActivity(SettingsActivity::class.java, settingsIntent).setup().use { controller ->
            val activity = controller.get()
            activity.findViewById<View>(R.id.btnPrivacyChangePin).performClick()
            awaitAuth(activity)
            typePin(pin)
            awaitAuth(activity)
            typePin("654321")

            cancelQueuedAuthWithSystemBack(activity) { typePin("654321") }

            assertEquals(PrivacyStore.VerifyResult.SUCCESS, PrivacyStore.verifyPin(app, pin))
            assertFalse(isSecure(activity.window))
        }
    }

    @Test fun fiveWrongAttemptsDisableThePatternAndLockDismissesCooldown() {
        val root = root()
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        repeat(4) { assertEquals(PrivacyStore.VerifyResult.WRONG_CREDENTIALS, PrivacyStore.verifyPin(app, "999999")) }
        withMain(root) { activity ->
            assertTrue(pull(activity))
            awaitAuth(activity)
            val dialog = authDialog()
            val message = dialog.findViewById<TextView>(R.id.tvPrivacyCredentialMessage)
            val initialHeight = measureCredentialContent(message)
            draw(otherPattern)
            awaitAuth(activity)
            assertEquals(activity.getString(R.string.privacy_cooldown, 30L), status())
            assertEquals(initialHeight, measureCredentialContent(message))
            assertFalse(dialog.findViewById<PatternLockView>(R.id.privacyPattern).isEnabled)
            PrivacySessionManager.lock()
            assertFalse(dialog.isShowing)
            assertNull(ReflectionHelpers.getField<Runnable?>(authController(activity), "countdown"))
        }
    }

    @Test fun pullRejectsHorizontalMotionAndStorageOrNasGates() {
        val root = root()
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        NasShareStore.setNasEnabled(app, true)
        withMain(root) { activity ->
            assertFalse(pull(activity, horizontal = true))
            ShadowManageExternalStorage.allowed = false
            assertFalse(pull(activity))
            ShadowManageExternalStorage.allowed = true
            activity.findViewById<View>(R.id.btnSourceNas).performClick()
            assertFalse(pull(activity))
        }
    }

    @Test fun touchDispatchOnlyStartsAuthenticationFromTheTopOfTheLocalList() {
        val root = root()
        repeat(30) { File(root, "page%02d.cbz".format(it)).writeText("fixture") }
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        withMain(root) { activity ->
            val view = activity.findViewById<PrivacyPullDownLayout>(R.id.privacyPullDownLayout)
            val list = activity.findViewById<ListView>(R.id.listFiles)
            view.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(520, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 400, 520)
            assertEquals(30, list.adapter.count)
            list.setSelectionFromTop(9, -14)
            idle()
            list.layout(0, 0, 400, 520)
            assertEquals(9, list.firstVisiblePosition)
            assertTrue(list.canScrollVertically(-1))
            assertFalse(pull(activity))
            list.setSelectionFromTop(0, 0)
            idle()
            list.layout(0, 0, 400, 520)
            assertFalse(list.canScrollVertically(-1))

            val density = activity.resources.displayMetrics.density
            val shallowY = 40f + 299f * density
            withTouch(MotionEvent.ACTION_DOWN, 35f, 40f, view::dispatchTouchEvent)
            withTouch(MotionEvent.ACTION_MOVE, 35f, shallowY, view::dispatchTouchEvent)
            assertTrue(list.translationY > 0f)
            withTouch(MotionEvent.ACTION_UP, 35f, shallowY, view::dispatchTouchEvent)
            assertFalse(authController(activity).isShowing)

            val deepY = 40f + 300f * density
            withTouch(MotionEvent.ACTION_DOWN, 35f, 40f, view::dispatchTouchEvent)
            withTouch(MotionEvent.ACTION_MOVE, 38f, 92f, view::dispatchTouchEvent)
            withTouch(MotionEvent.ACTION_MOVE, 39f, deepY, view::dispatchTouchEvent)
            assertTrue(list.translationY > 0f)
            assertFalse(authController(activity).isShowing)
            withTouch(MotionEvent.ACTION_UP, 39f, deepY, view::dispatchTouchEvent)
            assertTrue(authDialog().isShowing)
            assertTrue(isSecure(activity.window))
            shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
            assertEquals(0f, list.translationY, 0f)
        }
    }

    @Test fun privacyPullFollowsTheFingerAndReboundsBelowTheThreshold() {
        val root = root()
        assertTrue(File(root, "comic.cbz").createNewFile())
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        withMain(root) { activity ->
            val view = activity.findViewById<PrivacyPullDownLayout>(R.id.privacyPullDownLayout)
            val list = activity.findViewById<ListView>(R.id.listFiles)
            val hint = activity.findViewById<TextView>(R.id.tvPrivacyPullHint)
            view.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(520, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 400, 520)
            val density = activity.resources.displayMetrics.density

            withTouch(MotionEvent.ACTION_DOWN, 35f, 40f, view::dispatchTouchEvent)
            withTouch(MotionEvent.ACTION_MOVE, 35f, 40f + 40f * density, view::dispatchTouchEvent)
            val initialOffset = list.translationY
            assertTrue(initialOffset > 0f)
            assertTrue(initialOffset < 40f * density)
            assertEquals(View.INVISIBLE, hint.visibility)
            assertNull(hint.background)

            withTouch(MotionEvent.ACTION_MOVE, 35f, 40f + 199f * density, view::dispatchTouchEvent)
            assertEquals(View.INVISIBLE, hint.visibility)
            withTouch(MotionEvent.ACTION_MOVE, 35f, 40f + 200f * density, view::dispatchTouchEvent)
            assertEquals(View.VISIBLE, hint.visibility)
            val startTranslation = hint.translationY
            assertEquals((hint.paddingBottom - hint.height).toFloat(), startTranslation, 0.01f)

            withTouch(MotionEvent.ACTION_MOVE, 35f, 40f + 225f * density, view::dispatchTouchEvent)
            val revealedTranslation = hint.translationY
            assertTrue(revealedTranslation > startTranslation)
            assertTrue(revealedTranslation < 0f)
            withTouch(MotionEvent.ACTION_MOVE, 35f, 40f + 290f * density, view::dispatchTouchEvent)
            assertTrue(list.translationY > initialOffset)
            assertTrue(hint.translationY > revealedTranslation)
            assertEquals(activity.getString(R.string.privacy_pull_hint), hint.text.toString())
            withTouch(MotionEvent.ACTION_MOVE, 35f, 40f + 225f * density, view::dispatchTouchEvent)
            assertEquals(revealedTranslation, hint.translationY, 0.01f)
            withTouch(MotionEvent.ACTION_MOVE, 35f, 40f + 199f * density, view::dispatchTouchEvent)
            assertEquals(View.INVISIBLE, hint.visibility)
            withTouch(MotionEvent.ACTION_MOVE, 35f, 40f + 40f * density, view::dispatchTouchEvent)
            assertEquals(initialOffset, list.translationY, 0.01f)
            assertEquals(View.INVISIBLE, hint.visibility)

            withTouch(MotionEvent.ACTION_UP, 35f, 40f + 40f * density, view::dispatchTouchEvent)
            assertFalse(authController(activity).isShowing)
            shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
            assertEquals(0f, list.translationY, 0f)
            assertEquals(View.INVISIBLE, hint.visibility)

            withTouch(MotionEvent.ACTION_DOWN, 35f, 40f, view::dispatchTouchEvent)
            withTouch(MotionEvent.ACTION_MOVE, 35f, 40f + 290f * density, view::dispatchTouchEvent)
            assertTrue(list.translationY > 0f)
            PrivacySessionManager.lock()
            assertEquals(0f, list.translationY, 0f)
            assertFalse(authController(activity).isShowing)
        }
    }

    @Test fun exitingPrivacyToHomeProtectsUntilPreDrawAndSurvivesImmediateSwitch() {
        val root = root()
        val hidden = File(root, "private box").apply { check(mkdir()) }
        File(hidden, "book.cbz").writeText("fixture")
        assertTrue(PrivacyStore.initializeCredentials(app, pin, pattern))
        assertTrue(PrivacyStore.addPrivacyDirectory(app, hidden))
        NasShareStore.setNasEnabled(app, true)
        withMain(root) { activity ->
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectory(activity)
            assertTrue(isSecure(activity.window))

            // 1. Exiting privacy directly to HOME holds FLAG_SECURE until pre-draw clears it.
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            assertFalse(PrivacySessionManager.isUnlocked)
            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).isSelected)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.homeContentRoot).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.fileListPanel).visibility)
            assertTrue(ReflectionHelpers.getField<Boolean>(activity, "waitingForSafePrivacyDraw"))
            assertTrue(isSecure(activity.window))

            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            idle()
            assertFalse(ReflectionHelpers.getField<Boolean>(activity, "waitingForSafePrivacyDraw"))
            assertFalse(isSecure(activity.window))

            // 2. Switching HOME -> LOCAL BEFORE pre-draw completes still reschedules and releases FLAG_SECURE.
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectory(activity)
            assertTrue(activity.enterPrivacyBrowser(PrivacySessionManager.sessionEpoch))
            awaitDirectory(activity)
            assertTrue(isSecure(activity.window))

            assertTrue(activity.findViewById<View>(R.id.btnSourceHome).performClick())
            assertTrue(ReflectionHelpers.getField<Boolean>(activity, "waitingForSafePrivacyDraw"))
            assertTrue(isSecure(activity.window))

            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectory(activity)
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            idle()
            assertFalse(ReflectionHelpers.getField<Boolean>(activity, "waitingForSafePrivacyDraw"))
            assertFalse(isSecure(activity.window))
        }
    }

    private fun root(): File = folder.newFolder("storage").also {
        ShadowEnvironment.setExternalStorageDirectory(it.toPath())
    }

    private fun withMain(directory: File, block: (MainActivity) -> Unit) {
        assertTrue(app.getSharedPreferences("saf_prefs", 0).edit()
            .putString("current_path", directory.path).putBoolean("storage_permission_prompted", true).commit())
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller: ActivityController<MainActivity> ->
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.btnSourceLocal).performClick())
            awaitDirectory(activity)
            block(activity)
        }
    }

    private fun initializeFromDialogs(activity: androidx.appcompat.app.AppCompatActivity) {
        typePin(pin)
        typePin("654321")
        assertEquals(activity.getString(R.string.privacy_pin_mismatch), status())
        typePin(pin)
        draw(pattern.take(3))
        assertEquals(activity.getString(R.string.privacy_pattern_length), status())
        draw(pattern)
        draw(otherPattern)
        assertEquals(activity.getString(R.string.privacy_pattern_mismatch), status())
        draw(pattern)
        awaitAuth(activity)
        awaitAuth(activity)
        assertEquals(PrivacyStore.CredentialState.READY, PrivacyStore.credentialState(app))
    }

    private fun listedFiles(activity: MainActivity): List<File> {
        val list = activity.findViewById<ListView>(R.id.listFiles)
        return (0 until list.adapter.count).mapNotNull { (list.getItemAtPosition(it) as FileItem).file }
    }

    private fun privacyDirectoryAction(activity: MainActivity, directory: File): TextView {
        val list = activity.findViewById<ListView>(R.id.listFiles)
        val position = (0 until list.adapter.count)
            .first { (list.getItemAtPosition(it) as FileItem).file == directory }
        assertTrue(list.onItemLongClickListener.onItemLongClick(list, null, position, position.toLong()))
        return currentMenu(activity).findViewById<TextView>(R.id.btnPrivacyDirectoryAction)!!.also {
            assertEquals(View.VISIBLE, it.visibility)
        }
    }

    private fun currentMenu(activity: MainActivity): BottomSheetDialog =
        ReflectionHelpers.getField(activity, "browserItemMenu")

    private fun authController(activity: androidx.appcompat.app.AppCompatActivity): PrivacyAuthDialogController =
        ReflectionHelpers.callInstanceMethod(activity, "getPrivacyAuth")

    private fun awaitAuthWorker(activity: androidx.appcompat.app.AppCompatActivity) {
        val worker = ReflectionHelpers.getField<ExecutorService>(authController(activity), "worker")
        worker.submit {}.get(10, TimeUnit.SECONDS)
    }

    private fun awaitAuth(activity: androidx.appcompat.app.AppCompatActivity) {
        awaitAuthWorker(activity)
        idle()
    }

    private fun cancelQueuedAuthWithSystemBack(
        activity: androidx.appcompat.app.AppCompatActivity,
        submit: () -> Unit
    ) {
        val worker = ReflectionHelpers.getField<ExecutorService>(authController(activity), "worker")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocker = worker.submit {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val dialog = authDialog()
            submit()
            dialog.onBackPressed()
            assertFalse(dialog.isShowing)
        } finally {
            release.countDown()
        }
        blocker.get(10, TimeUnit.SECONDS)
        // The write gets to run before any posted cancel or dismiss listeners.
        awaitAuthWorker(activity)
    }

    private fun awaitDirectory(activity: MainActivity) {
        activity.directoryLoadExecutorForTest.submit {}.get(10, TimeUnit.SECONDS)
        idle()
    }

    private fun authDialog(): AlertDialog = (ShadowDialog.getLatestDialog() as AlertDialog).also {
        assertTrue(it.isShowing)
    }

    private fun typePin(value: String) {
        val dialog = authDialog()
        dialog.findViewById<EditText>(R.id.inputPrivacyPin).setText(value)
        val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        assertTrue(submit.isEnabled)
        submit.performClick()
    }

    private fun status(): String =
        authDialog().findViewById<TextView>(R.id.tvPrivacyCredentialMessage).text.toString()

    private fun measureCredentialContent(message: TextView): Int {
        val content = message.parent as View
        val width = (260 * message.resources.displayMetrics.density).toInt()
        content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        return content.measuredHeight
    }

    private fun draw(nodes: List<Int>) {
        val view = authDialog().findViewById<PatternLockView>(R.id.privacyPattern)
        assertTrue(view.isEnabled)
        view.layout(0, 0, 300, 300)
        nodes.forEachIndexed { index, node ->
            val action = if (index == 0) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE
            withTouch(action, 50f + 100 * (node % 3), 50f + 100 * (node / 3), view::onTouchEvent)
        }
        val last = nodes.last()
        withTouch(MotionEvent.ACTION_UP, 50f + 100 * (last % 3), 50f + 100 * (last / 3), view::onTouchEvent)
    }

    private fun pull(activity: MainActivity, horizontal: Boolean = false): Boolean {
        val layout = activity.findViewById<PrivacyPullDownLayout>(R.id.privacyPullDownLayout)
        withTouch(MotionEvent.ACTION_DOWN, 30f, 30f, layout::onInterceptTouchEvent)
        val end = 30f + 310f * activity.resources.displayMetrics.density
        val x = if (horizontal) end else 32f
        val y = if (horizontal) 45f else end
        val intercept = withTouch(MotionEvent.ACTION_MOVE, x, y, layout::onInterceptTouchEvent)
        if (intercept) withTouch(MotionEvent.ACTION_UP, x, y, layout::onTouchEvent)
        return intercept
    }

    private fun withTouch(action: Int, x: Float, y: Float, deliver: (MotionEvent) -> Boolean): Boolean {
        val time = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(time, time, action, x, y, 0)
        return try { deliver(event) } finally { event.recycle() }
    }

    private fun withPatternView(test: (SettingsActivity, PatternLockView) -> Unit) {
        val windowVisibilityProperty = "robolectric.areWindowsMarkedVisible"
        val previousValue = System.setProperty(windowVisibilityProperty, "true")
        try {
            Robolectric.buildActivity(SettingsActivity::class.java, settingsIntent).setup().use { controller ->
                val activity = controller.get()
                activity.findViewById<View>(R.id.btnPrivacySetupCredentials).performClick()
                typePin(pin)
                typePin(pin)
                val view = authDialog().findViewById<PatternLockView>(R.id.privacyPattern)
                shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                assertEquals("Pattern dialog's window visibility", View.VISIBLE, view.windowVisibility)
                view.layout(0, 0, 300, 300)
                test(activity, view)
            }
        } finally {
            if (previousValue == null) System.clearProperty(windowVisibilityProperty)
            else System.setProperty(windowVisibilityProperty, previousValue)
        }
    }

    @Implements(View::class)
    class HapticCountingViewShadow : ShadowView() {
        val clockTicks = mutableListOf<Long>()

        @Implementation
        override fun performHapticFeedback(feedbackConstant: Int): Boolean {
            if (feedbackConstant == HapticFeedbackConstants.CLOCK_TICK) clockTicks.add(SystemClock.uptimeMillis())
            return super.performHapticFeedback(feedbackConstant)
        }
    }

    private fun holdPendingHapticTick(view: PatternLockView): Runnable {
        val tick = ReflectionHelpers.getField<Runnable>(view, "playHapticTick")
        view.removeCallbacks(tick)
        return tick
    }

    private fun hapticAfter(view: View, action: () -> Unit): Int {
        val shadow = shadowOf(view)
        ReflectionHelpers.setField(shadow, "hapticFeedbackPerformed", -1)
        action()
        return shadow.lastHapticFeedbackPerformed()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun isSecure(window: android.view.Window) =
        window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
}

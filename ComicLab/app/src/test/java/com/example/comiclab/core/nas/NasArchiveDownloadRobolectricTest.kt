package com.example.comiclab.core.nas

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.example.comiclab.core.store.PrivacyStore
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NasArchiveDownloadRobolectricTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun cancellationOnLastWriteLeavesExistingFileAndRemovesStaging() {
        val destination = temp.newFile("book.cbz").apply { writeText("previous") }
        val cancellation = NasDownloadCancellation()
        assertThrows(NasShareArchiveDownloader.DownloadCancelledException::class.java) {
            write(destination, cancellation, replaceExisting = true, onProgress = { bytes, total ->
                if (bytes == total) assertTrue(cancellation.cancel())
            })
        }
        assertEquals("previous", destination.readText())
        assertEquals(listOf(destination), temp.root.listFiles()?.toList())
        assertFalse(Thread.currentThread().isInterrupted)
    }

    @Test
    fun closeFailureAndLateCancellationKeepThePublishedResult() {
        val destination = File(temp.root, "book.cbz")
        val cancellation = NasDownloadCancellation()
        org.robolectric.shadows.ShadowLog.clear()
        val result = write(destination, cancellation, afterPublication = {
            assertEquals("sample", destination.readText())
            assertFalse(cancellation.cancel())
            throw IOException("SMB close failed")
        })
        assertEquals(destination, result)
        assertEquals(listOf(destination), temp.root.listFiles()?.toList())
        val nasLogs = org.robolectric.shadows.ShadowLog.getLogsForTag("ComicLabNAS")
        val cleanupLogs = nasLogs.filter {
            it.msg.contains("SMB cleanup failed after NAS download was published")
        }
        assertEquals(1, cleanupLogs.size)
        val cleanupLog = cleanupLogs.single()
        assertEquals(android.util.Log.WARN, cleanupLog.type)
        org.junit.Assert.assertNull(cleanupLog.throwable)
        assertTrue(cleanupLog.msg.contains("IOException"))
        nasLogs.forEach { log ->
            assertFalse(log.msg.contains("SMB close failed"))
            assertFalse(log.msg.contains("book.cbz"))
            assertFalse(log.msg.contains(temp.root.path))
        }
    }

    @Test
    @org.robolectric.annotation.Config(
        sdk = [36],
        shadows = [
            com.example.comiclab.ShadowManageExternalStorage::class,
            ShadowNasDownloaderHooks::class,
            ShadowNasCachedStoreSpy::class
        ]
    )
    fun rsk026CacheAppearingAndEvictionDuringQueuedDownloadUseActualTransferResult() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val root = temp.newFolder("storage_rsk026")
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val zipBytes = createTinyCbzBytes()
        val profile = NasShareProfile("nas", "Library", "localhost", "comics", "user", false)
        NasShareStore.setNasEnabled(app, true)
        NasShareStore.save(app, profile, "secret", rememberPassword = false)
        NasShareStore.setActiveShare(app, profile.id)
        NasShareStore.setSessionPassword(profile, "secret")
        assertTrue(
            app.getSharedPreferences("saf_prefs", 0).edit()
                .putString("current_path", root.path)
                .putBoolean("storage_permission_prompted", true)
                .commit()
        )

        val appearModifiedAt = 1_700_005_000_000L
        val existingCacheTimestamp = 1_700_000_000_000L
        val evictModifiedAt = 1_700_010_000_000L
        val entryAppear = NasDirectoryEntry("appear.cbz", "appear.cbz", false, zipBytes.size.toLong(), appearModifiedAt)
        val entryEvict = NasDirectoryEntry("evict.cbz", "evict.cbz", false, zipBytes.size.toLong(), evictModifiedAt)
        val entryZeroTs = NasDirectoryEntry("zerots.cbz", "zerots.cbz", false, zipBytes.size.toLong(), 0L)

        org.robolectric.Robolectric.buildActivity(com.example.comiclab.MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedPage", com.example.comiclab.MainActivity.MainPage.NAS)
            org.robolectric.util.ReflectionHelpers.setField(activity, "selectedNasProfile", profile)
            org.robolectric.util.ReflectionHelpers.setField(activity, "currentNasRelativePath", "")

            val cacheRoot = NasShareArchiveDownloader.cacheDirectory(activity.cacheDir)
            val appearCache = NasShareArchiveDownloader.cacheFile(cacheRoot, profile, entryAppear)
            val evictCache = NasShareArchiveDownloader.cacheFile(cacheRoot, profile, entryEvict)
            val zeroTsCache = NasShareArchiveDownloader.cacheFile(cacheRoot, profile, entryZeroTs)

            // 1. Pre-check missed, same-version cache appears before writeDownload (no saved progress):
            // real writeDownload reuses existing cache without positive onProgress -> downloaded=false -> preserves existing timestamp.
            var homeResultAppear: com.example.comiclab.MainActivity.NasPreparedOpenResult? = null
            val genAppear = org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasActionGeneration") + 1
            org.robolectric.util.ReflectionHelpers.setField(activity, "nasActionGeneration", genAppear)
            val appearRequest = com.example.comiclab.MainActivity.NasArchiveOpenRequest(
                actionGeneration = genAppear,
                origin = com.example.comiclab.MainActivity.NasOpenOrigin.HOME,
                purpose = com.example.comiclab.MainActivity.NasOpenPurpose.HOME_FAVORITE_OPEN,
                shareId = profile.id,
                host = profile.host,
                shareName = profile.shareName,
                username = profile.username,
                directory = "",
                relativePath = entryAppear.relativePath,
                expectedVersionSizeBytes = entryAppear.sizeBytes,
                expectedVersionModifiedAt = entryAppear.modifiedAt,
                isNewVersion = false,
                privacyEpoch = null,
                onHomeReady = { homeResultAppear = it }
            )
            NasTestDownloadBridge.reset()
            try {
                NasTestDownloadBridge.onDownload = { _, entry, destination, cancellation, cleanupRoot, replaceExisting, publicParts, onProgress ->
                    destination.parentFile?.mkdirs()
                    destination.writeBytes(zipBytes)
                    check(destination.setLastModified(existingCacheTimestamp))
                    NasShareArchiveDownloader.writeDownload(
                        destination = destination,
                        expectedSize = entry.sizeBytes,
                        cancellation = cancellation,
                        cleanupRoot = cleanupRoot,
                        replaceExisting = replaceExisting,
                        onProgress = onProgress,
                        publicParts = publicParts
                    ) { receive ->
                        receive(zipBytes.size.toLong(), java.io.ByteArrayInputStream(zipBytes)) {}
                    }
                }
                assertFalse(appearCache.exists())
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "startNasArchiveDownload",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasDirectoryEntry::class.java, entryAppear),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.MainActivity.NasArchiveOpenRequest::class.java,
                        appearRequest
                    )
                )
                awaitNasDownload(activity)
                assertEquals(listOf(false), NasTestDownloadBridge.prepareDownloadedFlags.toList())
                assertEquals(existingCacheTimestamp, appearCache.lastModified())
                assertEquals(
                    com.example.comiclab.MainActivity.NasPreparedOpenResult(appearCache, hasSavedProgress = false),
                    homeResultAppear
                )
            } finally {
                NasTestDownloadBridge.reset()
            }

            // 2a. Pre-check hit, cache evicted before writeDownload (no saved progress):
            // real writeDownload copies bytes & emits positive onProgress -> downloaded=true -> aligns to entry.modifiedAt.
            evictCache.parentFile?.mkdirs()
            evictCache.writeBytes(zipBytes)
            check(evictCache.setLastModified(existingCacheTimestamp))
            assertTrue(evictCache.length() == entryEvict.sizeBytes)
            var homeResultEvict: com.example.comiclab.MainActivity.NasPreparedOpenResult? = null
            val genEvict = org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasActionGeneration") + 1
            org.robolectric.util.ReflectionHelpers.setField(activity, "nasActionGeneration", genEvict)
            val evictRequest = com.example.comiclab.MainActivity.NasArchiveOpenRequest(
                actionGeneration = genEvict,
                origin = com.example.comiclab.MainActivity.NasOpenOrigin.HOME,
                purpose = com.example.comiclab.MainActivity.NasOpenPurpose.HOME_HISTORY_OPEN,
                shareId = profile.id,
                host = profile.host,
                shareName = profile.shareName,
                username = profile.username,
                directory = "",
                relativePath = entryEvict.relativePath,
                expectedVersionSizeBytes = entryEvict.sizeBytes,
                expectedVersionModifiedAt = entryEvict.modifiedAt,
                isNewVersion = false,
                privacyEpoch = null,
                onHomeReady = { homeResultEvict = it }
            )
            NasTestDownloadBridge.reset()
            try {
                NasTestDownloadBridge.onDownload = { _, entry, destination, cancellation, cleanupRoot, replaceExisting, publicParts, onProgress ->
                    assertTrue(destination.delete())
                    NasShareArchiveDownloader.writeDownload(
                        destination = destination,
                        expectedSize = entry.sizeBytes,
                        cancellation = cancellation,
                        cleanupRoot = cleanupRoot,
                        replaceExisting = replaceExisting,
                        onProgress = onProgress,
                        publicParts = publicParts
                    ) { receive ->
                        receive(zipBytes.size.toLong(), java.io.ByteArrayInputStream(zipBytes)) {}
                    }
                }
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "startNasArchiveDownload",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasDirectoryEntry::class.java, entryEvict),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.MainActivity.NasArchiveOpenRequest::class.java,
                        evictRequest
                    )
                )
                awaitNasDownload(activity)
                assertEquals(listOf(true), NasTestDownloadBridge.prepareDownloadedFlags.toList())
                assertEquals(evictModifiedAt, evictCache.lastModified())
                assertEquals(
                    com.example.comiclab.MainActivity.NasPreparedOpenResult(evictCache, hasSavedProgress = false),
                    homeResultEvict
                )
            } finally {
                NasTestDownloadBridge.reset()
            }

            // 2b. Zero modifiedAt with actual copy uses entry.modifiedAt.coerceAtLeast(1L) == 1L.
            zeroTsCache.parentFile?.mkdirs()
            zeroTsCache.writeBytes(zipBytes)
            val genZero = org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasActionGeneration") + 1
            org.robolectric.util.ReflectionHelpers.setField(activity, "nasActionGeneration", genZero)
            val zeroRequest = com.example.comiclab.MainActivity.NasArchiveOpenRequest(
                actionGeneration = genZero,
                origin = com.example.comiclab.MainActivity.NasOpenOrigin.HOME,
                purpose = com.example.comiclab.MainActivity.NasOpenPurpose.HOME_FAVORITE_OPEN,
                shareId = profile.id,
                host = profile.host,
                shareName = profile.shareName,
                username = profile.username,
                directory = "",
                relativePath = entryZeroTs.relativePath,
                expectedVersionSizeBytes = entryZeroTs.sizeBytes,
                expectedVersionModifiedAt = entryZeroTs.modifiedAt,
                isNewVersion = false,
                privacyEpoch = null,
                onHomeReady = {}
            )
            NasTestDownloadBridge.reset()
            try {
                NasTestDownloadBridge.onDownload = { _, entry, destination, cancellation, cleanupRoot, replaceExisting, publicParts, onProgress ->
                    assertTrue(destination.delete())
                    NasShareArchiveDownloader.writeDownload(
                        destination = destination,
                        expectedSize = entry.sizeBytes,
                        cancellation = cancellation,
                        cleanupRoot = cleanupRoot,
                        replaceExisting = replaceExisting,
                        onProgress = onProgress,
                        publicParts = publicParts
                    ) { receive ->
                        receive(zipBytes.size.toLong(), java.io.ByteArrayInputStream(zipBytes)) {}
                    }
                }
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "startNasArchiveDownload",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasDirectoryEntry::class.java, entryZeroTs),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.MainActivity.NasArchiveOpenRequest::class.java,
                        zeroRequest
                    )
                )
                awaitNasDownload(activity)
                assertEquals(listOf(true), NasTestDownloadBridge.prepareDownloadedFlags.toList())
                assertEquals(1L, zeroTsCache.lastModified())
            } finally {
                NasTestDownloadBridge.reset()
            }

            // 3. Download error & pre-publication cancellation both skip prepareForReading.
            val entryError = NasDirectoryEntry("err.cbz", "err.cbz", false, zipBytes.size.toLong(), 3000L)
            val entryPreCancel = NasDirectoryEntry("precancel.cbz", "precancel.cbz", false, zipBytes.size.toLong(), 4000L)
            NasTestDownloadBridge.reset()
            try {
                NasTestDownloadBridge.onDownload = { _, _, _, _, _, _, _, _ ->
                    throw IOException("smb failed")
                }
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "startNasArchiveDownload",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasDirectoryEntry::class.java, entryError),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.MainActivity.NasArchiveOpenRequest::class.java,
                        null
                    )
                )
                awaitNasDownload(activity)
                assertTrue(NasTestDownloadBridge.prepareDownloadedFlags.isEmpty())
            } finally {
                NasTestDownloadBridge.reset()
            }
            org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()?.dismiss()

            NasTestDownloadBridge.reset()
            try {
                NasTestDownloadBridge.onDownload = { _, _, _, cancellation, _, _, _, _ ->
                    assertTrue(cancellation.cancel())
                    throw NasShareArchiveDownloader.DownloadCancelledException()
                }
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "startNasArchiveDownload",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasDirectoryEntry::class.java, entryPreCancel),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.MainActivity.NasArchiveOpenRequest::class.java,
                        null
                    )
                )
                awaitNasDownload(activity)
                assertTrue(NasTestDownloadBridge.prepareDownloadedFlags.isEmpty())
            } finally {
                NasTestDownloadBridge.reset()
            }

            // 4. Post-publication cancellation completes prepareForReading, does not launch expired HOME request or preview.
            val entryPostCancel = NasDirectoryEntry("postcancel.cbz", "postcancel.cbz", false, zipBytes.size.toLong(), 5000L)
            val postCache = NasShareArchiveDownloader.cacheFile(cacheRoot, profile, entryPostCancel)
            var postCancelHomeOpened = false
            val genPost = org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "nasActionGeneration") + 1
            org.robolectric.util.ReflectionHelpers.setField(activity, "nasActionGeneration", genPost)
            val postRequest = com.example.comiclab.MainActivity.NasArchiveOpenRequest(
                actionGeneration = genPost,
                origin = com.example.comiclab.MainActivity.NasOpenOrigin.HOME,
                purpose = com.example.comiclab.MainActivity.NasOpenPurpose.HOME_FAVORITE_OPEN,
                shareId = profile.id,
                host = profile.host,
                shareName = profile.shareName,
                username = profile.username,
                directory = "",
                relativePath = entryPostCancel.relativePath,
                expectedVersionSizeBytes = entryPostCancel.sizeBytes,
                expectedVersionModifiedAt = entryPostCancel.modifiedAt,
                isNewVersion = false,
                privacyEpoch = null,
                onHomeReady = { postCancelHomeOpened = true }
            )
            org.robolectric.Shadows.shadowOf(app).clearNextStartedActivities()
            NasTestDownloadBridge.reset()
            try {
                NasTestDownloadBridge.onDownload = { _, entry, destination, cancellation, cleanupRoot, replaceExisting, publicParts, onProgress ->
                    val written = NasShareArchiveDownloader.writeDownload(
                        destination = destination,
                        expectedSize = entry.sizeBytes,
                        cancellation = cancellation,
                        cleanupRoot = cleanupRoot,
                        replaceExisting = replaceExisting,
                        onProgress = onProgress,
                        publicParts = publicParts
                    ) { receive ->
                        receive(zipBytes.size.toLong(), java.io.ByteArrayInputStream(zipBytes)) {}
                    }
                    assertFalse(cancellation.cancel())
                    activity.runOnUiThread {
                        val progressDialog = org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog>(
                            activity,
                            "nasDownloadProgressDialog"
                        )
                        progressDialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick()
                    }
                    written
                }
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "startNasArchiveDownload",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasDirectoryEntry::class.java, entryPostCancel),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        com.example.comiclab.MainActivity.NasArchiveOpenRequest::class.java,
                        postRequest
                    )
                )
                awaitNasDownload(activity)
                assertEquals(listOf(true), NasTestDownloadBridge.prepareDownloadedFlags.toList())
                org.junit.Assert.assertNotNull(NasCachedArchiveStore.source(app, postCache))
                assertFalse(postCancelHomeOpened)
                org.junit.Assert.assertNull(org.robolectric.Shadows.shadowOf(app).nextStartedActivity)
                assertFalse(org.robolectric.util.ReflectionHelpers.getField(activity, "nasDownloadInProgress"))
            } finally {
                NasTestDownloadBridge.reset()
            }
        }
    }

    private fun awaitNasDownload(activity: com.example.comiclab.MainActivity) {
        val executor = org.robolectric.util.ReflectionHelpers.getField<java.util.concurrent.ExecutorService>(
            activity,
            "nasDownloadExecutor"
        )
        executor.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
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

    internal object NasTestDownloadBridge {
        var onDownload: (
            (
                profile: NasShareProfile,
                entry: NasDirectoryEntry,
                destination: File,
                cancellation: NasDownloadCancellation,
                cleanupRoot: File?,
                replaceExisting: Boolean,
                publicParts: com.example.comiclab.core.nas.NasPublicDownloadPartJournal?,
                onProgress: (Long, Long) -> Unit
            ) -> File
        )? = null
        val prepareDownloadedFlags = mutableListOf<Boolean>()

        fun reset() {
            onDownload = null
            prepareDownloadedFlags.clear()
        }
    }

    @org.robolectric.annotation.Implements(NasShareArchiveDownloader::class)
    internal class ShadowNasDownloaderHooks {
        @org.robolectric.annotation.RealObject
        internal lateinit var realObject: NasShareArchiveDownloader

        @org.robolectric.annotation.Implementation
        @JvmName("download")
        internal fun download(
            profile: NasShareProfile,
            password: String,
            entry: NasDirectoryEntry,
            destination: File,
            cancellation: NasDownloadCancellation,
            cleanupRoot: File?,
            replaceExisting: Boolean,
            publicParts: com.example.comiclab.core.nas.NasPublicDownloadPartJournal?,
            onProgress: kotlin.jvm.functions.Function2<Long, Long, Unit>
        ): File {
            val hook = NasTestDownloadBridge.onDownload
            if (hook != null) {
                return hook(profile, entry, destination, cancellation, cleanupRoot, replaceExisting, publicParts) { d, t ->
                    onProgress.invoke(d, t)
                }
            }
            return org.robolectric.shadow.api.Shadow.directlyOn<File, NasShareArchiveDownloader>(
                realObject,
                NasShareArchiveDownloader::class.java,
                "download",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasShareProfile::class.java, profile),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, password),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasDirectoryEntry::class.java, entry),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(File::class.java, destination),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasDownloadCancellation::class.java, cancellation),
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

    @org.robolectric.annotation.Implements(NasCachedArchiveStore::class)
    internal class ShadowNasCachedStoreSpy {
        @org.robolectric.annotation.RealObject
        internal lateinit var realObject: NasCachedArchiveStore

        @org.robolectric.annotation.Implementation
        @JvmName("prepareForReading")
        internal fun prepareForReading(
            context: android.content.Context,
            file: File,
            profile: NasShareProfile,
            entry: NasDirectoryEntry,
            downloaded: Boolean
        ) {
            NasTestDownloadBridge.prepareDownloadedFlags.add(downloaded)
            org.robolectric.shadow.api.Shadow.directlyOn<Any?, NasCachedArchiveStore>(
                realObject,
                NasCachedArchiveStore::class.java,
                "prepareForReading",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.content.Context::class.java, context),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(File::class.java, file),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasShareProfile::class.java, profile),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(NasDirectoryEntry::class.java, entry),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, downloaded)
            )
        }
    }

    @Test
    fun versionCheckAfterCopyPreventsReplacingThePreviousFile() {
        val destination = temp.newFile("book.cbz").apply { writeText("previous") }
        var bytesWritten = 0L
        assertThrows(NasShareArchiveDownloader.RemoteVersionChangedException::class.java) {
            NasShareArchiveDownloader.writeDownload(
                destination, 6, NasDownloadCancellation(), null, true,
                onProgress = { bytes, _ -> bytesWritten = bytes }
            ) { receive ->
                "sample".byteInputStream().use {
                    receive(6, it) {
                        assertEquals(6L, bytesWritten)
                        throw NasShareArchiveDownloader.RemoteVersionChangedException()
                    }
                }
            }
        }
        assertEquals("previous", destination.readText())
        assertEquals(listOf(destination), temp.root.listFiles()?.toList())
    }

    @Test
    fun localPublicationKeepsAFileCreatedDuringDownload() {
        val destination = File(temp.root, "book.cbz")
        assertThrows(IOException::class.java) {
            write(destination, NasDownloadCancellation(), onProgress = { bytes, total ->
                if (bytes == total) destination.writeText("existing")
            })
        }
        assertEquals("existing", destination.readText())
        assertEquals(listOf(destination), temp.root.listFiles()?.toList())
    }

    @Test
    fun localDownloadDoesNotReuseAnOrdinaryFileThatAppearsBeforeCopying() {
        val destination = File(temp.root, "book.cbz")
        assertThrows(IOException::class.java) {
            NasShareArchiveDownloader.writeDownload(
                destination, 6, NasDownloadCancellation(), null, false, onProgress = { _, _ -> }
            ) { receive ->
                destination.writeText("other!")
                "sample".byteInputStream().use { receive(6, it) {} }
            }
        }
        assertEquals("other!", destination.readText())
        assertEquals(listOf(destination), temp.root.listFiles()?.toList())
    }

    @Test
    fun queuedPublicDownloadRejectsMarkedDestinationBeforeCreatingDirectory() {
        val app = RuntimeEnvironment.getApplication()
        val parent = temp.newFolder("library")
        val targetDirectory = File(parent, "downloads")
        val journal = NasPublicDownloadPartJournal(app, temp.root)
        assertTrue(PrivacyStore.addPrivacyDirectory(app, parent))
        assertThrows(IOException::class.java) {
            NasShareArchiveDownloader.writeDownload(
                File(targetDirectory, "book.cbz"), 6, NasDownloadCancellation(), null, false,
                onProgress = { _, _ -> error("Must not start copying") }, publicParts = journal
            ) { error("Must not open the remote file") }
        }
        assertFalse(targetDirectory.exists())
    }

    @Test
    fun publicDownloadRechecksBeforeCreatingStagingAfterOpeningTheRemoteFile() {
        val app = RuntimeEnvironment.getApplication()
        val directory = temp.newFolder("downloads")
        val journal = NasPublicDownloadPartJournal(app, temp.root)
        assertThrows(IOException::class.java) {
            NasShareArchiveDownloader.writeDownload(
                File(directory, "book.cbz"), 6, NasDownloadCancellation(), null, false,
                onProgress = { bytes, _ ->
                    assertEquals(0, bytes)
                    assertTrue(PrivacyStore.addPrivacyDirectory(app, directory))
                }, publicParts = journal
            ) { receive ->
                "sample".byteInputStream().use { receive(6, it) { error("Must not start copying") } }
            }
        }
        assertEquals(emptyList<File>(), directory.listFiles()?.toList())
        assertTrue(app.getSharedPreferences("nas_public_download_parts", 0).all.isEmpty())
    }

    @Test
    fun publicDownloadRechecksAfterRemoteVersionCheckAndCleansStagingOnDenial() {
        val app = RuntimeEnvironment.getApplication()
        val directory = temp.newFolder("downloads")
        val destination = File(directory, "book.cbz")
        val journal = NasPublicDownloadPartJournal(app, temp.root)
        assertThrows(IOException::class.java) {
            NasShareArchiveDownloader.writeDownload(
                destination, 6, NasDownloadCancellation(), null, false,
                onProgress = { _, _ -> }, publicParts = journal
            ) { receive ->
                "sample".byteInputStream().use { input ->
                    receive(6, input) {
                        assertEquals(1, directory.listFiles()?.count { it.name.endsWith(".part") })
                        assertTrue(PrivacyStore.addPrivacyDirectory(app, directory))
                    }
                }
            }
        }
        assertEquals(emptyList<File>(), directory.listFiles()?.toList())
        assertTrue(app.getSharedPreferences("nas_public_download_parts", 0).all.isEmpty())
    }

    @Test
    fun markCommittedDuringStagingRegistrationPreventsCreatingAndWritingThePart() {
        val app = RuntimeEnvironment.getApplication()
        val directory = temp.newFolder("downloads")
        val destination = File(directory, "book.cbz")
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val preferences = super.getSharedPreferences(name, mode)
                if (name != "nas_public_download_parts") return preferences
                return object : SharedPreferences by preferences {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = preferences.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                                editor.putBoolean(key, value)
                                return this
                            }

                            override fun commit(): Boolean {
                                assertTrue(editor.commit())
                                assertTrue(PrivacyStore.addPrivacyDirectory(app, directory))
                                return true
                            }
                        }
                    }
                }
            }
        }
        val journal = NasPublicDownloadPartJournal(context, temp.root)
        var copiedBytes = 0L
        assertThrows(NasShareArchiveDownloader.LocalDownloadPathException::class.java) {
            NasShareArchiveDownloader.writeDownload(
                destination, 6, NasDownloadCancellation(), null, false,
                onProgress = { bytes, _ -> copiedBytes = bytes }, publicParts = journal
            ) { receive -> "sample".byteInputStream().use { receive(6, it) {} } }
        }
        assertTrue(PrivacyStore.isUnderPrivacyDirectory(app, directory))
        assertEquals(0L, copiedBytes)
        assertEquals(emptyList<File>(), directory.listFiles()?.toList())
        assertTrue(app.getSharedPreferences("nas_public_download_parts", 0).all.isEmpty())
    }

    @Test
    fun markCommittedWhileWaitingToPublishPreventsMovingThePartAndClearsItsRecord() {
        val app = RuntimeEnvironment.getApplication()
        val directory = temp.newFolder("downloads")
        val destination = File(directory, "book.cbz")
        val journal = NasPublicDownloadPartJournal(app, temp.root)
        val cancellation = NasDownloadCancellation()
        val publicationLock = ReflectionHelpers.getField<Any>(cancellation, "lock")
        val verifying = CountDownLatch(1)
        val verificationMayFinish = CountDownLatch(1)
        val pending = FutureTask {
            NasShareArchiveDownloader.writeDownload(
                destination, 6, cancellation, null, false,
                onProgress = { _, _ -> }, publicParts = journal
            ) { receive ->
                "sample".byteInputStream().use { input ->
                    receive(6, input) {
                        verifying.countDown()
                        check(verificationMayFinish.await(10, TimeUnit.SECONDS))
                    }
                }
            }
        }
        val worker = Thread(pending, "nas-publication-test").apply { start() }
        try {
            assertTrue(verifying.await(10, TimeUnit.SECONDS))
            synchronized(publicationLock) {
                verificationMayFinish.countDown()
                fun isWaitingToPublish() = worker.state == Thread.State.BLOCKED &&
                    worker.stackTrace.any { it.methodName == "beginPublication" }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!isWaitingToPublish() && System.nanoTime() < deadline) Thread.sleep(5)
                assertTrue("Download should be waiting to enter publication", isWaitingToPublish())
                assertTrue(PrivacyStore.addPrivacyDirectory(app, directory))
            }
            val failure = assertThrows(ExecutionException::class.java) { pending.get(10, TimeUnit.SECONDS) }
            assertTrue(failure.cause is NasShareArchiveDownloader.LocalDownloadPathException)
            assertEquals(emptyList<File>(), directory.listFiles()?.toList())
            assertTrue(app.getSharedPreferences("nas_public_download_parts", 0).all.isEmpty())
        } finally {
            verificationMayFinish.countDown()
            worker.join(10000)
        }
    }

    @Test
    fun publicDownloadPublishesAndClearsStagingRecordForOrdinaryDirectory() {
        val app = RuntimeEnvironment.getApplication()
        val directory = temp.newFolder("downloads")
        val destination = File(directory, "book.cbz")
        val journal = NasPublicDownloadPartJournal(app, temp.root)
        val result = NasShareArchiveDownloader.writeDownload(
            destination, 6, NasDownloadCancellation(), null, false,
            onProgress = { _, _ -> }, publicParts = journal
        ) { receive -> "sample".byteInputStream().use { receive(6, it) {} } }
        assertEquals(destination, result)
        assertEquals("sample", destination.readText())
        assertEquals(listOf(destination), directory.listFiles()?.toList())
        assertTrue(app.getSharedPreferences("nas_public_download_parts", 0).all.isEmpty())
    }

    private fun write(
        destination: File,
        cancellation: NasDownloadCancellation,
        replaceExisting: Boolean = false,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        afterPublication: () -> Unit = {}
    ): File = NasShareArchiveDownloader.writeDownload(
        destination, 6, cancellation, null, replaceExisting, onProgress
    ) { receive ->
        "sample".byteInputStream().use { receive(6, it) {} }
        afterPublication()
    }
}

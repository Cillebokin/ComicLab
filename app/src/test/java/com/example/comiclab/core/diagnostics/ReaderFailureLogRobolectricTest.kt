package com.example.comiclab.core.diagnostics

import com.example.comiclab.core.store.PrivacyStore
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReaderFailureLogRobolectricTest {
    @get:Rule val storage = TemporaryFolder()

    @Test fun ordinaryLogEmissionFinishesBeforeConcurrentPrivacyMarkCommits() {
        val app = RuntimeEnvironment.getApplication()
        val directory = storage.newFolder("pending-private")
        val comic = File(directory, "pending-private.cbz").apply { writeText("fixture") }
        val failure = IOException("Cannot open ${comic.path}")
        val logger = ReaderFailureLog(app, comic)
        val tag = "ReaderFailureEmissionTest"
        val beforeEmission = CountDownLatch(1)
        val allowEmission = CountDownLatch(1)
        val markRequested = CountDownLatch(1)
        val logThread = ThreadLocal<Boolean>()
        val executor = Executors.newFixedThreadPool(2)
        ShadowLog.setTimeSupplier {
            if (logThread.get() == true) {
                beforeEmission.countDown()
                check(allowEmission.await(10, TimeUnit.SECONDS))
            }
            "test"
        }
        try {
            val log = executor.submit {
                logThread.set(true)
                try {
                    logger.error(tag, "Read failed", failure)
                } finally {
                    logThread.remove()
                }
            }
            assertTrue(beforeEmission.await(10, TimeUnit.SECONDS))
            assertTrue(ShadowLog.getLogsForTag(tag).isEmpty())
            val mark = executor.submit<Boolean> {
                markRequested.countDown()
                PrivacyStore.addPrivacyDirectory(app, directory)
            }
            assertTrue(markRequested.await(10, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { mark.get(500, TimeUnit.MILLISECONDS) }

            allowEmission.countDown()
            log.get(10, TimeUnit.SECONDS)
            assertTrue(mark.get(10, TimeUnit.SECONDS))
            assertTrue(ShadowLog.getLogsForTag(tag).single().msg.contains("Cannot open ${comic.path}"))

            logger.error(tag, "Read failed after marking", failure)
            val protected = ShadowLog.getLogsForTag(tag).last()
            assertNull(protected.throwable)
            assertFalse(protected.msg.contains(comic.name))
            assertTrue(protected.msg.contains("java.io.IOException"))
        } finally {
            allowEmission.countDown()
            executor.shutdown()
            check(executor.awaitTermination(10, TimeUnit.SECONDS))
            ShadowLog.setTimeSupplier(null)
        }
    }

    @Test fun markCanCommitDuringTraceFormattingAndTheLogThenUsesRedaction() {
        val app = RuntimeEnvironment.getApplication()
        val directory = storage.newFolder("pending-private")
        val comic = File(directory, "pending-private.cbz").apply { writeText("fixture") }
        val logger = ReaderFailureLog(app, comic)
        val tag = "ReaderFailureFormattingTest"
        val formatting = CountDownLatch(1)
        val allowFormatting = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val failure = object : IOException("Cannot open ${comic.path}") {
            override fun getLocalizedMessage(): String? {
                formatting.countDown()
                check(allowFormatting.await(10, TimeUnit.SECONDS))
                return super.getLocalizedMessage()
            }
        }
        try {
            val log = executor.submit { logger.error(tag, "Read failed", failure) }
            assertTrue(formatting.await(10, TimeUnit.SECONDS))
            val mark = executor.submit<Boolean> { PrivacyStore.addPrivacyDirectory(app, directory) }
            assertTrue(mark.get(5, TimeUnit.SECONDS))
            allowFormatting.countDown()
            log.get(10, TimeUnit.SECONDS)
            val logged = ShadowLog.getLogsForTag(tag).single()
            assertFalse(logged.msg.contains(comic.name))
            assertTrue(logged.msg.contains("Throwable:"))
        } finally {
            allowFormatting.countDown()
            executor.shutdown()
            check(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }
}

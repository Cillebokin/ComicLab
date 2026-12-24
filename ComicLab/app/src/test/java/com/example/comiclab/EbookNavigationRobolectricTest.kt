package com.example.comiclab

import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import com.example.comiclab.ebook.html.ebookAnchorFromUrl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EbookNavigationRobolectricTest {
    @Test fun queuedProgressFromBeforeANativeJumpCannotOverwriteItsNewTarget() {
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(EbookReaderActivity::class.java,
            Intent(context, EbookReaderActivity::class.java)).create()
        try {
            val activity = controller.get()
            val session = object : com.example.comiclab.ebook.EbookSession {
                override val book = com.example.comiclab.ebook.EbookBook("book", null, (0 until 10).map {
                    com.example.comiclab.ebook.EbookChapter(it, "chapter", "")
                }, emptyList())
                override fun openResource(resourceId: String): java.io.InputStream? = null
                override fun close() {}
            }
            EbookReaderActivity::class.java.getDeclaredField("session").apply { isAccessible = true; set(activity, session) }
            EbookReaderActivity::class.java.getDeclaredField("pageReady").apply { isAccessible = true; setBoolean(activity, true) }
            val bridgeType = Class.forName("com.example.comiclab.EbookReaderActivity\$ReaderBridge")
            val bridge = bridgeType.declaredConstructors.single().apply { isAccessible = true }.newInstance(activity)
            val report = bridgeType.getDeclaredMethod("reportProgress", Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }
            val thread = Thread { report.invoke(bridge, 0, 0f, 0) }.apply { start() }
            thread.join(2000)
            assertFalse(thread.isAlive)
            activity.progressForTest = com.example.comiclab.ebook.EbookProgress(7, 0.8f)
            EbookReaderActivity::class.java.getDeclaredField("navigationToken").apply { isAccessible = true; setInt(activity, 1) }
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(com.example.comiclab.ebook.EbookProgress(7, 0.8f), activity.progressForTest)
            report.invoke(bridge, 8, 0.4f, 1)
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(com.example.comiclab.ebook.EbookProgress(8, 0.4f), activity.progressForTest)
        } finally { controller.destroy() }
    }

    @Test fun onlyCurrentBookAnchorsAreAccepted() {
        assertEquals("chapter-1-a-6e6f7465", ebookAnchorFromUrl(Uri.parse("https://comiclab.invalid/#chapter-1-a-6e6f7465")))
        assertEquals("chapter-0", ebookAnchorFromUrl(Uri.parse("#chapter-0")))
        listOf("https://external/#chapter-1", "file:///book#chapter-1", "javascript:bad()",
            "https://comiclab.invalid/other#chapter-1", "https://comiclab.invalid/?x=1#chapter-1",
            "https://user@comiclab.invalid/#chapter-1", "https://comiclab.invalid/#unexpected").forEach {
            assertNull(it, ebookAnchorFromUrl(Uri.parse(it)))
        }
    }

    @Test fun clickJumpsInsideTheExistingDocumentAndExternalNavigationDoesNotExecuteScript() {
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(EbookReaderActivity::class.java,
            Intent(context, EbookReaderActivity::class.java)).create()
        try {
            val activity = controller.get()
            EbookReaderActivity::class.java.getDeclaredField("pageReady").apply { isAccessible = true; setBoolean(activity, true) }
            val web = activity.findViewById<WebView>(R.id.webEbookReader)
            val shadow = Shadows.shadowOf(web)
            val client = shadow.webViewClient
            val previousUrl = shadow.lastLoadedUrl
            assertTrue(client.shouldOverrideUrlLoading(web, request("https://comiclab.invalid/#chapter-1-a-6e6f7465")))
            assertEquals("window.comicLabNavigationToken=1;window.jumpToComicLabAnchor(\"chapter-1-a-6e6f7465\");", shadow.lastEvaluatedJavascript)
            assertEquals("navigation must not load another document", previousUrl, shadow.lastLoadedUrl)
            val script = shadow.lastEvaluatedJavascript
            client.shouldOverrideUrlLoading(web, request("https://external/#chapter-2"))
            client.shouldOverrideUrlLoading(web, request("https://comiclab.invalid/#chapter-2", mainFrame = false))
            assertEquals(script, shadow.lastEvaluatedJavascript)
        } finally { controller.destroy() }
    }

    @Test fun readerProgressTextCapsIncompleteNearEndAtNinetyNineAndShowsHundredOnlyAtTrueEnd() {
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(EbookReaderActivity::class.java,
            Intent(context, EbookReaderActivity::class.java)).create()
        try {
            val activity = controller.get()
            val sessionField = EbookReaderActivity::class.java.getDeclaredField("session").apply { isAccessible = true }
            val updateControls = EbookReaderActivity::class.java.getDeclaredMethod(
                "updateProgressControls",
                com.example.comiclab.ebook.EbookProgress::class.java
            ).apply { isAccessible = true }
            val tvProgress = activity.findViewById<android.widget.TextView>(R.id.tvEbookReaderProgress)

            fun sessionOf(chapters: Int) = object : com.example.comiclab.ebook.EbookSession {
                override val book = com.example.comiclab.ebook.EbookBook(
                    "book",
                    null,
                    (0 until chapters).map { com.example.comiclab.ebook.EbookChapter(it, "ch$it", "") },
                    emptyList()
                )
                override fun openResource(resourceId: String): java.io.InputStream? = null
                override fun close() {}
            }

            sessionField.set(activity, sessionOf(100))
            updateControls.invoke(activity, com.example.comiclab.ebook.EbookProgress(99, 0.6f))
            assertEquals(
                activity.getString(R.string.ebook_reader_progress_value, 99f, 100, 100),
                tvProgress.text.toString()
            )

            sessionField.set(activity, sessionOf(3_000))
            val startLast3000 = com.example.comiclab.ebook.EbookProgress(2_999, 0f)
            activity.progressForTest = startLast3000
            updateControls.invoke(activity, startLast3000)
            val slider = activity.findViewById<android.widget.SeekBar>(R.id.sliderEbookReaderProgress)
            assertEquals(999, slider.progress)
            assertEquals(
                activity.getString(R.string.ebook_reader_progress_value, 99f, 3_000, 3_000),
                tvProgress.text.toString()
            )

            // 通过真实 MotionEvent 验证：320px/620px/800px 宽度下，在滑块中心及偏右 2px 处原地按下并松开都不跳页。
            EbookReaderActivity::class.java.getDeclaredField("pageReady").apply { isAccessible = true; setBoolean(activity, true) }
            val web = activity.findViewById<WebView>(R.id.webEbookReader)
            val webShadow = Shadows.shadowOf(web)
            val thumb = android.graphics.drawable.ShapeDrawable(android.graphics.drawable.shapes.OvalShape()).apply {
                intrinsicWidth = 16
                intrinsicHeight = 16
            }
            slider.thumb = thumb
            slider.setPadding(16, 0, 16, 0)
            slider.thumbOffset = 8

            fun dispatchTouch(action: Int, x: Float, y: Float, downTime: Long, eventTime: Long) {
                val event = android.view.MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
                try {
                    slider.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }

            for (width in listOf(320, 620, 800)) {
                slider.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(48, android.view.View.MeasureSpec.EXACTLY)
                )
                slider.layout(0, 0, width, 48)
                val available = (width - slider.paddingLeft - slider.paddingRight).toFloat()
                val centerX = slider.paddingLeft + available * (999f / 1_000f)

                for (offsetPx in listOf(0f, 2f)) {
                    val jsBefore = webShadow.lastEvaluatedJavascript
                    val downTime = android.os.SystemClock.uptimeMillis()
                    dispatchTouch(android.view.MotionEvent.ACTION_DOWN, centerX + offsetPx, 24f, downTime, downTime)
                    dispatchTouch(android.view.MotionEvent.ACTION_UP, centerX + offsetPx, 24f, downTime, downTime + 40L)
                    assertEquals("width=$width offset=$offsetPx should stay at chapter start", startLast3000, activity.progressForTest)
                    assertEquals("width=$width offset=$offsetPx should keep slider at 999", 999, slider.progress)
                    assertEquals(
                        activity.getString(R.string.ebook_reader_progress_value, 99f, 3_000, 3_000),
                        tvProgress.text.toString()
                    )
                    assertEquals("width=$width offset=$offsetPx must not navigate WebView", jsBefore, webShadow.lastEvaluatedJavascript)
                }
            }

            // 1) 滑块偏右 2px 按下后被系统 ACTION_CANCEL 取消 -> 保持 999、不跳页、不写存储。
            val bookFile = java.io.File.createTempFile("cancel-slider-test", ".txt", context.cacheDir)
            try {
                EbookReaderActivity::class.java.getDeclaredField("bookFile").apply { isAccessible = true; set(activity, bookFile) }
                com.example.comiclab.core.store.EbookProgressStore.clear(context, bookFile)
                slider.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(620, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(48, android.view.View.MeasureSpec.EXACTLY)
                )
                slider.layout(0, 0, 620, 48)
                val cancelAvailable = (620 - slider.paddingLeft - slider.paddingRight).toFloat()
                val cancelCenterX = slider.paddingLeft + cancelAvailable * (999f / 1_000f)
                val jsBeforeCancel1 = webShadow.lastEvaluatedJavascript
                val cancelTime1 = android.os.SystemClock.uptimeMillis()
                dispatchTouch(android.view.MotionEvent.ACTION_DOWN, cancelCenterX + 2f, 24f, cancelTime1, cancelTime1)
                dispatchTouch(android.view.MotionEvent.ACTION_CANCEL, cancelCenterX + 2f, 24f, cancelTime1, cancelTime1 + 20L)
                assertEquals(startLast3000, activity.progressForTest)
                assertEquals(999, slider.progress)
                assertEquals(jsBeforeCancel1, webShadow.lastEvaluatedJavascript)
                assertNull(com.example.comiclab.core.store.EbookProgressStore.load(context, bookFile))

                // 2) 点击滑块外的轨道中段（非滑块内按下）应正常跳转。
                val tapTime = android.os.SystemClock.uptimeMillis()
                val midTrackX = slider.paddingLeft + cancelAvailable * 0.5f
                dispatchTouch(android.view.MotionEvent.ACTION_DOWN, midTrackX, 24f, tapTime, tapTime)
                dispatchTouch(android.view.MotionEvent.ACTION_UP, midTrackX, 24f, tapTime, tapTime + 40L)
                val midProgress = com.example.comiclab.ebook.EbookProgress(1_500, 0f)
                assertEquals(midProgress, activity.progressForTest)
                assertEquals(500, slider.progress)
                assertTrue(webShadow.lastEvaluatedJavascript.orEmpty().contains("restoreComicLabProgress(1500,0.0)"))
                assertEquals(midProgress, com.example.comiclab.core.store.EbookProgressStore.load(context, bookFile))

                // 3) 从 500 向右拖动 40px 后收到 ACTION_CANCEL -> 保持 500、不跳转、存储仍是 midProgress。
                val jsBeforeCancel2 = webShadow.lastEvaluatedJavascript
                val cancelTime2 = android.os.SystemClock.uptimeMillis()
                dispatchTouch(android.view.MotionEvent.ACTION_DOWN, midTrackX, 24f, cancelTime2, cancelTime2)
                dispatchTouch(android.view.MotionEvent.ACTION_MOVE, midTrackX + 40f, 24f, cancelTime2, cancelTime2 + 20L)
                dispatchTouch(android.view.MotionEvent.ACTION_CANCEL, midTrackX + 40f, 24f, cancelTime2, cancelTime2 + 40L)
                assertEquals(midProgress, activity.progressForTest)
                assertEquals(500, slider.progress)
                assertEquals(jsBeforeCancel2, webShadow.lastEvaluatedJavascript)
                assertEquals(midProgress, com.example.comiclab.core.store.EbookProgressStore.load(context, bookFile))

                // 4) 点击轨道其他位置后收到 ACTION_CANCEL -> 保持 500、不跳转、存储仍是 midProgress。
                val jsBeforeCancel3 = webShadow.lastEvaluatedJavascript
                val cancelTime3 = android.os.SystemClock.uptimeMillis()
                val leftTrackX = slider.paddingLeft + cancelAvailable * 0.2f
                dispatchTouch(android.view.MotionEvent.ACTION_DOWN, leftTrackX, 24f, cancelTime3, cancelTime3)
                dispatchTouch(android.view.MotionEvent.ACTION_CANCEL, leftTrackX, 24f, cancelTime3, cancelTime3 + 20L)
                assertEquals(midProgress, activity.progressForTest)
                assertEquals(500, slider.progress)
                assertEquals(jsBeforeCancel3, webShadow.lastEvaluatedJavascript)
                assertEquals(midProgress, com.example.comiclab.core.store.EbookProgressStore.load(context, bookFile))

                // 5) 从滑块内按下并有效拖动到终点（1000）松开后，正常跳至书末并显示 100%。
                val dragTime = android.os.SystemClock.uptimeMillis()
                val rightEdgeX = (slider.width - slider.paddingRight).toFloat()
                dispatchTouch(android.view.MotionEvent.ACTION_DOWN, midTrackX, 24f, dragTime, dragTime)
                dispatchTouch(android.view.MotionEvent.ACTION_MOVE, rightEdgeX, 24f, dragTime, dragTime + 30L)
                dispatchTouch(android.view.MotionEvent.ACTION_UP, rightEdgeX, 24f, dragTime, dragTime + 60L)
                assertEquals(com.example.comiclab.ebook.EbookProgress(2_999, 1f), activity.progressForTest)
                assertEquals(1_000, slider.progress)
                assertEquals(
                    activity.getString(R.string.ebook_reader_progress_value, 100f, 3_000, 3_000),
                    tvProgress.text.toString()
                )
                assertTrue(webShadow.lastEvaluatedJavascript.orEmpty().contains("restoreComicLabProgress(2999,1.0)"))
            } finally {
                com.example.comiclab.core.store.EbookProgressStore.clear(context, bookFile)
                bookFile.delete()
            }
        } finally { controller.destroy() }
    }

    private fun request(value: String, mainFrame: Boolean = true) = object : WebResourceRequest {
        override fun getUrl() = Uri.parse(value)
        override fun isForMainFrame() = mainFrame
        override fun isRedirect() = false
        override fun hasGesture() = true
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }
}

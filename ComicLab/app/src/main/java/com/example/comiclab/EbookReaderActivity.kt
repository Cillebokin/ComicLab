package com.example.comiclab

import com.example.comiclab.ui.privacy.ReaderSourcePrivacy

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.RenderProcessGoneDetail
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.ebook.EbookContentsEntry
import com.example.comiclab.ebook.EbookProgress
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.ebook.EbookReaderProgressMapper
import com.example.comiclab.ebook.EbookSession
import com.example.comiclab.ebook.EbookSessionFactory
import com.example.comiclab.ebook.PreparedEbookDocument
import com.example.comiclab.ebook.EbookContentLimitException
import com.example.comiclab.ebook.html.EbookStyle
import com.example.comiclab.ebook.html.EBOOK_BASE_URL
import com.example.comiclab.ebook.html.ebookAnchorFromUrl
import com.example.comiclab.ebook.epub.EpubParseError
import com.example.comiclab.ebook.epub.EpubParseException
import com.example.comiclab.ebook.mobi.MobiParseException
import com.example.comiclab.ebook.mobi.MobiParseError
import com.example.comiclab.ui.reader.common.ReaderBrightnessController
import com.example.comiclab.ui.reader.common.ReaderControlsController
import com.example.comiclab.ui.reader.common.ReaderToolbarStatusController
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.Executors

class EbookReaderActivity : AppCompatActivity() {

    private lateinit var rootView: View
    private lateinit var layoutEbookToolbar: View
    private var readerToolbarStatusController: ReaderToolbarStatusController? = null
    private lateinit var layoutEbookReaderProgress: View
    private lateinit var tvTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var webReader: WebView
    private lateinit var btnContents: Button
    private lateinit var sliderReaderProgress: SeekBar
    private lateinit var tvReaderProgress: TextView
    private lateinit var sliderScreenBrightness: SeekBar
    private lateinit var checkboxCustomBrightness: CheckBox
    private lateinit var readerBrightnessController: ReaderBrightnessController

    private val loadExecutor = Executors.newSingleThreadExecutor()
    private val sourcePrivacy = ReaderSourcePrivacy(this) { maySaveLastPosition ->
        if (maySaveLastPosition) persistCurrentProgress(force = true)
        pageReady = false
        progressSaveHandler.removeCallbacks(savePendingProgress)
        loadExecutor.shutdownNow()
        if (!webReaderDestroyed) webReader.stopLoading()
    }
    @Volatile
    private var loadGeneration = 0
    @Volatile
    private var session: EbookSession? = null
    @Volatile
    private var preparedDocument: PreparedEbookDocument? = null
    private var bookFile: File? = null
    private val style by lazy { EbookStyle(
        previousChapterLabel = getString(R.string.ebook_previous_chapter),
        nextChapterLabel = getString(R.string.ebook_next_chapter)) }
    private var currentProgress: EbookProgress? = null
    private var pageReady = false
    @Volatile
    private var navigationToken = 0
    @Volatile
    private var webReaderDestroyed = false
    private var rendererErrorDialog: AlertDialog? = null
    private val progressSaveHandler = Handler(Looper.getMainLooper())
    private val savePendingProgress = Runnable { saveCurrentProgress(force = false) }
    private var lastProgressSavedAt: Long? = null
    private var isUpdatingProgressControls = false
    private var isDraggingReaderProgress = false
    private var sliderDragStartProgress = 0
    private var sliderTouchStartedOnThumb = false
    private var sliderTouchDownX = 0f
    private var sliderTouchDragged = false
    private var sliderTouchCancelled = false
    private lateinit var readerControlsController: ReaderControlsController
    private val readerControlsVisible: Boolean
        get() = if (::readerControlsController.isInitialized) {
            readerControlsController.isVisible
        } else {
            true
        }
    private var autoHideSystemBarsEnabled = true

    @Volatile
    private var destroyed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ebook_reader)
        applyKeepScreenOnSetting()
        autoHideSystemBarsEnabled = AppSettings.isAutoHideSystemBarsEnabled(this)

        rootView = findViewById(R.id.main)
        layoutEbookToolbar = findViewById(R.id.layoutEbookToolbar)
        readerToolbarStatusController = ReaderToolbarStatusController(
            context = this,
            clockView = findViewById(R.id.tvEbookClock),
            batteryContainer = findViewById(R.id.layoutEbookBattery),
            batteryIconView = findViewById(R.id.imgEbookBattery),
            batteryTextView = findViewById(R.id.tvEbookBattery)
        )
        layoutEbookReaderProgress = findViewById(R.id.layoutEbookReaderProgress)
        tvTitle = findViewById(R.id.tvEbookReaderTitle)
        tvStatus = findViewById(R.id.tvEbookReaderStatus)
        webReader = findViewById(R.id.webEbookReader)
        btnContents = findViewById(R.id.btnEbookContents)
        sliderReaderProgress = findViewById(R.id.sliderEbookReaderProgress)
        tvReaderProgress = findViewById(R.id.tvEbookReaderProgress)
        sliderScreenBrightness = findViewById(R.id.sliderEbookScreenBrightness)
        checkboxCustomBrightness = findViewById(R.id.checkboxEbookCustomBrightness)

        readerControlsController = ReaderControlsController(
            window = window,
            rootView = rootView,
            toolbar = layoutEbookToolbar,
            progressPanel = layoutEbookReaderProgress,
            onControlsShown = {
                updateBrightnessControls()
                readerToolbarStatusController?.refresh()
            }
        )
        readerControlsController.setAutoHideSystemBarsEnabled(autoHideSystemBarsEnabled)

        configureImmersiveSystemBars()
        configureWebView()
        configureActions()
        configureProgressControls()
        configureBrightnessControls()

        val file = intent.getStringExtra(EXTRA_BOOK_PATH)?.let(::File)
        if (file != null && !sourcePrivacy.bind(file)) return
        if (file == null || !file.isFile) {
            showError(getString(R.string.message_invalid_file))
            return
        }

        bookFile = file
        val shouldStartFromBeginning = savedInstanceState == null &&
            intent.getBooleanExtra(EXTRA_START_FROM_BEGINNING, false)
        if (shouldStartFromBeginning) {
            if (!AppSettings.isIncognitoModeEnabled(this)) {
                EbookProgressStore.clear(this, file)
            }
            currentProgress = null
        } else if (savedInstanceState?.getBoolean(STATE_HAS_SAVED_PROGRESS) == true) {
            currentProgress = if (savedInstanceState.getBoolean(STATE_PROGRESS_PRESENT)) {
                EbookProgress(
                    chapterIndex = savedInstanceState.getInt(STATE_PROGRESS_CHAPTER, 0),
                    scrollFraction = savedInstanceState.getFloat(STATE_PROGRESS_FRACTION, 0f),
                    coordinateVersion = savedInstanceState.getInt(STATE_PROGRESS_COORDINATE_VERSION, 2)
                ).normalized()
            } else {
                null
            }
        } else {
            currentProgress = EbookProgressStore.load(this, file)
        }
        tvTitle.text = file.nameWithoutExtension
        updateProgressControls(currentProgress)
        loadBook(file)
        showReaderControlsTemporarily()
    }

    override fun onStart() {
        super.onStart()
        sourcePrivacy.checkAccess()
    }

    override fun onResume() {
        super.onResume()
        if (!sourcePrivacy.checkAccess()) return
        autoHideSystemBarsEnabled = AppSettings.isAutoHideSystemBarsEnabled(this)
        readerControlsController.setAutoHideSystemBarsEnabled(autoHideSystemBarsEnabled)
        applyKeepScreenOnSetting()
        applyReaderBrightnessSetting()
        updateBrightnessControls()
        readerToolbarStatusController?.start()
        if (readerControlsVisible) {
            showReaderControlsTemporarily()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::readerControlsController.isInitialized) {
            readerControlsController.onWindowFocusChanged(hasFocus)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val progress = currentProgress
        outState.putBoolean(STATE_HAS_SAVED_PROGRESS, true)
        if (progress != null) {
            outState.putBoolean(STATE_PROGRESS_PRESENT, true)
            outState.putInt(STATE_PROGRESS_CHAPTER, progress.chapterIndex)
            outState.putFloat(STATE_PROGRESS_FRACTION, progress.scrollFraction)
            outState.putInt(STATE_PROGRESS_COORDINATE_VERSION, progress.coordinateVersion)
        } else {
            outState.putBoolean(STATE_PROGRESS_PRESENT, false)
        }
    }

    override fun onPause() {
        readerToolbarStatusController?.stop()
        readerControlsController.cancelAutoHide()
        saveCurrentProgress(force = true)
        restoreSystemBrightness()
        super.onPause()
    }

    override fun onStop() {
        saveCurrentProgress(force = true)
        super.onStop()
    }

    override fun onDestroy() {
        destroyed = true
        sourcePrivacy.close()
        progressSaveHandler.removeCallbacks(savePendingProgress)
        loadGeneration++
        readerToolbarStatusController?.close()
        readerToolbarStatusController = null
        readerControlsController.close()
        rendererErrorDialog?.dismiss()
        rendererErrorDialog = null
        if (!webReaderDestroyed) {
            webReaderDestroyed = true
            webReader.removeJavascriptInterface(JS_BRIDGE_NAME)
            webReader.stopLoading()
            (webReader.parent as? ViewGroup)?.removeView(webReader)
            webReader.destroy()
        }
        preparedDocument?.close() ?: session?.close()
        preparedDocument = null
        session = null
        restoreSystemBrightness()
        loadExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun configureActions() {
        val tapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean {
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    handleReaderTap()
                    return true
                }
            }
        )
        webReader.setOnTouchListener { _, event ->
            tapDetector.onTouchEvent(event)
            false
        }
        btnContents.setOnClickListener {
            showReaderControlsTemporarily()
            showContents()
        }
    }

    private fun configureImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, rootView).systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        val toolbarInitialMarginTop =
            (layoutEbookToolbar.layoutParams as FrameLayout.LayoutParams).topMargin
        val progressInitialMarginBottom =
            (layoutEbookReaderProgress.layoutParams as FrameLayout.LayoutParams).bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (layoutEbookToolbar.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = toolbarInitialMarginTop + systemBars.top
                layoutEbookToolbar.layoutParams = this
            }
            (layoutEbookReaderProgress.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = progressInitialMarginBottom + systemBars.bottom
                layoutEbookReaderProgress.layoutParams = this
            }
            insets
        }
        ViewCompat.requestApplyInsets(rootView)
    }

    private fun handleReaderTap() {
        if (readerControlsVisible) {
            setReaderControlsVisible(false)
        } else {
            showReaderControlsTemporarily()
        }
    }

    private fun showReaderControlsTemporarily() {
        readerControlsController.showTemporarily()
    }

    private fun setReaderControlsVisible(visible: Boolean) {
        readerControlsController.setVisible(visible)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun configureProgressControls() {
        sliderReaderProgress.max = EbookReaderProgressMapper.SLIDER_MAX
        val sliderTouchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        sliderReaderProgress.setOnTouchListener { view, event ->
            val seekBar = view as SeekBar
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sliderTouchStartedOnThumb = isTouchInsideSliderThumb(seekBar, event.x, event.y)
                    sliderTouchDownX = event.x
                    sliderTouchDragged = false
                    sliderTouchCancelled = false
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    if (sliderTouchStartedOnThumb &&
                        kotlin.math.abs(event.x - sliderTouchDownX) >= sliderTouchSlop
                    ) {
                        sliderTouchDragged = true
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    sliderTouchCancelled = true
                    sliderTouchStartedOnThumb = false
                    sliderTouchDragged = false
                }
            }
            false
        }
        checkboxCustomBrightness.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val sideControlWidth = checkboxCustomBrightness.width
            if (sideControlWidth > 0) {
                val layoutParams = tvReaderProgress.layoutParams
                if (layoutParams.width != sideControlWidth) {
                    layoutParams.width = sideControlWidth
                    tvReaderProgress.layoutParams = layoutParams
                }
            }
        }
        sliderReaderProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && !isUpdatingProgressControls) {
                    if (sliderTouchStartedOnThumb && !sliderTouchDragged) {
                        return
                    }
                    updateProgressText(
                        EbookReaderProgressMapper.fromSlider(progress, session?.book?.chapters?.size ?: 0)
                    )
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                isDraggingReaderProgress = true
                sliderDragStartProgress = seekBar.progress
                sliderTouchCancelled = false
                readerControlsController.cancelAutoHide()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                isDraggingReaderProgress = false
                val cancelled = sliderTouchCancelled || (sliderTouchStartedOnThumb && !sliderTouchDragged)
                sliderTouchCancelled = false
                sliderTouchStartedOnThumb = false
                sliderTouchDragged = false
                if (cancelled || seekBar.progress == sliderDragStartProgress) {
                    updateProgressControls(currentProgress)
                    showReaderControlsTemporarily()
                    return
                }
                val chapterCount = session?.book?.chapters?.size ?: return
                val target = EbookReaderProgressMapper.fromSlider(seekBar.progress, chapterCount)
                currentProgress = target
                updateProgressControls(target)
                if (pageReady) {
                    navigateReader(
                        "javascript:window.restoreComicLabProgress(${target.chapterIndex},${target.scrollFraction});",
                    )
                }
                saveCurrentProgress(force = true)
                showReaderControlsTemporarily()
            }
        })
        updateProgressControls(currentProgress)
    }

    private fun isTouchInsideSliderThumb(seekBar: SeekBar, touchX: Float, touchY: Float): Boolean {
        if (touchY < 0f || touchY > seekBar.height.toFloat()) return false
        val max = seekBar.max
        if (max <= 0) return false
        val thumbBounds = seekBar.thumb?.bounds
        if (thumbBounds != null && !thumbBounds.isEmpty) {
            val offsetX = (seekBar.paddingLeft - seekBar.thumbOffset).toFloat()
            if (touchX in (thumbBounds.left + offsetX)..(thumbBounds.right + offsetX)) {
                return true
            }
        }
        val availableWidth = (seekBar.width - seekBar.paddingLeft - seekBar.paddingRight).toFloat()
        if (availableWidth <= 0f) return false
        val ratio = (seekBar.progress.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        val thumbCenterX = if (seekBar.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            seekBar.width - seekBar.paddingRight - availableWidth * ratio
        } else {
            seekBar.paddingLeft + availableWidth * ratio
        }
        val thumbHalfWidth = maxOf(
            (thumbBounds?.width() ?: 0) / 2f,
            (seekBar.thumb?.intrinsicWidth ?: 0) / 2f,
            DEFAULT_SLIDER_THUMB_RADIUS_DP * resources.displayMetrics.density
        )
        return kotlin.math.abs(touchX - thumbCenterX) <= thumbHalfWidth
    }

    private fun updateProgressControls(progress: EbookProgress?) {
        if (!::sliderReaderProgress.isInitialized || !::tvReaderProgress.isInitialized) {
            return
        }

        val chapterCount = session?.book?.chapters?.size ?: 0
        val safeProgress = if (chapterCount > 0) {
            EbookReaderProgressMapper.clampToBook(progress ?: EbookProgress(0, 0f), chapterCount)
        } else {
            EbookProgress(0, 0f)
        }

        val display = EbookReaderProgressMapper.toDisplayProgress(safeProgress, chapterCount)
        isUpdatingProgressControls = true
        sliderReaderProgress.max = display.sliderMax
        sliderReaderProgress.isEnabled = chapterCount > 0
        sliderReaderProgress.progress = display.sliderProgress
        isUpdatingProgressControls = false
        updateProgressText(safeProgress)
    }

    private fun updateProgressText(progress: EbookProgress) {
        val chapterCount = session?.book?.chapters?.size ?: return
        val safeProgress = EbookReaderProgressMapper.clampToBook(progress, chapterCount)
        val percent = EbookReaderProgressMapper.displayPercent(safeProgress, chapterCount).toFloat()
        tvReaderProgress.text = getString(
            R.string.ebook_reader_progress_value,
            percent,
            safeProgress.chapterIndex + 1,
            chapterCount
        )
    }

    private fun configureBrightnessControls() {
        readerBrightnessController = ReaderBrightnessController(
            context = applicationContext,
            window = window,
            slider = sliderScreenBrightness,
            checkbox = checkboxCustomBrightness,
            onTrackingStarted = readerControlsController::cancelAutoHide,
            onTrackingStopped = readerControlsController::showTemporarily,
            onBrightnessChanged = readerControlsController::showTemporarily
        )
        readerBrightnessController.configure()
    }

    private fun updateBrightnessControls() {
        if (::readerBrightnessController.isInitialized) {
            readerBrightnessController.updateControls()
        }
    }

    private fun applyKeepScreenOnSetting() {
        if (AppSettings.isKeepScreenOnWhileReadingEnabled(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun applyReaderBrightnessSetting() {
        readerBrightnessController.applyReaderBrightnessSetting()
    }

    private fun restoreSystemBrightness() {
        readerBrightnessController.restoreSystemBrightness()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webReader.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
        }
        webReader.addJavascriptInterface(ReaderBridge(), JS_BRIDGE_NAME)
        webReader.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (destroyed || webReaderDestroyed || !sourcePrivacy.checkAccess()) return true
                pageReady = false
                webReaderDestroyed = true
                loadGeneration++
                loadExecutor.shutdownNow()
                saveCurrentProgress(force = true)
                preparedDocument?.close() ?: session?.close()
                preparedDocument = null
                session = null
                // 进程退出后的 WebView 只能移除并销毁；重试时由 Activity 重建新的实例。
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
                showError(getString(R.string.ebook_load_failed))
                val dialog = AlertDialog.Builder(this@EbookReaderActivity)
                    .setMessage(R.string.ebook_load_failed)
                    .setPositiveButton(R.string.retry) { _, _ -> if (sourcePrivacy.checkAccess()) recreate() }
                    .setNegativeButton(R.string.back) { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                    .create()
                rendererErrorDialog = dialog
                sourcePrivacy.showDialog(dialog)
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame && request.url.toString() == BASE_URL) return false
                if (request.isForMainFrame && pageReady && !destroyed && !webReaderDestroyed) {
                    ebookAnchorFromUrl(request.url)?.let { anchor ->
                        navigateReader("window.jumpToComicLabAnchor(${org.json.JSONObject.quote(anchor)});")
                    }
                }
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                if (!sourcePrivacy.canRead()) return blockedResponse()
                val uri = request.url
                if (request.isForMainFrame && uri.toString() == BASE_URL) {
                    val stream = preparedDocument?.openHtml() ?: return blockedResponse()
                    return WebResourceResponse("text/html", "UTF-8", stream)
                }
                if (!request.isForMainFrame && uri.toString() == BASE_URL + "ebook-chapters.js") {
                    return WebResourceResponse("application/javascript", "UTF-8", assets.open("ebook-chapters.js"))
                }
                val chapterIndex = if (!request.isForMainFrame && request.method == "GET" &&
                    uri.scheme == "https" && uri.host == "comiclab.invalid" && uri.port == -1 &&
                    uri.userInfo == null && uri.query == null && uri.fragment == null
                ) Regex("/chapters/([0-9]+)").matchEntire(uri.path.orEmpty())?.groupValues?.get(1)?.toIntOrNull() else null
                if (chapterIndex != null) {
                    val stream = preparedDocument?.openChapter(chapterIndex) ?: return blockedResponse()
                    return WebResourceResponse("text/html", "UTF-8", stream)
                }
                if (uri.scheme == RESOURCE_SCHEME) {
                    val currentSession = session ?: return null
                    val resourceId = uri.host ?: return null
                    val resource = currentSession.book.resources.firstOrNull { it.id == resourceId }
                        ?: return null
                    val stream = currentSession.openResource(resourceId) ?: return null
                    return WebResourceResponse(resource.mimeType, "binary", stream)
                }

                if (uri.scheme == "data" || uri.scheme == "about") {
                    return null
                }
                return blockedResponse()
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (destroyed || webReaderDestroyed || pageReady || url.substringBefore('#') != BASE_URL ||
                    !sourcePrivacy.checkAccess()
                ) return
                if (preparedDocument?.readFailed == true) {
                    pageReady = false
                    showError(getString(R.string.ebook_load_failed))
                    return
                }
                pageReady = true
                restoreProgress(currentProgress)
            }
        }
    }

    private fun loadBook(file: File) {
        val generation = ++loadGeneration
        val untitledBookTitle = getString(R.string.ebook_untitled_book)
        val untitledChapterTitle = getString(R.string.ebook_untitled_chapter)
        pageReady = false
        tvStatus.text = getString(R.string.ebook_loading)
        tvStatus.visibility = android.view.View.VISIBLE

        val failureLog = sourcePrivacy.failureLog
        runCatching {
            loadExecutor.execute {
                if (!sourcePrivacy.canRead()) return@execute
                val result = runCatching {
                    PreparedEbookDocument.prepare(
                        EbookSessionFactory.open(file, untitledBookTitle, untitledChapterTitle, failureLog),
                        cacheDir, style, failureLog = failureLog
                    )
                }
                if (destroyed || generation != loadGeneration || !sourcePrivacy.canRead()) {
                    result.getOrNull()?.close()
                    return@execute
                }

                runOnUiThread {
                    if (destroyed || generation != loadGeneration || !sourcePrivacy.checkAccess() || isFinishing) {
                        result.getOrNull()?.close()
                        return@runOnUiThread
                    }

                    result.onSuccess { preparedBook ->
                        preparedDocument?.close() ?: session?.close()
                        preparedDocument = preparedBook
                        session = preparedBook.session
                        if (!AppSettings.isIncognitoModeEnabled(this@EbookReaderActivity)) {
                            ReadingHistoryStore.record(this@EbookReaderActivity, file)
                        }
                        tvTitle.text = preparedBook.session.book.title
                        currentProgress = currentProgress?.let {
                            EbookReaderProgressMapper.clampToBook(
                                it,
                                preparedBook.session.book.chapters.size
                            )
                        }
                        updateProgressControls(currentProgress)
                        if (preparedBook.session.book.chapters.isEmpty()) {
                            showError(getString(R.string.ebook_empty))
                        } else {
                            loadHtml()
                        }
                    }.onFailure { error ->
                        showError(errorMessage(error))
                    }
                }
            }
        }.onFailure { error ->
            showError(errorMessage(error))
        }
    }

    private fun loadHtml() {
        pageReady = false
        webReader.loadUrl(BASE_URL)
    }

    private fun restoreProgress(progress: EbookProgress?) {
        if (!pageReady) return
        val chapterCount = session?.book?.chapters?.size ?: return
        val normalized = EbookReaderProgressMapper.clampToBook(
            progress ?: EbookProgress(0, 0f),
            chapterCount
        )
        val script = "javascript:window.restoreComicLabProgress(${normalized.chapterIndex},${normalized.scrollFraction},${normalized.coordinateVersion});"
        navigateReader(script)
    }

    private fun navigateReader(script: String) {
        if (!pageReady || destroyed || webReaderDestroyed || !sourcePrivacy.checkAccess()) return
        navigationToken++
        webReader.evaluateJavascript("window.comicLabNavigationToken=$navigationToken;" + script.removePrefix("javascript:"), null)
    }

    private fun saveCurrentProgress(force: Boolean) {
        if (sourcePrivacy.canRead()) persistCurrentProgress(force)
    }

    private fun persistCurrentProgress(force: Boolean) {
        if (AppSettings.isIncognitoModeEnabled(this)) return
        val file = bookFile ?: return
        val progress = currentProgress ?: return
        val now = SystemClock.uptimeMillis()
        val nextSaveAt = lastProgressSavedAt?.plus(MIN_PROGRESS_SAVE_INTERVAL_MS) ?: now
        if (!force && now < nextSaveAt) {
            // 保留原写入期限，执行时读取最新位置。
            if (!progressSaveHandler.hasCallbacks(savePendingProgress)) {
                progressSaveHandler.postAtTime(savePendingProgress, nextSaveAt)
            }
            return
        }
        progressSaveHandler.removeCallbacks(savePendingProgress)
        lastProgressSavedAt = now
        val chapterCount = session?.book?.chapters?.size?.takeIf { it > 0 }
        EbookProgressStore.save(this, file, progress, chapterCount)
    }

    // 测试接口：仅供 Robolectric 测试读取、注入阅读进度并触发强制保存，不参与运行时逻辑。
    internal var progressForTest: EbookProgress?
        get() = currentProgress
        set(value) {
            currentProgress = value
        }

    internal fun saveProgressForTest() {
        saveCurrentProgress(force = true)
    }

    private fun showContents() {
        if (!sourcePrivacy.checkAccess()) return
        val prepared = preparedDocument ?: return
        if (!pageReady) return
        val book = prepared.session.book
        val listedChapters = book.contents.mapTo(mutableSetOf(), EbookContentsEntry::chapterIndex)
        val entries = book.contents + book.chapters.mapNotNull { chapter ->
            if (chapter.index in listedChapters) null else EbookContentsEntry(chapter.title, chapter.index)
        }
        val titles = entries.mapIndexed { index, entry -> "${index + 1}. ${entry.title}" }.toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.ebook_contents)
            .setItems(titles) { _, which ->
                if (!sourcePrivacy.checkAccess()) return@setItems
                val entry = entries[which]
                val anchor = prepared.contentsAnchors[entry]
                if (anchor != null) {
                    navigateReader("window.jumpToComicLabAnchor(${org.json.JSONObject.quote(anchor)});")
                } else {
                    currentProgress = EbookProgress(entry.chapterIndex, 0f)
                    updateProgressControls(currentProgress)
                    saveCurrentProgress(force = true)
                    navigateReader("window.jumpToComicLabChapter(${entry.chapterIndex});")
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnDismissListener {
            if (!destroyed && sourcePrivacy.canRead()) {
                showReaderControlsTemporarily()
            }
        }
        sourcePrivacy.showDialog(dialog)
    }

    private fun showError(message: String) {
        tvStatus.text = message
        tvStatus.visibility = android.view.View.VISIBLE
    }

    private fun errorMessage(error: Throwable): String {
        return when (error) {
            is EbookContentLimitException -> getString(R.string.ebook_content_too_large)
            is MobiParseException -> when (error.reason) {
                MobiParseError.DRM_PROTECTED -> getString(R.string.ebook_drm_unsupported)
                MobiParseError.UNSUPPORTED_COMPRESSION,
                MobiParseError.UNSUPPORTED_FORMAT -> getString(R.string.ebook_format_unsupported)
                MobiParseError.EMPTY_BOOK -> getString(R.string.ebook_empty)
                MobiParseError.INVALID_FILE,
                MobiParseError.TRUNCATED_FILE,
                MobiParseError.INVALID_MOBI_HEADER,
                MobiParseError.INVALID_RECORD -> getString(R.string.ebook_corrupted)
            }
            is EpubParseException -> when (error.reason) {
                EpubParseError.ENCRYPTED -> getString(R.string.ebook_encrypted_unsupported)
                EpubParseError.EMPTY_BOOK -> getString(R.string.ebook_empty)
                EpubParseError.UNSUPPORTED_FORMAT -> getString(R.string.ebook_format_unsupported)
                EpubParseError.INVALID_FILE,
                EpubParseError.INVALID_ARCHIVE,
                EpubParseError.MISSING_MIMETYPE,
                EpubParseError.INVALID_CONTAINER,
                EpubParseError.INVALID_PACKAGE -> getString(R.string.ebook_corrupted)
            }
            else -> getString(R.string.ebook_load_failed)
        }
    }

    private fun blockedResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            403,
            "Blocked",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private inner class ReaderBridge {
        @JavascriptInterface
        fun reportProgress(chapterIndex: Int, fraction: Float, token: Int) {
            if (destroyed || webReaderDestroyed || token != navigationToken || !fraction.isFinite() ||
                !sourcePrivacy.canRead()
            ) return
            val generation = loadGeneration
            val chapterCount = session?.book?.chapters?.size ?: return
            if (chapterIndex !in 0 until chapterCount) return
            val reportedProgress = EbookProgress(
                chapterIndex = chapterIndex.coerceIn(0, (chapterCount - 1).coerceAtLeast(0)),
                scrollFraction = fraction
            ).normalized()
            runOnUiThread {
                if (destroyed || generation != loadGeneration || session == null || !pageReady || token != navigationToken ||
                    !sourcePrivacy.checkAccess()
                ) {
                    return@runOnUiThread
                }

                currentProgress = reportedProgress
                tvStatus.visibility = View.GONE
                if (!isDraggingReaderProgress) {
                    updateProgressControls(reportedProgress)
                }
                saveCurrentProgress(force = false)
            }
        }

        @JavascriptInterface
        fun documentError(token: Int) {
            runOnUiThread {
                if (!destroyed && !webReaderDestroyed && token == navigationToken && sourcePrivacy.checkAccess()) {
                    showError(getString(R.string.ebook_load_failed))
                }
            }
        }
    }

    companion object {
        const val EXTRA_BOOK_PATH = "archive_path"
        const val EXTRA_START_FROM_BEGINNING = "start_from_beginning"

        private const val STATE_HAS_SAVED_PROGRESS = "state_has_saved_progress"
        private const val STATE_PROGRESS_PRESENT = "state_progress_present"
        private const val STATE_PROGRESS_CHAPTER = "state_progress_chapter"
        private const val STATE_PROGRESS_FRACTION = "state_progress_fraction"
        private const val STATE_PROGRESS_COORDINATE_VERSION = "state_progress_coordinate_version"
        private const val RESOURCE_SCHEME = "ebook-resource"
        private const val BASE_URL = EBOOK_BASE_URL
        private const val JS_BRIDGE_NAME = "ComicLabBridge"
        private const val MIN_PROGRESS_SAVE_INTERVAL_MS = 500L
        private const val DEFAULT_SLIDER_THUMB_RADIUS_DP = 8f
    }

}

package com.example.comiclab

import com.example.comiclab.core.settings.ComicLabMangaProgress
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.example.comiclab.core.archive.cache.PreparedReaderCacheLeaseRegistry
import com.example.comiclab.core.archive.cache.PreparedReaderCacheLeaseTask
import com.example.comiclab.core.reader.translation.TranslationModels
import com.example.comiclab.core.reader.translation.TranslationPageSource
import com.example.comiclab.core.diagnostics.ComicLabPerformance
import com.example.comiclab.core.diagnostics.CrashLogManager
import com.example.comiclab.core.reader.layout.DoublePageModeUnavailableReason
import com.example.comiclab.core.reader.layout.ReaderPagePositionMapper
import com.example.comiclab.core.reader.layout.doublePageModeUnavailableReason
import com.example.comiclab.core.reader.decode.readerScrollDirectionFromDelta
import com.example.comiclab.core.reader.progress.READER_PROGRESS_CHECKPOINT_DELAY_MS
import com.example.comiclab.core.reader.progress.resolveSavedDoublePageAnchor
import com.example.comiclab.core.reader.progress.resolveSavedReaderPosition
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.core.store.PrefsGateway
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.ui.reader.common.ReaderBrightnessController
import com.example.comiclab.ui.reader.common.ReaderControlsController
import com.example.comiclab.ui.reader.common.ReaderToolbarStatusController
import com.example.comiclab.ui.reader.manga.ReaderDoublePageSnapHelper
import com.example.comiclab.ui.reader.manga.ReaderPageZoomLayout
import com.example.comiclab.ui.reader.manga.MangaPageAdapter
import com.example.comiclab.ui.reader.manga.PageEnhancementDialog
import com.example.comiclab.ui.reader.manga.MangaReaderProgressController
import com.example.comiclab.ui.reader.manga.MangaReaderViewModel
import com.example.comiclab.ui.reader.manga.ReaderPageAdapterController
import com.example.comiclab.ui.reader.manga.ReaderPreviewAdapter
import com.example.comiclab.ui.reader.manga.SubsamplingMangaPageAdapter
import com.example.comiclab.ui.reader.manga.findNextManga
import com.example.comiclab.ui.browser.DirectorySortPolicy
import com.example.comiclab.ui.common.createRounded
import com.example.comiclab.ui.privacy.ReaderSourcePrivacy
import com.example.comiclab.core.reader.ReaderDerivationPrivacy
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun readerPageContentGravity(
    readingDirection: String,
    position: Int,
    doublePageReading: Boolean
): Int {
    if (!doublePageReading) {
        return Gravity.CENTER
    }

    val isVisualLeftPage = if (readingDirection == AppSettings.READING_DIRECTION_RIGHT_TO_LEFT) {
        position % 2 != 0
    } else {
        position % 2 == 0
    }
    return if (isVisualLeftPage) {
        Gravity.RIGHT or Gravity.CENTER_VERTICAL
    } else {
        Gravity.LEFT or Gravity.CENTER_VERTICAL
    }
}

internal const val MAX_READER_DECODE_WIDTH = 8192
internal const val MAX_READER_DECODE_HEIGHT = 8192
internal const val MAX_READER_TILE_DECODE_WIDTH = 8192

class MangaReaderActivity : AppCompatActivity() {

    private lateinit var rootView: View
    private lateinit var listReaderPages: ZoomableReaderRecyclerView
    private lateinit var readerLayoutManager: LinearLayoutManager
    private lateinit var layoutReaderToolbar: View
    private var readerToolbarStatusController: ReaderToolbarStatusController? = null
    private lateinit var layoutReaderProgress: View
    private lateinit var readerPreviewScrim: View
    private lateinit var layoutReaderPreviewPanel: View
    private lateinit var listReaderPreview: RecyclerView
    private lateinit var sliderReaderProgress: SeekBar
    private lateinit var sliderScreenBrightness: SeekBar
    private lateinit var checkboxCustomBrightness: CheckBox
    private lateinit var readerBrightnessController: ReaderBrightnessController
    private lateinit var btnReaderPreview: Button
    private lateinit var btnReaderDirectionTopToBottom: ImageButton
    private lateinit var btnReaderDirectionLeftToRight: ImageButton
    private lateinit var btnReaderDirectionRightToLeft: ImageButton
    private lateinit var btnReaderDoublePage: ImageButton
    private lateinit var tvReaderTitle: TextView
    private lateinit var tvReaderProgress: TextView
    private lateinit var tvReaderStatus: TextView
    private lateinit var btnNextManga: Button
    private var atMangaEnd = false
    private var nextManga: File? = null
    private var nextLookupGeneration = 0
    private var nextHandoffToken: String? = null
    private var nextHandoffReceiver: BroadcastReceiver? = null
    private var nextReaderWasReady = false

    private val handler = Handler(Looper.getMainLooper())
    private val sourcePrivacy = ReaderSourcePrivacy(this) { maySaveLastPosition ->
        if (maySaveLastPosition) persistReaderPosition(forceCommit = true)
        stopReaderLoads()
        handler.removeCallbacksAndMessages(null)
        pageEnhancementDialog?.close()
        pageEnhancementDialog = null
        pageAdapter?.close()
        pageAdapter = null
        readerPreviewAdapter?.close()
        readerPreviewAdapter = null
    }
    private var readerLoadExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    internal var openReaderSessionForTest: ((File) -> ComicArchive.ImageReaderSession)? = null
    private var readerProgressExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var readerProgressController: MangaReaderProgressController
    private val readerLoadGeneration = AtomicInteger(0)
    private val preparedReaderViewModel by lazy {
        ViewModelProvider(this)[MangaReaderViewModel::class.java]
    }
    private val clearSuppressReaderTapRunnable = Runnable {
        suppressReaderTap = false
    }
    private val readerCheckpointRunnable = Runnable {
        saveReaderPosition()
    }
    private val debugReaderStressRunnable = object : Runnable {
        override fun run() {
            runDebugReaderStressStep()
        }
    }

    private var archiveFile: File? = null
    private val failureLog get() = sourcePrivacy.failureLog
    private var pageEnhancementDialog: PageEnhancementDialog? = null
    private var readerSessionMarker: String? = null
    private var imageEntries: List<String> = emptyList()
    private var readerLoadStartedAtNanos: Long? = null
    private var firstReaderPageReadyMetricReported = false
    private var initialReaderSourcePosition: Int? = null
    private var restoreReaderPositionAfterOrientationChange = false
    private var pageAdapter: ReaderPageAdapterController? = null
    private var readerPreviewAdapter: ReaderPreviewAdapter? = null
    private lateinit var readerControlsController: ReaderControlsController
    private val readerControlsVisible: Boolean
        get() = if (::readerControlsController.isInitialized) {
            readerControlsController.isVisible
        } else {
            true
        }
    private var readerPreviewPanelVisible = false
    private var stableReaderDisplayHeight = 0
    private var suppressReaderTap = false
    private var isDraggingReaderSlider = false
    private var shouldStartFromBeginning = false
    private var startFromBeginningPending = false
    private var startOverNavigationRequested = false
    private val decodedStartOverPages = mutableSetOf<Int>()
    private var explicitStartPageIndex = NO_EXPLICIT_START_PAGE
    private var pendingRestorePosition: Int? = null
    private var pendingRestoreOffset = 0
    private var restoredReaderPosition: Pair<Int, Int>? = null
    private var readerPositionForRecreation: Pair<Int, Int>? = null
    private var doublePageSpreadAnchorSourcePosition: Int? = null
    private var restoreAttemptCount = 0
    private var restoreRetryScheduled = false
    private var currentReaderPosition = 0
    private var currentReaderOffset = 0
    private var readerScrollDirection = SCROLL_DIRECTION_FORWARD
    private var readerScrollState = RecyclerView.SCROLL_STATE_IDLE
    private var readingDirection = AppSettings.READING_DIRECTION_TOP_TO_BOTTOM
    private var doublePageReadingEnabled = AppSettings.DEFAULT_DOUBLE_PAGE_READING_ENABLED
    private var readerCoverSinglePageEnabled = false
    private data class ReaderPreloadRequest(val first: Int, val count: Int, val direction: Int,
        val fast: Boolean, val idle: Boolean, val discrete: Boolean)
    private var lastReaderPreloadRequest: ReaderPreloadRequest? = null
    private var volumeKeyPageTurnEnabled = true
    private var autoHideSystemBarsEnabled = true
    private var lastVolumePageTurnAt = 0L
    private var debugReaderStressEnabled = false
    private var debugReaderStressStarted = false
    private var debugReaderStressRemainingIterations = 0
    private var debugReaderStressStep = 0
    private var debugReaderStressDelayMs = DEFAULT_DEBUG_READER_STRESS_DELAY_MS
    private var debugReaderStressTrimEvery = DEFAULT_DEBUG_READER_STRESS_TRIM_EVERY
    @Volatile
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readerProgressController = MangaReaderProgressController(this) { readerProgressExecutor }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.decorView.setBackgroundColor(Color.BLACK)
        restoreReaderPositionAfterOrientationChange = savedInstanceState?.let { state ->
            state.containsKey(STATE_READER_ORIENTATION) &&
                state.getInt(STATE_READER_ORIENTATION) != resources.configuration.orientation
        } ?: false
        restoredReaderPosition = savedInstanceState?.let { state ->
            if (state.containsKey(STATE_READER_POSITION)) {
                state.getInt(STATE_READER_POSITION) to state.getInt(STATE_READER_OFFSET)
            } else {
                null
            }
        }
        initialReaderSourcePosition = savedInstanceState
            ?.getInt(STATE_INITIAL_READER_SOURCE_POSITION, NO_EXPLICIT_START_PAGE)?.takeIf { it >= 0 }
        doublePageSpreadAnchorSourcePosition = savedInstanceState?.let { state ->
            if (state.containsKey(STATE_READER_DOUBLE_PAGE_SPREAD_ANCHOR)) {
                state.getInt(STATE_READER_DOUBLE_PAGE_SPREAD_ANCHOR).takeIf { it >= 0 }
            } else {
                null
            }
        }
        setContentView(R.layout.activity_manga_reader)
        applyKeepScreenOnSetting()
        readingDirection = AppSettings.getReadingDirection(this)
        doublePageReadingEnabled = AppSettings.isDoublePageReadingEnabled(this)
        volumeKeyPageTurnEnabled = AppSettings.isVolumeKeyPageTurnEnabled(this)
        autoHideSystemBarsEnabled = AppSettings.isAutoHideSystemBarsEnabled(this)

        bindViews()
        nextReaderWasReady = savedInstanceState?.getBoolean(STATE_NEXT_READER_READY) == true
        nextHandoffToken = savedInstanceState?.getString(STATE_NEXT_HANDOFF_TOKEN)
        nextHandoffToken?.let { registerNextHandoffReceiver(it) }
        configureImmersiveSystemBars()
        configureBackHandling()
        configureReaderActions()
        configureBrightnessControls()

        val path = intent.getStringExtra(EXTRA_ARCHIVE_PATH)
        val file = path?.let(::File)
        val preparedCacheDir = intent.getStringExtra(EXTRA_PREPARED_READER_CACHE_DIR)?.let(::File)
        val accessDenied = file != null && !sourcePrivacy.bind(file)
        if (accessDenied || file == null || (!file.isFile && !ComicArchive.hasPendingArchiveReplacement(file))) {
            val handoffId = intent.getLongExtra(EXTRA_PREPARED_READER_HANDOFF_ID, 0L)
            if (preparedCacheDir != null && handoffId > 0) {
                PreparedReaderCacheLeaseRegistry.process.cancelHandoff(preparedCacheDir, handoffId)
            }
            if (!accessDenied) showError(getString(R.string.message_invalid_file))
            return
        }

        archiveFile = file
        readerLoadStartedAtNanos = ComicLabPerformance.resolveStartedAtNanos(
            upstreamStartedAtNanos = intent.getLongExtra(
                EXTRA_READER_LOAD_STARTED_AT_NANOS,
                0L
            ),
            fallbackStartedAtNanos = ComicLabPerformance.nowNanos()
        )
        tvReaderTitle.text = file.nameWithoutExtension
        readerSessionMarker = CrashLogManager.recordReaderSessionStarted(this, file)
        val isFreshActivityLaunch = savedInstanceState == null
        startFromBeginningPending = if (isFreshActivityLaunch) {
            intent.getBooleanExtra(EXTRA_START_FROM_BEGINNING, false)
        } else {
            savedInstanceState?.getBoolean(STATE_START_FROM_BEGINNING_PENDING) == true
        }
        shouldStartFromBeginning = startFromBeginningPending
        explicitStartPageIndex = if (isFreshActivityLaunch) {
            intent.getIntExtra(EXTRA_START_PAGE_INDEX, NO_EXPLICIT_START_PAGE)
        } else {
            NO_EXPLICIT_START_PAGE
        }
        configureDebugReaderStress()
        if (preparedCacheDir != null &&
            preparedReaderViewModel.acquireReaderOwner(preparedCacheDir) &&
            preparedCacheDir.isDirectory
        ) {
            loadPreparedArchive(file, preparedCacheDir)
        } else {
            if (preparedCacheDir != null) {
                preparedReaderViewModel.discardCache(preparedCacheDir)
            }
            loadArchive(file)
        }
        showReaderControlsTemporarily()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        nextHandoffToken?.let { outState.putString(STATE_NEXT_HANDOFF_TOKEN, it) }
        outState.putBoolean(STATE_NEXT_READER_READY, nextReaderWasReady)
        outState.putBoolean(STATE_START_FROM_BEGINNING_PENDING, startFromBeginningPending)
        if (!firstReaderPageReadyMetricReported) {
            initialReaderSourcePosition?.let { outState.putInt(STATE_INITIAL_READER_SOURCE_POSITION, it) }
        }
        outState.putInt(STATE_READER_ORIENTATION, resources.configuration.orientation)
        if (::readerLayoutManager.isInitialized && imageEntries.isNotEmpty()) {
            val (position, offset) = readerPositionForRecreation
                ?: captureReaderPositionForRecreation()
            outState.putInt(STATE_READER_POSITION, position)
            outState.putInt(STATE_READER_OFFSET, offset)
        }
        val nextDoublePageMode = AppSettings.isDoublePageReadingEnabled(this)
        val spreadAnchor = if (nextDoublePageMode != doublePageReadingEnabled) {
            readerPositionForRecreation?.first?.takeIf { nextDoublePageMode }
        } else {
            doublePageSpreadAnchorSourcePosition
        }
        spreadAnchor?.let { outState.putInt(STATE_READER_DOUBLE_PAGE_SPREAD_ANCHOR, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        sourcePrivacy.checkAccess()
    }

    override fun onResume() {
        super.onResume()
        if (!sourcePrivacy.checkAccess()) return
        updateReaderTranslationVisibility()
        pageAdapter?.onReaderResumed()
        readerPreviewAdapter?.setDecodingEnabled(readerPreviewPanelVisible)
        updateNextMangaAtEnd()
        listReaderPages.post {
            if (!destroyed && pageAdapter != null) {
                val first = readerLayoutManager.findFirstVisibleItemPosition()
                if (first != RecyclerView.NO_POSITION) {
                    preloadReaderAround(first, visibleReaderItemCount(), isIdle = true, force = true)
                }
            }
        }
        doublePageReadingEnabled = AppSettings.isDoublePageReadingEnabled(this)
        volumeKeyPageTurnEnabled = AppSettings.isVolumeKeyPageTurnEnabled(this)
        autoHideSystemBarsEnabled = AppSettings.isAutoHideSystemBarsEnabled(this)
        updateReaderModeButtons()
        readerControlsController.setAutoHideSystemBarsEnabled(autoHideSystemBarsEnabled)
        updateReaderGestureExclusionRects()
        applyKeepScreenOnSetting()
        applyReaderBrightnessSetting()
        updateBrightnessControls()
        readerToolbarStatusController?.start()
    }

    override fun onPause() {
        readerToolbarStatusController?.stop()
        pageAdapter?.onReaderPaused()
        readerPreviewAdapter?.setDecodingEnabled(false)
        handler.removeCallbacks(readerCheckpointRunnable)
        saveReaderPosition(forceCommit = true)
        restoreSystemBrightness()
        super.onPause()
    }

    override fun onStop() {
        handler.removeCallbacks(readerCheckpointRunnable)
        saveReaderPosition(forceCommit = true)
        super.onStop()
    }

    override fun onDestroy() {
        CrashLogManager.finishReaderSession(this, readerSessionMarker) {
            clearNextHandoff()
            destroyed = true
            sourcePrivacy.close()
            pageEnhancementDialog?.close()
            pageEnhancementDialog = null
            stopReaderLoads()
            readerProgressController.shutdown()
            handler.removeCallbacksAndMessages(null)
            readerToolbarStatusController?.close()
            readerToolbarStatusController = null
            readerControlsController.close()
            pageAdapter?.close()
            pageAdapter = null
            readerPreviewAdapter?.close()
            readerPreviewAdapter = null
            super.onDestroy()
        }
        readerSessionMarker = null
    }

    private fun stopReaderLoads() {
        readerLoadGeneration.incrementAndGet()
        readerLoadExecutor.shutdownNow().forEach { task ->
            (task as? PreparedReaderCacheLeaseTask)?.cancelBeforeRun()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        pageAdapter?.trimMemory(level)
        readerPreviewAdapter?.trimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        pageAdapter?.trimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        readerPreviewAdapter?.trimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::readerControlsController.isInitialized) {
            readerControlsController.onWindowFocusChanged(hasFocus)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (handleVolumePageTurnKey(event)) {
            return true
        }

        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleVolumePageTurnKey(event)) {
            return true
        }

        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (handleVolumePageTurnKey(event)) {
            return true
        }

        return super.onKeyUp(keyCode, event)
    }

    private fun bindViews() {
        rootView = findViewById(R.id.main)
        listReaderPages = findViewById(R.id.listReaderPages)
        listReaderPages.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (stableReaderDisplayHeight <= 0 && bottom > top) {
                stableReaderDisplayHeight = bottom - top
            }
        }
        layoutReaderToolbar = findViewById(R.id.layoutReaderToolbar)
        readerToolbarStatusController = ReaderToolbarStatusController(
            context = this,
            clockView = findViewById(R.id.tvReaderClock),
            batteryContainer = findViewById(R.id.layoutReaderBattery),
            batteryIconView = findViewById(R.id.imgReaderBattery),
            batteryTextView = findViewById(R.id.tvReaderBattery)
        )
        layoutReaderProgress = findViewById(R.id.layoutReaderProgress)
        readerPreviewScrim = findViewById(R.id.readerPreviewScrim)
        layoutReaderPreviewPanel = findViewById(R.id.layoutReaderPreviewPanel)
        listReaderPreview = findViewById(R.id.listReaderPreview)
        sliderReaderProgress = findViewById(R.id.sliderReaderProgress)
        sliderReaderProgress.layoutDirection = if (
            readingDirection == AppSettings.READING_DIRECTION_RIGHT_TO_LEFT
        ) {
            View.LAYOUT_DIRECTION_RTL
        } else {
            View.LAYOUT_DIRECTION_LTR
        }
        sliderScreenBrightness = findViewById(R.id.sliderScreenBrightness)
        checkboxCustomBrightness = findViewById(R.id.checkboxCustomBrightness)
        btnReaderPreview = findViewById(R.id.btnReaderPreview)
        btnReaderDirectionTopToBottom = findViewById(R.id.btnReaderDirectionTopToBottom)
        btnReaderDirectionLeftToRight = findViewById(R.id.btnReaderDirectionLeftToRight)
        btnReaderDirectionRightToLeft = findViewById(R.id.btnReaderDirectionRightToLeft)
        btnReaderDoublePage = findViewById(R.id.btnReaderDoublePage)
        tvReaderTitle = findViewById(R.id.tvReaderTitle)
        tvReaderProgress = findViewById(R.id.tvReaderProgress)
        tvReaderStatus = findViewById(R.id.tvReaderStatus)
        btnNextManga = findViewById(R.id.btnNextManga)
        btnNextManga.setOnClickListener { chooseNextManga() }
        readerControlsController = ReaderControlsController(
            window = window,
            rootView = rootView,
            toolbar = layoutReaderToolbar,
            progressPanel = layoutReaderProgress,
            onControlsShown = {
                updateBrightnessControls()
                readerToolbarStatusController?.refresh()
            },
            onVisibilityChanged = { updateReaderGestureExclusionRects() }
        )
        readerControlsController.setAutoHideSystemBarsEnabled(autoHideSystemBarsEnabled)

        readerLayoutManager = LinearLayoutManager(
            this,
            readerLayoutOrientation(),
            readingDirection == AppSettings.READING_DIRECTION_RIGHT_TO_LEFT
        )
        listReaderPages.layoutManager = readerLayoutManager
        if (isHorizontalReading()) {
            if (isDoublePageReading()) {
                ReaderDoublePageSnapHelper().attachToRecyclerView(listReaderPages)
            } else {
                PagerSnapHelper().attachToRecyclerView(listReaderPages)
            }
        }
        updateReaderModeButtons()
        listReaderPages.itemAnimator = null
        listReaderPages.setHasFixedSize(false)
        listReaderPages.setItemViewCacheSize(READER_VIEW_CACHE_SIZE)
        rootView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateReaderGestureExclusionRects()
        }

        listReaderPreview.layoutManager = LinearLayoutManager(this)
        listReaderPreview.itemAnimator = null
        listReaderPreview.setHasFixedSize(true)
    }

    private fun configureImmersiveSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, rootView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val toolbarInitialMarginTop =
            (layoutReaderToolbar.layoutParams as FrameLayout.LayoutParams).topMargin
        val progressInitialMarginBottom =
            (layoutReaderProgress.layoutParams as FrameLayout.LayoutParams).bottomMargin
        val previewPanelInitialTopMargin =
            (layoutReaderPreviewPanel.layoutParams as FrameLayout.LayoutParams).topMargin
        val previewPanelInitialBottomMargin =
            (layoutReaderPreviewPanel.layoutParams as FrameLayout.LayoutParams).bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (layoutReaderToolbar.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = toolbarInitialMarginTop + systemBars.top
                layoutReaderToolbar.layoutParams = this
            }
            (layoutReaderProgress.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = progressInitialMarginBottom + systemBars.bottom
                layoutReaderProgress.layoutParams = this
            }
            (layoutReaderPreviewPanel.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = previewPanelInitialTopMargin + systemBars.top
                bottomMargin = previewPanelInitialBottomMargin + systemBars.bottom
                layoutReaderPreviewPanel.layoutParams = this
            }
            insets
        }
        ViewCompat.requestApplyInsets(rootView)
    }

    private fun configureBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!sourcePrivacy.checkAccess()) return
                if (readerPreviewPanelVisible) {
                    hideReaderPreviewPanel()
                    return
                }

                saveReaderPosition(forceCommit = true)
                val file = archiveFile
                if (intent.getBooleanExtra(EXTRA_RETURN_TO_CURRENT_PREVIEW, false) && file != null &&
                    nextReaderWasReady
                ) {
                    try {
                        val previewIntent = Intent(this@MangaReaderActivity, MangaPreviewActivity::class.java).apply {
                            putExtra(MangaPreviewActivity.EXTRA_ARCHIVE_PATH, file.absolutePath)
                            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                        if (!ReaderSourcePrivacy.authorizeLaunch(this@MangaReaderActivity, previewIntent, file)) return
                        startActivity(previewIntent)
                    } catch (_: Exception) {
                        Toast.makeText(this@MangaReaderActivity, R.string.reader_next_unavailable, Toast.LENGTH_SHORT).show()
                        return
                    }
                }
                finish()
            }
        })
    }

    private fun configureReaderActions() {
        listReaderPages.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) { scheduleNextMangaEndCheck() }
            override fun onChildViewDetachedFromWindow(view: View) { scheduleNextMangaEndCheck() }
        })
        listReaderPages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                readerScrollState = newState
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    clearPendingReaderPosition()
                    noteStartOverNavigation()
                }

                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    updateNextMangaAtEnd()
                    handler.removeCallbacks(readerCheckpointRunnable)
                    saveReaderPosition(forceCommit = true)
                    pageAdapter?.flushPendingRefreshesIfIdle()
                    val firstVisibleItem = readerLayoutManager.findFirstVisibleItemPosition()
                        .takeIf { it != RecyclerView.NO_POSITION }
                        ?: 0
                    preloadReaderAround(
                        firstVisiblePosition = readerSpreadStartLayoutPosition(firstVisibleItem),
                        visibleItemCount = visibleReaderItemCount(),
                        scrollDirection = readerScrollDirection,
                        isFastScroll = false,
                        isIdle = true,
                        force = true
                    )
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val firstVisibleItem = readerLayoutManager.findFirstVisibleItemPosition()
                    .takeIf { it != RecyclerView.NO_POSITION }
                    ?: 0
                val visibleItemCount = visibleReaderItemCount()
                val totalItemCount = pageAdapter?.readerItemCount() ?: 0
                updateCurrentReaderPosition(firstVisibleItem)
                saveStartOverFromReadablePage()
                updateReaderProgress(firstVisibleItem, totalItemCount)
                updateNextMangaAtEnd()
                scheduleReaderPositionCheckpoint()

                val primaryDelta = if (isHorizontalReading()) dx else dy
                val direction = readerScrollDirectionFromDelta(
                    delta = primaryDelta,
                    reverseLayout = readerLayoutManager.reverseLayout
                ).takeIf { it != 0 } ?: readerScrollDirection
                if (primaryDelta != 0) {
                    readerScrollDirection = direction
                }
                val fastThresholdBase = if (isHorizontalReading()) recyclerView.width else recyclerView.height
                val fastThreshold = (fastThresholdBase / 4).coerceAtLeast(FAST_SCROLL_DY_THRESHOLD_PX)
                val isFastScroll = readerScrollState == RecyclerView.SCROLL_STATE_SETTLING ||
                    abs(primaryDelta) >= fastThreshold
                preloadReaderAround(
                    firstVisiblePosition = readerSpreadStartLayoutPosition(firstVisibleItem),
                    visibleItemCount = visibleItemCount,
                    scrollDirection = direction,
                    isFastScroll = isFastScroll,
                    isIdle = false
                )
            }
        })
        sliderReaderProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    updateReaderProgressText(progress, imageEntries.size)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                isDraggingReaderSlider = true
                clearPendingReaderPosition()
                readerControlsController.cancelAutoHide()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                isDraggingReaderSlider = false
                jumpReaderToPage(seekBar.progress)
                showReaderControlsTemporarily()
            }
        })

        btnReaderPreview.setOnClickListener {
            if (readerPreviewPanelVisible) {
                hideReaderPreviewPanel()
            } else {
                showReaderPreviewPanel()
            }
        }

        val btnReaderTranslate = findViewById<Button>(R.id.btnReaderTranslate)
        updateReaderTranslationVisibility()
        btnReaderTranslate.setOnClickListener {
            val archive = archiveFile ?: return@setOnClickListener
            if (imageEntries.isEmpty()) return@setOnClickListener
            val position = currentReaderPosition.coerceIn(imageEntries.indices)
            if (!sourcePrivacy.checkAccess() || ReaderDerivationPrivacy.ordinaryPath(this, archive) == null ||
                ComicArchive.isPdf(archive) ||
                !TranslationPageSource.supportsEntry(imageEntries[position]) ||
                !TranslationModels.isAvailable(this)
            ) {
                updateReaderTranslationVisibility()
                return@setOnClickListener
            }
            com.example.comiclab.ui.reader.translation.PageTranslationActivity.launch(
                this, archive, imageEntries[position], position + 1)
        }

        findViewById<Button>(R.id.btnReaderEnhance).setOnClickListener {
            val archive = archiveFile ?: return@setOnClickListener
            if (pageEnhancementDialog != null || imageEntries.isEmpty() || !sourcePrivacy.checkAccess() ||
                ReaderDerivationPrivacy.ordinaryPath(this, archive) == null
            ) return@setOnClickListener
            val position = currentReaderPosition.coerceIn(imageEntries.indices)
            pageEnhancementDialog = PageEnhancementDialog.open(
                this, archive, imageEntries[position], position + 1, readerFailureLog = failureLog
            ) {
                pageEnhancementDialog = null
                if (!destroyed) showReaderControlsTemporarily()
            }
            if (pageEnhancementDialog != null) readerControlsController.cancelAutoHide()
        }

        btnReaderDirectionTopToBottom.setOnClickListener {
            changeReadingDirection(AppSettings.READING_DIRECTION_TOP_TO_BOTTOM)
        }

        btnReaderDirectionLeftToRight.setOnClickListener {
            changeReadingDirection(AppSettings.READING_DIRECTION_LEFT_TO_RIGHT)
        }

        btnReaderDirectionRightToLeft.setOnClickListener {
            changeReadingDirection(AppSettings.READING_DIRECTION_RIGHT_TO_LEFT)
        }

        btnReaderDoublePage.setOnClickListener {
            toggleDoublePageReading()
        }

        readerPreviewScrim.setOnClickListener {
            hideReaderPreviewPanel()
        }
    }

    private fun configureBrightnessControls() {
        readerBrightnessController = ReaderBrightnessController(
            context = applicationContext,
            window = window,
            slider = sliderScreenBrightness,
            checkbox = checkboxCustomBrightness,
            forceSliderVisible = true,
            onTrackingStarted = readerControlsController::cancelAutoHide,
            onTrackingStopped = readerControlsController::showTemporarily,
            onBrightnessChanged = readerControlsController::showTemporarily
        )
        readerBrightnessController.configure()
    }

    private fun loadArchive(file: File) {
        val generation = readerLoadGeneration.incrementAndGet()
        firstReaderPageReadyMetricReported = false
        tvReaderStatus.text = getString(R.string.loading_reading)
        tvReaderStatus.visibility = View.VISIBLE

        executeReaderLoadTask {
            val indexStartedAtNanos = ComicLabPerformance.nowNanos()
            val entriesResult = runCatching {
                ComicLabPerformance.trace("comiclab.reader.archive_index") {
                    ComicArchive.imageEntries(file)
                }
            }
            val entries = entriesResult.getOrNull().orEmpty()
            ComicLabPerformance.record(
                event = "reader_archive_index",
                startedAtNanos = indexStartedAtNanos,
                fields = "entries=${entries.size} bytes=${file.length()} success=${entriesResult.isSuccess}"
            )
            if (entriesResult.isFailure) {
                runOnUiThread {
                    if (isReaderActive() && generation == readerLoadGeneration.get()) {
                        showError(getString(R.string.unsupported_archive_format))
                    }
                }
                return@executeReaderLoadTask
            }

            if (entries.isEmpty()) {
                runOnUiThread {
                    if (isReaderActive() && generation == readerLoadGeneration.get()) {
                        showError(getString(R.string.no_reading_images))
                    }
                }
                return@executeReaderLoadTask
            }
            if (generation != readerLoadGeneration.get() || !sourcePrivacy.canRead()) return@executeReaderLoadTask

            val sessionResult = runCatching { openArchiveReaderSession(file) }
            if (generation != readerLoadGeneration.get() || !sourcePrivacy.canRead()) {
                sessionResult.getOrNull()?.let(::closeUnboundReaderSession)
                return@executeReaderLoadTask
            }
            // Activity's UI queue still delivers this callback after onDestroy clears our handler.
            runOnUiThread {
                if (!isReaderActive() || generation != readerLoadGeneration.get() || archiveFile != file) {
                    sessionResult.getOrNull()?.let(::closeUnboundReaderSession)
                    return@runOnUiThread
                }
                val session = sessionResult.getOrElse {
                    showError(getString(R.string.unsupported_archive_format))
                    return@runOnUiThread
                }
                imageEntries = entries
                if (!bindReaderAdapter(file, entries, session)) {
                    imageEntries = emptyList()
                    showError(getString(R.string.unsupported_archive_format))
                    return@runOnUiThread
                }
                if (!AppSettings.isIncognitoModeEnabled(this)) {
                    ReadingHistoryStore.record(this, file)
                }
                tvReaderStatus.visibility = View.GONE
            }
        }
    }

    private fun loadPreparedArchive(file: File, preparedCacheDir: File) {
        firstReaderPageReadyMetricReported = false
        val preparedEntriesStartedAtNanos = ComicLabPerformance.nowNanos()
        val entries = runCatching {
            ComicArchive.preparedImageEntries(preparedCacheDir)
        }.getOrDefault(emptyList())
        ComicLabPerformance.record(
            event = "reader_prepared_entries",
            startedAtNanos = preparedEntriesStartedAtNanos,
            fields = "entries=${entries.size}"
        )
        if (entries.isEmpty()) {
            preparedReaderViewModel.discardCache(preparedCacheDir)
            loadArchive(file)
            return
        }

        val loadLease = preparedReaderViewModel.acquireUsageLease(preparedCacheDir)
        if (loadLease == null) {
            preparedReaderViewModel.discardCache(preparedCacheDir)
            loadArchive(file)
            return
        }
        val generation = readerLoadGeneration.incrementAndGet()
        tvReaderStatus.text = getString(R.string.loading_reading)
        tvReaderStatus.visibility = View.VISIBLE
        executeReaderLoadTask(cacheLease = loadLease) {
            val pageFiles = entries.mapIndexed { index, entryName ->
                ComicArchive.preparedImageFile(preparedCacheDir, index, entryName)
            }
            val intactPreparedFiles = pageFiles.map { imageFile ->
                imageFile.isFile && ComicArchive.validatePreparedImageFile(imageFile)
            }
            val hasPreparedPage = intactPreparedFiles.any { it }
            val boundsByPosition = pageFiles.mapIndexedNotNull { index, imageFile ->
                if (intactPreparedFiles[index]) {
                    ComicArchive.preparedImageDisplayBounds(imageFile)?.let { index to it }
                } else {
                    null
                }
            }.toMap()

            if (!preparedCacheDir.isDirectory || !hasPreparedPage) {
                runOnUiThread {
                    if (isReaderActive() && generation == readerLoadGeneration.get()) {
                        preparedReaderViewModel.discardCache(preparedCacheDir)
                        loadArchive(file)
                    }
                }
                return@executeReaderLoadTask
            }

            runOnUiThread {
                if (!isReaderActive() || generation != readerLoadGeneration.get()) {
                    return@runOnUiThread
                }

                val adapterLease = preparedReaderViewModel.acquireUsageLease(preparedCacheDir)
                if (adapterLease == null) {
                    preparedReaderViewModel.discardCache(preparedCacheDir)
                    loadArchive(file)
                    return@runOnUiThread
                }
                imageEntries = entries
                if (!AppSettings.isIncognitoModeEnabled(this)) {
                    ReadingHistoryStore.record(this, file)
                }
                tvReaderStatus.visibility = View.GONE
                bindPreparedReaderAdapter(
                    entries,
                    pageFiles,
                    boundsByPosition,
                    preparedCacheDir,
                    file,
                    adapterLease
                )
            }
        }
    }

    private fun openArchiveReaderSession(file: File): ComicArchive.ImageReaderSession {
        val sessionOpenStartedAtNanos = ComicLabPerformance.nowNanos()
        val sessionResult = runCatching {
            ComicLabPerformance.trace("comiclab.reader.session_open") {
                openReaderSessionForTest?.invoke(file) ?: ComicArchive.openReaderSession(file, cacheDir)
            }
        }
        ComicLabPerformance.record(
            event = "reader_session_open",
            startedAtNanos = sessionOpenStartedAtNanos,
            fields = "format=${file.extension.lowercase()} success=${sessionResult.isSuccess}"
        )
        return sessionResult.getOrThrow()
    }

    private fun closeUnboundReaderSession(session: ComicArchive.ImageReaderSession) {
        runCatching { session.close() }.onFailure {
            failureLog.warn(READER_LOG_TAG, "unbound reader session failed to close", it)
        }
    }

    private fun bindPreparedReaderAdapter(
        entries: List<String>,
        pageFiles: List<File>,
        boundsByPosition: Map<Int, ComicArchive.ImageBounds>,
        preparedCacheDir: File,
        archiveFile: File,
        cacheUseLease: PreparedReaderCacheLeaseRegistry.Lease
    ) {
        val displayWidth = readerPageDisplayWidth()
        val displayHeight = readerPageDisplayHeight()

        pageAdapter?.close()
        readerCoverSinglePageEnabled = AppSettings.isDoublePageCoverSingleEnabled(this)
        restoreDoublePageSpreadAnchor(archiveFile, entries.size)
        lastReaderPreloadRequest = null
        val adapter = SubsamplingMangaPageAdapter(
            context = this,
            recyclerView = listReaderPages,
            archiveFile = archiveFile,
            entryNames = entries,
            pageFiles = pageFiles,
            boundsByPosition = boundsByPosition,
            preparedCacheDir = preparedCacheDir,
            cacheUseLease = cacheUseLease,
            baseDisplayWidth = displayWidth,
            baseDisplayHeight = displayHeight,
            readingDirection = readingDirection,
            doublePageReading = isDoublePageReading(),
            coverSinglePage = readerCoverSinglePageEnabled,
            spreadAnchorSourcePosition = doublePageSpreadAnchorSourcePosition,
            failureLog = failureLog,
            onPageReady = { position ->
                if (isPendingReaderPosition(position)) {
                    applyPendingReaderPosition()
                }
            },
            onPageTap = {
                handleReaderTap()
            },
            onPageDecoded = ::onReaderPageDecoded
        )
        pageAdapter = adapter
        listReaderPages.adapter = adapter
        bindReaderPreviewAdapter(entries, archiveFile)
        initializeReaderPosition(entries)
    }

    private fun bindReaderAdapter(
        readerFile: File,
        entries: List<String>,
        session: ComicArchive.ImageReaderSession
    ): Boolean {
        val previousPageAdapter = pageAdapter
        val previousPreviewAdapter = readerPreviewAdapter
        var pageSession = session
        var previewSession: ComicArchive.ImageReaderSession? = null
        try {
            val displayWidth = readerPageDisplayWidth()
            val displayHeight = readerPageDisplayHeight()
            val decodeScale = readerPageDecodeScale()
            val decodeWidth = (displayWidth * decodeScale).coerceAtMost(MAX_READER_DECODE_WIDTH)
            val decodeHeight = (displayHeight * decodeScale).coerceAtMost(MAX_READER_DECODE_HEIGHT)
            if (session.isPdfSource()) {
                val sharedSession = ComicArchive.SharedImageReaderSession.wrap(session)
                pageSession = sharedSession.acquire()
                previewSession = sharedSession.acquire()
            }
            pageAdapter?.close()
            readerCoverSinglePageEnabled = !session.isPdfSource() &&
                AppSettings.isDoublePageCoverSingleEnabled(this)
            restoreDoublePageSpreadAnchor(readerFile, entries.size)
            lastReaderPreloadRequest = null
            val adapter = MangaPageAdapter(
                context = this,
                recyclerView = listReaderPages,
                archiveFile = readerFile,
                session = pageSession,
                entries = entries,
                baseDisplayWidth = displayWidth,
                baseDisplayHeight = displayHeight,
                decodeWidth = decodeWidth,
                decodeHeight = decodeHeight,
                readingDirection = readingDirection,
                doublePageReading = isDoublePageReading(),
                coverSinglePage = readerCoverSinglePageEnabled,
                spreadAnchorSourcePosition = doublePageSpreadAnchorSourcePosition,
                failureLog = failureLog,
                onPageReady = { position ->
                    recordInitialReaderPageReady(position, prepared = false)
                    if (isPendingReaderPosition(position)) {
                        applyPendingReaderPosition()
                    }
                },
                onPageTap = {
                    handleReaderTap()
                },
                onPageDecoded = ::onReaderPageDecoded
            )
            pageAdapter = adapter
            listReaderPages.adapter = adapter
            bindReaderPreviewAdapter(entries, readerFile, previewSession)
            // 索引可能在 Activity 暂停后才完成；新适配器不能凭初始化启动后台采样。
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                adapter.onReaderResumed()
            } else {
                adapter.onReaderPaused()
            }
            initializeReaderPosition(entries)
            return true
        } catch (throwable: Throwable) {
            failureLog.error(READER_LOG_TAG, "reader adapter binding failed", throwable)
            if (pageAdapter !== previousPageAdapter) {
                pageAdapter?.close()
                pageAdapter = null
                listReaderPages.adapter = null
            } else {
                closeUnboundReaderSession(pageSession)
            }
            if (readerPreviewAdapter !== previousPreviewAdapter) {
                readerPreviewAdapter?.close()
                readerPreviewAdapter = null
                listReaderPreview.adapter = null
            } else {
                previewSession?.let(::closeUnboundReaderSession)
            }
            return false
        }
    }

    private fun recordInitialReaderPageReady(position: Int, prepared: Boolean) {
        if (firstReaderPageReadyMetricReported || position != initialReaderSourcePosition) {
            return
        }

        firstReaderPageReadyMetricReported = true
        ComicLabPerformance.record(
            event = "reader_initial_page_ready",
            startedAtNanos = readerLoadStartedAtNanos,
            fields = "position=$position prepared=$prepared"
        )
    }

    private fun bindReaderPreviewAdapter(
        entries: List<String>,
        file: File,
        sharedSession: ComicArchive.ImageReaderSession? = null
    ) {
        readerPreviewAdapter?.close()
        val adapter = ReaderPreviewAdapter(
            context = this,
            archiveFile = file,
            entries = entries,
            sharedSession = sharedSession,
            onPageClick = { position ->
                hideReaderPreviewPanel()
                jumpReaderToPage(position)
                showReaderControlsTemporarily()
            }
        ).also { it.failureLog = failureLog }
        readerPreviewAdapter = adapter
        adapter.setDecodingEnabled(readerPreviewPanelVisible)
        listReaderPreview.adapter = adapter
        adapter.setSelectedPosition(currentReaderPosition)
    }

    private fun initializeReaderPosition(entries: List<String>) {
        sliderReaderProgress.max = (entries.size - 1).coerceAtLeast(0)
        sliderReaderProgress.progress = 0
        val startPageIndex = explicitStartPageIndex.takeIf { it in entries.indices }
        when {
            startPageIndex != null -> {
                if (initialReaderSourcePosition == null) initialReaderSourcePosition = startPageIndex
                val layoutPosition = readerSpreadStartPosition(startPageIndex)
                readerLayoutManager.scrollToPositionWithOffset(layoutPosition, 0)
                currentReaderPosition = readerSpreadStartSourcePosition(startPageIndex)
                currentReaderOffset = 0
                updateReaderProgress(layoutPosition, entries.size)
            }
            shouldStartFromBeginning -> {
                if (initialReaderSourcePosition == null) initialReaderSourcePosition = 0
                readerLayoutManager.scrollToPositionWithOffset(0, 0)
                updateReaderProgress(0, entries.size)
            }
            else -> {
                restoreReaderPosition()
                updateReaderProgress(readerLayoutManager.findFirstVisibleItemPosition().coerceAtLeast(0), entries.size)
            }
        }
        updateReaderTranslationVisibility()
        scheduleNextMangaEndCheck()
        listReaderPages.post {
            updateNextMangaAtEnd()
            preloadReaderAround(
                firstVisiblePosition = readerLayoutManager.findFirstVisibleItemPosition()
                    .coerceAtLeast(0),
                visibleItemCount = visibleReaderItemCount().coerceAtLeast(1),
                isIdle = archiveFile?.extension.equals("pdf", ignoreCase = true),
                force = true
            )
            startDebugReaderStressIfNeeded()
        }
    }

    private fun onReaderPageDecoded(position: Int) {
        if (!isReaderActive() || position !in imageEntries.indices) return
        if (position != initialReaderSourcePosition) {
            if (isOrdinaryStartOverPending()) {
                decodedStartOverPages.add(position)
                saveStartOverFromReadablePage()
            }
            return
        }
        if (pageAdapter is SubsamplingMangaPageAdapter) {
            recordInitialReaderPageReady(position, prepared = true)
        }
        if (startFromBeginningPending) {
            val file = archiveFile ?: return
            if (!AppSettings.isIncognitoModeEnabled(this)) {
                readerProgressController.clear(file)
            }
            startFromBeginningPending = false
            decodedStartOverPages.clear()
        }
        if (intent.getBooleanExtra(EXTRA_RETURN_TO_CURRENT_PREVIEW, false) && !nextReaderWasReady) {
            nextReaderWasReady = true
            intent.getStringExtra(EXTRA_NEXT_HANDOFF_TOKEN)?.let { token ->
                sendBroadcast(Intent(ACTION_NEXT_READER_READY).setPackage(packageName)
                    .putExtra(EXTRA_NEXT_HANDOFF_TOKEN, token))
                intent.removeExtra(EXTRA_NEXT_HANDOFF_TOKEN)
            }
        }
    }

    private fun isOrdinaryStartOverPending(): Boolean =
        startFromBeginningPending && !intent.getBooleanExtra(EXTRA_RETURN_TO_CURRENT_PREVIEW, false)

    private fun noteStartOverNavigation() {
        if (isOrdinaryStartOverPending()) startOverNavigationRequested = true
    }

    private fun saveStartOverFromReadablePage() {
        if (!startOverNavigationRequested || !isOrdinaryStartOverPending() || !isReaderActive()) return
        val firstVisible = readerLayoutManager.findFirstVisibleItemPosition()
        if (firstVisible == RecyclerView.NO_POSITION) return
        val position = displayedReaderPosition(firstVisible, imageEntries.size)
        if (position !in decodedStartOverPages) return

        // Replace the old position through the normal writer only after the new page is readable.
        startFromBeginningPending = false
        decodedStartOverPages.clear()
        saveReaderPosition(forceCommit = true)
    }

    private fun configureDebugReaderStress() {
        if (!isDebuggableBuild()) {
            return
        }

        debugReaderStressEnabled = intent.getBooleanExtra(EXTRA_DEBUG_READER_STRESS, false)
        if (!debugReaderStressEnabled) {
            return
        }

        debugReaderStressRemainingIterations = intent.getIntExtra(
            EXTRA_DEBUG_READER_STRESS_ITERATIONS,
            DEFAULT_DEBUG_READER_STRESS_ITERATIONS
        ).coerceIn(1, MAX_DEBUG_READER_STRESS_ITERATIONS)
        debugReaderStressDelayMs = intent.getLongExtra(
            EXTRA_DEBUG_READER_STRESS_DELAY_MS,
            DEFAULT_DEBUG_READER_STRESS_DELAY_MS
        ).coerceIn(MIN_DEBUG_READER_STRESS_DELAY_MS, MAX_DEBUG_READER_STRESS_DELAY_MS)
        debugReaderStressTrimEvery = intent.getIntExtra(
            EXTRA_DEBUG_READER_STRESS_TRIM_EVERY,
            DEFAULT_DEBUG_READER_STRESS_TRIM_EVERY
        ).coerceIn(0, MAX_DEBUG_READER_STRESS_TRIM_EVERY)
    }

    private fun startDebugReaderStressIfNeeded() {
        if (!isDebuggableBuild() ||
            !debugReaderStressEnabled ||
            debugReaderStressStarted ||
            imageEntries.isEmpty() ||
            pageAdapter == null
        ) {
            return
        }

        debugReaderStressStarted = true
        setReaderControlsVisible(false)
        Log.i(
            DEBUG_READER_STRESS_TAG,
            "started pages=${imageEntries.size} iterations=$debugReaderStressRemainingIterations " +
                "delayMs=$debugReaderStressDelayMs trimEvery=$debugReaderStressTrimEvery"
        )
        handler.postDelayed(debugReaderStressRunnable, DEBUG_READER_STRESS_START_DELAY_MS)
    }

    private fun runDebugReaderStressStep() {
        if (!isDebuggableBuild() || destroyed || !debugReaderStressEnabled || imageEntries.isEmpty()) {
            return
        }

        val adapter = pageAdapter ?: return
        if (debugReaderStressRemainingIterations <= 0) {
            applyDebugPageZoom(ReaderPageZoomLayout.MIN_SCALE, 0f, 0f)
            adapter.flushPendingRefreshesIfIdle()
            saveReaderPosition(forceCommit = true)
            Log.i(
                DEBUG_READER_STRESS_TAG,
                "finished steps=$debugReaderStressStep current=$currentReaderPosition " +
                    "heapKb=${usedHeapKb()}"
            )
            return
        }

        val totalItemCount = imageEntries.size
        val lastIndex = imageEntries.lastIndex
        val step = debugReaderStressStep++
        debugReaderStressRemainingIterations--
        val targetPosition = debugReaderStressTargetPosition(step, totalItemCount)
        val visibleItemCount = visibleReaderItemCount().coerceAtLeast(1)
        val direction = if (step % 2 == 0) SCROLL_DIRECTION_FORWARD else SCROLL_DIRECTION_BACKWARD

        when (step % DEBUG_READER_STRESS_PATTERN_SIZE) {
            0 -> {
                jumpReaderToPage(targetPosition, userInitiated = false)
            }

            1 -> {
                val layoutPosition = readerSpreadStartPosition(targetPosition)
                readerLayoutManager.scrollToPositionWithOffset(layoutPosition, 0)
                updateCurrentReaderPosition(layoutPosition)
                updateReaderProgress(layoutPosition, totalItemCount)
                adapter.preloadAround(
                    firstVisiblePosition = layoutPosition,
                    visibleItemCount = visibleItemCount,
                    scrollDirection = direction,
                    isFastScroll = true,
                    isIdle = false
                )
            }

            2 -> {
                adapter.preloadAround(
                    firstVisiblePosition = readerSpreadStartPosition(targetPosition),
                    visibleItemCount = visibleItemCount,
                    scrollDirection = direction,
                    isFastScroll = true,
                    isIdle = false
                )
                adapter.preloadAround(
                    firstVisiblePosition = readerSpreadStartPosition(
                        (lastIndex - targetPosition).coerceIn(0, lastIndex)
                    ),
                    visibleItemCount = visibleItemCount,
                    scrollDirection = -direction,
                    isFastScroll = true,
                    isIdle = false
                )
            }

            3 -> {
                applyDebugPageZoom(ReaderPageZoomLayout.MAX_SCALE, listReaderPages.width * 0.35f, 0f)
                adapter.preloadAround(
                    firstVisiblePosition = readerSpreadStartPosition(targetPosition),
                    visibleItemCount = visibleItemCount,
                    scrollDirection = direction,
                    isFastScroll = false,
                    isIdle = true
                )
            }

            4 -> {
                applyDebugPageZoom(ReaderPageZoomLayout.MAX_SCALE, -listReaderPages.width * 0.35f, 0f)
                jumpReaderToPage(targetPosition, userInitiated = false)
            }

            5 -> {
                applyDebugPageZoom(ReaderPageZoomLayout.MIN_SCALE, 0f, 0f)
                turnReaderPage(1, userInitiated = false)
                turnReaderPage(1, userInitiated = false)
            }

            6 -> {
                turnReaderPage(-1, userInitiated = false)
                adapter.preloadAround(
                    firstVisiblePosition = readerSpreadStartPosition(targetPosition),
                    visibleItemCount = visibleItemCount,
                    scrollDirection = SCROLL_DIRECTION_BACKWARD,
                    isFastScroll = false,
                    isIdle = true
                )
            }

            else -> {
                adapter.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
                adapter.preloadAround(
                    firstVisiblePosition = readerSpreadStartPosition(targetPosition),
                    visibleItemCount = visibleItemCount,
                    scrollDirection = direction,
                    isFastScroll = false,
                    isIdle = true
                )
            }
        }

        if (debugReaderStressTrimEvery > 0 &&
            debugReaderStressStep % debugReaderStressTrimEvery == 0
        ) {
            adapter.trimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        }

        if (debugReaderStressStep % DEBUG_READER_STRESS_LOG_EVERY == 0) {
            Log.i(
                DEBUG_READER_STRESS_TAG,
                "step=$debugReaderStressStep remaining=$debugReaderStressRemainingIterations " +
                    "current=$currentReaderPosition target=$targetPosition heapKb=${usedHeapKb()}"
            )
        }

        handler.postDelayed(debugReaderStressRunnable, debugReaderStressDelayMs)
    }

    private fun debugReaderStressTargetPosition(step: Int, totalItemCount: Int): Int {
        if (totalItemCount <= 1) {
            return 0
        }

        val lastIndex = totalItemCount - 1
        return when (step % DEBUG_READER_STRESS_TARGET_PATTERN_SIZE) {
            0 -> 0
            1 -> (totalItemCount / 4).coerceIn(0, lastIndex)
            2 -> (totalItemCount / 2).coerceIn(0, lastIndex)
            3 -> (totalItemCount * 3 / 4).coerceIn(0, lastIndex)
            4 -> lastIndex
            5 -> (lastIndex - 1).coerceAtLeast(0)
            6 -> (currentReaderPosition + 5).coerceIn(0, lastIndex)
            7 -> (currentReaderPosition - 4).coerceIn(0, lastIndex)
            8 -> (step * 7 % totalItemCount).coerceIn(0, lastIndex)
            else -> (lastIndex - (step * 11 % totalItemCount)).coerceIn(0, lastIndex)
        }
    }

    private fun usedHeapKb(): Long {
        val runtime = Runtime.getRuntime()
        return (runtime.totalMemory() - runtime.freeMemory()) / 1024L
    }

    private fun isDebuggableBuild(): Boolean {
        return applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    }

    private fun handleReaderTap() {
        if (readerPreviewPanelVisible) {
            hideReaderPreviewPanel()
            return
        }

        if (suppressReaderTap) {
            return
        }

        if (readerControlsVisible) {
            setReaderControlsVisible(false)
        } else {
            showReaderControlsTemporarily()
        }
    }

    private fun showReaderPreviewPanel() {
        if (readerPreviewPanelVisible || imageEntries.isEmpty()) {
            return
        }

        readerPreviewPanelVisible = true
        readerPreviewAdapter?.setDecodingEnabled(true)
        readerControlsController.cancelAutoHide()
        setReaderControlsVisible(true)
        scrollReaderPreviewToCurrentPage()

        readerPreviewScrim.animate().cancel()
        readerPreviewScrim.alpha = 0f
        readerPreviewScrim.visibility = View.VISIBLE
        readerPreviewScrim.animate()
            .alpha(1f)
            .setDuration(READER_PREVIEW_PANEL_ANIMATION_MS)
            .start()

        val panelWidth = readerPreviewPanelWidth()
        layoutReaderPreviewPanel.animate().cancel()
        layoutReaderPreviewPanel.translationX = panelWidth.toFloat()
        layoutReaderPreviewPanel.visibility = View.VISIBLE
        layoutReaderPreviewPanel.animate()
            .translationX(0f)
            .setDuration(READER_PREVIEW_PANEL_ANIMATION_MS)
            .start()
    }

    private fun hideReaderPreviewPanel() {
        if (!readerPreviewPanelVisible) {
            return
        }

        readerPreviewPanelVisible = false
        readerPreviewAdapter?.setDecodingEnabled(false)
        readerPreviewScrim.animate().cancel()
        readerPreviewScrim.animate()
            .alpha(0f)
            .setDuration(READER_PREVIEW_PANEL_ANIMATION_MS)
            .withEndAction {
                if (!readerPreviewPanelVisible) {
                    readerPreviewScrim.visibility = View.GONE
                    readerPreviewScrim.alpha = 1f
                }
            }
            .start()

        val panelWidth = readerPreviewPanelWidth()
        layoutReaderPreviewPanel.animate().cancel()
        layoutReaderPreviewPanel.animate()
            .translationX(panelWidth.toFloat())
            .setDuration(READER_PREVIEW_PANEL_ANIMATION_MS)
            .withEndAction {
                if (!readerPreviewPanelVisible) {
                    layoutReaderPreviewPanel.visibility = View.GONE
                    layoutReaderPreviewPanel.translationX = 0f
                    showReaderControlsTemporarily()
                }
            }
            .start()
    }

    private fun scrollReaderPreviewToCurrentPage() {
        val position = currentReaderPosition.coerceIn(0, imageEntries.lastIndex.coerceAtLeast(0))
        readerPreviewAdapter?.setSelectedPosition(position)
        listReaderPreview.post {
            if (imageEntries.isEmpty()) {
                return@post
            }

            val itemHeight = resources.getDimensionPixelSize(R.dimen.reader_preview_item_height)
            val offset = ((listReaderPreview.height - itemHeight) / 2).coerceAtLeast(0)
            (listReaderPreview.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(position, offset)
                ?: listReaderPreview.scrollToPosition(position)
        }
    }

    private fun readerPreviewPanelWidth(): Int {
        return layoutReaderPreviewPanel.width
            .takeIf { it > 0 }
            ?: resources.getDimensionPixelSize(R.dimen.reader_preview_panel_width)
    }

    private fun applyDebugPageZoom(scale: Float, panX: Float, panY: Float) {
        suppressReaderTap = true
        handler.removeCallbacks(clearSuppressReaderTapRunnable)
        handler.postDelayed(clearSuppressReaderTapRunnable, SUPPRESS_TAP_AFTER_ZOOM_MS)

        pageAdapter?.applyDebugZoomToVisiblePages(listReaderPages, scale, panX, panY)
    }

    private fun updateReaderProgress(firstVisibleItem: Int, totalItemCount: Int) {
        if (totalItemCount <= 0) {
            tvReaderProgress.text = ""
            sliderReaderProgress.max = 0
            sliderReaderProgress.progress = 0
            return
        }

        val currentPosition = displayedReaderPosition(firstVisibleItem, totalItemCount)
        val progressPosition = coveredReaderPosition(firstVisibleItem, totalItemCount) ?: currentPosition
        readerPreviewAdapter?.setSelectedPosition(currentPosition)
        updateReaderProgressText(progressPosition, totalItemCount)
        if (!isDraggingReaderSlider) {
            sliderReaderProgress.max = (totalItemCount - 1).coerceAtLeast(0)
            sliderReaderProgress.progress = progressPosition
        }
    }

    private fun coveredReaderPosition(adapterPosition: Int, sourceItemCount: Int): Int? =
        if (isDoublePageReading()) readerPagePositionMapper(sourceItemCount).lastSourcePositionInSpread(adapterPosition)
        else null

    private fun updateReaderProgressText(position: Int, totalItemCount: Int) {
        if (totalItemCount <= 0) {
            tvReaderProgress.text = ""
            return
        }

        val currentPage = position.coerceIn(0, totalItemCount - 1) + 1
        tvReaderProgress.text = getString(R.string.reader_page_progress, currentPage, totalItemCount)
    }

    private fun preloadReaderAround(
        firstVisiblePosition: Int,
        visibleItemCount: Int,
        scrollDirection: Int = readerScrollDirection,
        isFastScroll: Boolean = false,
        isIdle: Boolean = false,
        isDiscreteJump: Boolean = false,
        force: Boolean = false
    ) {
        val adapter = pageAdapter ?: return
        val layoutSpreadStart = readerSpreadStartLayoutPosition(firstVisiblePosition)
        val request = ReaderPreloadRequest(layoutSpreadStart, visibleItemCount, scrollDirection,
            isFastScroll, isIdle, isDiscreteJump)
        // 首页不变时，尾页进入视口、反向滑动与滚动模式切换仍需要更新解码窗口。
        if (!force && request == lastReaderPreloadRequest) {
            return
        }

        lastReaderPreloadRequest = request
        adapter.preloadAround(
            firstVisiblePosition = layoutSpreadStart,
            visibleItemCount = visibleItemCount,
            scrollDirection = scrollDirection,
            isFastScroll = isFastScroll,
            isIdle = isIdle,
            isDiscreteJump = isDiscreteJump
        )
    }

    // 测试接口：仅供单元测试注入执行器、读取阅读状态并触发保存/跳页，不参与运行时逻辑。
    internal var readerLoadExecutorForTest: ExecutorService
        get() = readerLoadExecutor
        set(value) {
            readerLoadExecutor = value
        }

    internal var readerProgressExecutorForTest: ExecutorService
        get() = readerProgressExecutor
        set(value) {
            readerProgressExecutor = value
        }

    internal val preparedReaderViewModelForTest: MangaReaderViewModel
        get() = preparedReaderViewModel

    internal val imageEntriesForTest: List<String>
        get() = imageEntries

    internal val currentReaderPositionForTest: Int
        get() = currentReaderPosition

    internal fun setPendingReaderProgressForTest(position: Int, offset: Int) {
        pendingRestorePosition = position
        pendingRestoreOffset = offset
    }

    internal fun saveReaderPositionForTest(forceCommit: Boolean) {
        saveReaderPosition(forceCommit)
    }

    internal val listReaderPagesForTest: ZoomableReaderRecyclerView
        get() = listReaderPages

    internal val readerLayoutManagerForTest: LinearLayoutManager
        get() = readerLayoutManager

    internal val currentReaderOffsetForTest: Int
        get() = currentReaderOffset

    internal val pendingRestorePositionForTest: Int?
        get() = pendingRestorePosition

    internal val pendingRestoreOffsetForTest: Int
        get() = pendingRestoreOffset

    internal val restoreAttemptCountForTest: Int
        get() = restoreAttemptCount

    internal fun readerPagePositionMapperForTest(sourceItemCount: Int): ReaderPagePositionMapper =
        readerPagePositionMapper(sourceItemCount)

    internal val tvReaderStatusForTest: TextView
        get() = tvReaderStatus

    internal val firstReaderPageReadyMetricReportedForTest: Boolean
        get() = firstReaderPageReadyMetricReported

    internal val pageAdapterForTest: ReaderPageAdapterController?
        get() = pageAdapter

    internal val debugReaderStressStepForTest: Int
        get() = debugReaderStressStep

    internal fun readerSpreadStartSourcePositionForTest(pagePosition: Int): Int =
        readerSpreadStartSourcePosition(pagePosition)

    internal fun jumpReaderToPageForTest(position: Int) {
        jumpReaderToPage(position)
    }

    private fun jumpReaderToPage(position: Int, userInitiated: Boolean = true) {
        if (imageEntries.isEmpty()) {
            return
        }

        clearPendingReaderPosition()
        val targetPosition = position.coerceIn(0, imageEntries.lastIndex)
        if (userInitiated && targetPosition != initialReaderSourcePosition) noteStartOverNavigation()
        val layoutPosition = readerSpreadStartPosition(targetPosition)
        readerLayoutManager.scrollToPositionWithOffset(layoutPosition, 0)
        scheduleNextMangaEndCheck()
        currentReaderPosition = readerSpreadStartSourcePosition(targetPosition)
        currentReaderOffset = 0
        updateReaderTranslationVisibility()
        updateReaderProgress(layoutPosition, imageEntries.size)
        saveReaderPosition(forceCommit = true)
        preloadReaderAround(
            firstVisiblePosition = layoutPosition,
            visibleItemCount = if (isDoublePageReading()) 2 else 1,
            isDiscreteJump = true,
            force = true
        )
    }

    private fun turnReaderPage(delta: Int, userInitiated: Boolean = true) {
        if (imageEntries.isEmpty()) {
            return
        }

        clearPendingReaderPosition()
        val firstVisiblePosition = readerLayoutManager.findFirstVisibleItemPosition()
            .takeIf { it != RecyclerView.NO_POSITION }
            ?: readerSpreadStartPosition(currentReaderPosition)
        val currentPosition = displayedReaderPosition(firstVisiblePosition, imageEntries.size)
        val mapper = readerPagePositionMapper(imageEntries.size)
        val currentLayoutSpreadStart = mapper.spreadStartAdapterPositionForSourcePosition(currentPosition)
        val layoutStep = if (isDoublePageReading()) 2 else 1
        val lastLayoutSpreadStart = mapper.spreadStartAdapterPosition(mapper.adapterItemCount - 1)
        val targetLayoutPosition = (currentLayoutSpreadStart + (delta * layoutStep))
            .coerceIn(0, lastLayoutSpreadStart)
        val targetPosition = mapper.sourcePositionForAdapterPosition(targetLayoutPosition)
            ?: return
        if (targetLayoutPosition == currentLayoutSpreadStart) {
            return
        }

        jumpReaderToPage(targetPosition, userInitiated)
    }

    private fun scheduleReaderPositionCheckpoint() {
        if (destroyed) {
            return
        }
        handler.removeCallbacks(readerCheckpointRunnable)
        handler.postDelayed(readerCheckpointRunnable, READER_PROGRESS_CHECKPOINT_DELAY_MS)
    }

    private fun saveReaderPosition(forceCommit: Boolean = false) {
        if (sourcePrivacy.canRead()) persistReaderPosition(forceCommit)
    }

    private fun persistReaderPosition(forceCommit: Boolean) {
        if (AppSettings.isIncognitoModeEnabled(this) ||
            startFromBeginningPending ||
            (intent.getBooleanExtra(EXTRA_RETURN_TO_CURRENT_PREVIEW, false) && !nextReaderWasReady)
        ) return
        val file = archiveFile ?: return
        if (imageEntries.isEmpty()) {
            return
        }

        val firstVisible = readerLayoutManager.findFirstVisibleItemPosition()
        val pendingPosition = pendingRestorePosition
        val positionToSave: Int
        val offsetToSave: Int
        if (pendingPosition != null) {
            positionToSave = pendingPosition.coerceIn(0, imageEntries.lastIndex)
            offsetToSave = if (isHorizontalReading()) 0 else pendingRestoreOffset
        } else {
            if (firstVisible != RecyclerView.NO_POSITION) updateCurrentReaderPosition(firstVisible)
            positionToSave = currentReaderPosition
            offsetToSave = currentReaderOffset
        }

        val matchesVisiblePage = firstVisible != RecyclerView.NO_POSITION &&
            (pendingPosition == null || displayedReaderPosition(firstVisible, imageEntries.size) == positionToSave)
        // Recreating the reader at the same anchor may temporarily leave the spread offscreen.
        val coveredPosition = (if (matchesVisiblePage) coveredReaderPosition(firstVisible, imageEntries.size) else null)
            ?: ReaderProgressStore.savedCoveredPosition(this, file, positionToSave)
        readerProgressController.save(
            file = file,
            position = positionToSave,
            offset = offsetToSave,
            forceCommit = forceCommit,
            coveredPosition = coveredPosition,
            totalCount = imageEntries.size,
            entryName = imageEntries.getOrNull(positionToSave),
            failureLog = failureLog
        )
    }

    private fun updateCurrentReaderPosition(firstVisiblePosition: Int) {
        val previousPosition = currentReaderPosition
        currentReaderPosition = displayedReaderPosition(firstVisiblePosition, imageEntries.size)
        if (previousPosition != currentReaderPosition) {
            updateReaderTranslationVisibility()
        }
        currentReaderOffset = if (isHorizontalReading()) {
            0
        } else {
            readerChildStartForPosition(currentReaderPosition) ?: currentReaderOffset
        }
    }

    private fun updateReaderTranslationVisibility() {
        val button = findViewById<Button>(R.id.btnReaderTranslate) ?: return
        val archive = archiveFile
        val allowed = ReaderDerivationPrivacy.ordinaryPath(this, archive) != null
        findViewById<Button>(R.id.btnReaderEnhance)?.visibility = if (allowed) View.VISIBLE else View.GONE
        val entry = imageEntries.getOrNull(currentReaderPosition)
        val supportedPage = allowed && archive != null && !ComicArchive.isPdf(archive) &&
            entry != null && TranslationPageSource.supportsEntry(entry)
        button.visibility = if (supportedPage && TranslationModels.isAvailable(this)) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun restoreReaderPosition() {
        val file = archiveFile ?: return
        val restored = restoredReaderPosition?.also { restoredReaderPosition = null }
        val (position, resolvedOffset) = if (restored != null) {
            restored.first.coerceIn(0, imageEntries.lastIndex.coerceAtLeast(0)) to restored.second
        } else {
            resolveSavedReaderPosition(readerProgressController.readResumePosition(file), imageEntries)
        }
        if (initialReaderSourcePosition == null) initialReaderSourcePosition = position
        val offset = if (isHorizontalReading() || restoreReaderPositionAfterOrientationChange) {
            0
        } else {
            resolvedOffset
        }

        currentReaderPosition = readerSpreadStartSourcePosition(position)
        currentReaderOffset = offset
        pendingRestorePosition = position
        pendingRestoreOffset = offset
        restoreAttemptCount = 0
        applyPendingReaderPosition()
    }

    private fun applyPendingReaderPosition() {
        val position = pendingRestorePosition ?: return
        if (imageEntries.isEmpty()) {
            clearPendingReaderPosition()
            return
        }

        listReaderPages.post {
            if (pendingRestorePosition != position) {
                return@post
            }

            val layoutPosition = readerSpreadStartPosition(position)
            readerLayoutManager.scrollToPositionWithOffset(layoutPosition, pendingRestoreOffset)
            scheduleNextMangaEndCheck()
            updateReaderProgress(layoutPosition, imageEntries.size)

            if (restoreAttemptCount < RESTORE_READER_POSITION_MAX_ATTEMPTS) {
                restoreAttemptCount++
                schedulePendingReaderPositionRetry()
            } else {
                clearPendingReaderPosition()
            }
        }
    }

    private fun schedulePendingReaderPositionRetry() {
        if (restoreRetryScheduled) {
            return
        }

        restoreRetryScheduled = true
        handler.postDelayed(
            {
                restoreRetryScheduled = false
                applyPendingReaderPosition()
            },
            RESTORE_READER_POSITION_RETRY_MS
        )
    }

    private fun clearPendingReaderPosition() {
        pendingRestorePosition = null
        pendingRestoreOffset = 0
        restoreAttemptCount = 0
        restoreRetryScheduled = false
    }

    private fun visibleReaderItemCount(): Int {
        val first = readerLayoutManager.findFirstVisibleItemPosition()
        val last = readerLayoutManager.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) {
            return 1
        }
        return (last - first + 1).coerceAtLeast(1)
    }

    private fun readerChildStartForPosition(position: Int): Int? {
        val child = readerLayoutManager.findViewByPosition(position) ?: return null
        return if (isHorizontalReading()) {
            child.left
        } else {
            child.top
        }
    }

    private fun displayedReaderPosition(firstVisiblePosition: Int, totalItemCount: Int): Int {
        if (totalItemCount <= 0) {
            return 0
        }

        if (isHorizontalReading()) {
            val mapper = readerPagePositionMapper(totalItemCount)
            return mapper.displayedSourcePositionForAdapterPosition(
                adapterPosition = firstVisiblePosition,
                fallbackSourcePosition = firstVisiblePosition.coerceIn(0, totalItemCount - 1)
            )
        }

        if (isAtVerticalReaderEnd(totalItemCount)) {
            return totalItemCount - 1
        }

        val centeredPosition = centerVisibleReaderPosition()
        return (if (centeredPosition != RecyclerView.NO_POSITION) {
            centeredPosition
        } else {
            firstVisiblePosition
        }).coerceIn(0, totalItemCount - 1)
    }

    private fun isAtVerticalReaderEnd(totalItemCount: Int): Boolean {
        if (isHorizontalReading() || totalItemCount <= 0 || listReaderPages.childCount <= 0) {
            return false
        }

        val lastVisiblePosition = readerLayoutManager.findLastVisibleItemPosition()
        return lastVisiblePosition == totalItemCount - 1 && !listReaderPages.canScrollVertically(1)
    }

    private fun updateNextMangaAtEnd() {
        if (!isReaderActive()) return
        if (!AppSettings.isNextMangaEnabled(this)) {
            atMangaEnd = false
            nextLookupGeneration++
            nextManga = null
            btnNextManga.visibility = View.GONE
            return
        }
        val file = archiveFile ?: return
        if (file.absolutePath.startsWith(cacheDir.absolutePath + File.separator)) return
        val count = imageEntries.size
        val atEnd = if (count == 0 || listReaderPages.childCount == 0) {
            false
        } else if (isHorizontalReading()) {
            val lastPage = readerPagePositionMapper().adapterPositionForSourcePosition(count - 1)
            readerLayoutManager.findLastVisibleItemPosition() >= lastPage &&
                !listReaderPages.canScrollHorizontally(if (readerLayoutManager.reverseLayout) -1 else 1)
        } else {
            isAtVerticalReaderEnd(count)
        }
        if (atEnd == atMangaEnd) return
        atMangaEnd = atEnd
        val generation = ++nextLookupGeneration
        nextManga = null
        if (!atEnd) {
            btnNextManga.visibility = View.GONE
            return
        }
        btnNextManga.visibility = View.VISIBLE
        btnNextManga.isEnabled = false
        btnNextManga.setText(R.string.reader_next_loading)
        val order = DirectorySortPolicy.savedOrder(PrefsGateway.open(this, "saf_prefs"))
        executeReaderLoadTask {
            val result = runCatching { findNextManga(file, order, sourcePrivacy::allowsRelatedBook) }
            runOnUiThread {
                if (!isReaderActive() || !atMangaEnd || generation != nextLookupGeneration ||
                    !AppSettings.isNextMangaEnabled(this)) return@runOnUiThread
                nextManga = result.getOrNull()?.takeIf(sourcePrivacy::allowsRelatedBook)
                btnNextManga.isEnabled = nextManga != null || result.isFailure
                btnNextManga.text = when {
                    result.isFailure -> getString(R.string.reader_next_unavailable)
                    nextManga == null -> getString(R.string.reader_no_next_manga)
                    else -> getString(R.string.reader_next_manga, nextManga!!.name)
                }
            }
        }
    }

    private fun scheduleNextMangaEndCheck() {
        if (destroyed) return
        listReaderPages.doOnPreDraw {
            if (!destroyed) updateNextMangaAtEnd()
        }
    }

    private fun chooseNextManga() {
        if (!sourcePrivacy.checkAccess()) return
        if (!AppSettings.isNextMangaEnabled(this)) {
            updateNextMangaAtEnd()
            return
        }
        val file = nextManga ?: run {
            atMangaEnd = false
            updateNextMangaAtEnd()
            return
        }
        if (!sourcePrivacy.allowsRelatedBook(file) || !file.isFile) {
            Toast.makeText(this, R.string.reader_next_unavailable, Toast.LENGTH_SHORT).show()
            atMangaEnd = false
            updateNextMangaAtEnd()
            return
        }
        if (hasSavedReadingProgress(this, file)) {
            val dialog = AlertDialog.Builder(this)
                .setTitle(file.name)
                .setMessage(R.string.reader_progress_dialog_message)
                .setPositiveButton(R.string.continue_reading) { _, _ -> openNextManga(file, false) }
                .setNegativeButton(R.string.read_from_beginning) { _, _ -> openNextManga(file, true) }
                .setNeutralButton(R.string.cancel, null)
                .createRounded()
            sourcePrivacy.showDialog(dialog)
        } else {
            openNextManga(file, false)
        }
    }

    private fun openNextManga(file: File, fromBeginning: Boolean) {
        if (!sourcePrivacy.checkAccess() || !sourcePrivacy.allowsRelatedBook(file)) return
        if (!AppSettings.isNextMangaEnabled(this)) {
            updateNextMangaAtEnd()
            return
        }
        if (!file.isFile) {
            Toast.makeText(this, R.string.reader_next_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        saveReaderPosition(forceCommit = true)
        clearNextHandoff()
        val token = UUID.randomUUID().toString()
        nextHandoffToken = token
        registerNextHandoffReceiver(token)
        val target = if (ComicArchive.isPdf(file)) MangaReaderActivity::class.java
            else MangaReaderPrepareActivity::class.java
        try {
            val readerIntent = Intent(this, target).apply {
                putExtra(EXTRA_ARCHIVE_PATH, file.absolutePath)
                putExtra(EXTRA_START_FROM_BEGINNING, fromBeginning)
                putExtra(EXTRA_NEXT_HANDOFF_TOKEN, token)
                putExtra(EXTRA_RETURN_TO_CURRENT_PREVIEW, true)
            }
            if (!ReaderSourcePrivacy.authorizeLaunch(this, readerIntent, file)) {
                clearNextHandoff()
                return
            }
            startActivity(readerIntent)
        } catch (_: Exception) {
            clearNextHandoff()
            Toast.makeText(this, R.string.reader_next_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun registerNextHandoffReceiver(token: String) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra(EXTRA_NEXT_HANDOFF_TOKEN) == token) finish()
            }
        }
        ContextCompat.registerReceiver(this, receiver, IntentFilter(ACTION_NEXT_READER_READY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        nextHandoffReceiver = receiver
    }

    private fun clearNextHandoff() {
        nextHandoffReceiver?.let { unregisterReceiver(it) }
        nextHandoffReceiver = null
        nextHandoffToken = null
    }

    private fun centerVisibleReaderPosition(): Int {
        if (listReaderPages.childCount <= 0) {
            return RecyclerView.NO_POSITION
        }

        val viewportCenterY = listReaderPages.height / 2
        var bestPosition = RecyclerView.NO_POSITION
        var bestDistance = Int.MAX_VALUE
        for (index in 0 until listReaderPages.childCount) {
            val child = listReaderPages.getChildAt(index)
            val position = listReaderPages.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION ||
                child.bottom <= 0 ||
                child.top >= listReaderPages.height
            ) {
                continue
            }

            val childCenterY = (child.top + child.bottom) / 2
            val distance = abs(childCenterY - viewportCenterY)
            if (distance < bestDistance) {
                bestDistance = distance
                bestPosition = position
            }
        }
        return bestPosition
    }

    private fun readerLayoutOrientation(): Int {
        return if (isHorizontalReading()) {
            LinearLayoutManager.HORIZONTAL
        } else {
            LinearLayoutManager.VERTICAL
        }
    }

    private fun isHorizontalReading(): Boolean {
        return readingDirection == AppSettings.READING_DIRECTION_RIGHT_TO_LEFT ||
            readingDirection == AppSettings.READING_DIRECTION_LEFT_TO_RIGHT
    }

    private fun isDoublePageReading(): Boolean {
        return doublePageReadingEnabled &&
            doublePageModeUnavailableReason(
                isHorizontalReading = isHorizontalReading(),
                isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            ) == null
    }

    private fun changeReadingDirection(direction: String) {
        if (direction == readingDirection) {
            return
        }
        readerPositionForRecreation = captureReaderPositionForRecreation()
        AppSettings.setReadingDirection(this, direction)
        val directionNameResource = when (direction) {
            AppSettings.READING_DIRECTION_LEFT_TO_RIGHT -> R.string.reading_direction_left_to_right
            AppSettings.READING_DIRECTION_RIGHT_TO_LEFT -> R.string.reading_direction_right_to_left
            else -> R.string.reading_direction_top_to_bottom
        }
        Toast.makeText(
            this,
            getString(R.string.reading_direction_current, getString(directionNameResource)),
            Toast.LENGTH_SHORT
        ).show()
        recreate()
    }

    private fun toggleDoublePageReading() {
        when (
            doublePageModeUnavailableReason(
                isHorizontalReading = isHorizontalReading(),
                isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            )
        ) {
            DoublePageModeUnavailableReason.VERTICAL_READING -> {
                Toast.makeText(
                    this,
                    R.string.double_page_requires_horizontal_reading,
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            DoublePageModeUnavailableReason.LANDSCAPE_REQUIRED -> {
                Toast.makeText(
                    this,
                    R.string.double_page_requires_landscape,
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            null -> Unit
        }

        readerPositionForRecreation = captureReaderPositionForRecreation()
        // The outgoing Activity must still checkpoint using its current adapter layout.
        AppSettings.setDoublePageReadingEnabled(this, !doublePageReadingEnabled)
        recreate()
    }

    private fun captureReaderPositionForRecreation(): Pair<Int, Int> {
        pendingRestorePosition?.let { pendingPosition ->
            return pendingPosition to pendingRestoreOffset
        }

        if (imageEntries.isNotEmpty() && ::readerLayoutManager.isInitialized) {
            val firstVisible = readerLayoutManager.findFirstVisibleItemPosition()
            if (firstVisible != RecyclerView.NO_POSITION) {
                updateCurrentReaderPosition(firstVisible)
            }
        }
        return currentReaderPosition to currentReaderOffset
    }

    private fun updateReaderModeButtons() {
        if (
            !::btnReaderDirectionTopToBottom.isInitialized ||
            !::btnReaderDirectionLeftToRight.isInitialized ||
            !::btnReaderDirectionRightToLeft.isInitialized ||
            !::btnReaderDoublePage.isInitialized
        ) {
            return
        }

        btnReaderDirectionTopToBottom.isSelected =
            readingDirection == AppSettings.READING_DIRECTION_TOP_TO_BOTTOM
        btnReaderDirectionLeftToRight.isSelected =
            readingDirection == AppSettings.READING_DIRECTION_LEFT_TO_RIGHT
        btnReaderDirectionRightToLeft.isSelected =
            readingDirection == AppSettings.READING_DIRECTION_RIGHT_TO_LEFT

        val unavailableReason = doublePageModeUnavailableReason(
            isHorizontalReading = isHorizontalReading(),
            isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        )
        val isEnabledForCurrentLayout = doublePageReadingEnabled && unavailableReason == null
        btnReaderDoublePage.setImageResource(R.drawable.png_reader_double_page_mode)
        btnReaderDoublePage.isSelected = isEnabledForCurrentLayout
        btnReaderDoublePage.alpha = if (unavailableReason == null) 1f else 0.5f
        btnReaderDoublePage.contentDescription = getString(
            if (isEnabledForCurrentLayout) {
                R.string.double_page_reading_enabled
            } else {
                R.string.double_page_reading_disabled
            }
        )
    }

    private fun restoreDoublePageSpreadAnchor(file: File, sourceItemCount: Int) {
        if (!isDoublePageReading() || doublePageSpreadAnchorSourcePosition != null ||
            shouldStartFromBeginning || explicitStartPageIndex in 0 until sourceItemCount
        ) return

        val saved = readerProgressController.readResumePosition(file)
        val position = resolveSavedDoublePageAnchor(
            restoredPosition = restoredReaderPosition?.first,
            saved = saved,
            imageEntries = imageEntries,
            hasCoveredAtRestoredPosition = { pos -> ReaderProgressStore.savedCoveredPosition(this, file, pos) != null }
        ) ?: return
        if (position !in 0 until sourceItemCount) return
        if (readerPagePositionMapper(sourceItemCount).spreadStartSourcePositionForSourcePosition(position) != position) {
            doublePageSpreadAnchorSourcePosition = position
        }
    }

    private fun readerPagePositionMapper(sourceItemCount: Int = imageEntries.size): ReaderPagePositionMapper {
        return ReaderPagePositionMapper(
            sourceItemCount = sourceItemCount,
            doublePageReading = isDoublePageReading(),
            coverSinglePage = readerCoverSinglePageEnabled,
            spreadAnchorSourcePosition = doublePageSpreadAnchorSourcePosition
        )
    }

    private fun readerPageDisplayWidth(): Int {
        val viewportWidth = listReaderPages.width
            .takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels.coerceAtLeast(MIN_READER_IMAGE_WIDTH)
        return if (isDoublePageReading()) {
            (viewportWidth / 2).coerceAtLeast(1)
        } else {
            viewportWidth
        }
    }

    private fun readerPageDisplayHeight(): Int {
        if (stableReaderDisplayHeight <= 0) {
            stableReaderDisplayHeight = listReaderPages.height
                .takeIf { it > 0 }
                ?: 0
        }
        return stableReaderDisplayHeight
            .takeIf { it > 0 }
            ?: resources.displayMetrics.heightPixels.coerceAtLeast(MIN_READER_IMAGE_WIDTH)
    }

    private fun readerSpreadStartPosition(pagePosition: Int): Int {
        return readerPagePositionMapper().spreadStartAdapterPositionForSourcePosition(pagePosition)
    }

    private fun readerSpreadStartLayoutPosition(layoutPosition: Int): Int {
        return readerPagePositionMapper().spreadStartAdapterPosition(layoutPosition)
    }

    private fun readerSpreadStartSourcePosition(pagePosition: Int): Int {
        return readerPagePositionMapper()
            .spreadStartSourcePositionForSourcePosition(pagePosition)
    }

    private fun isPendingReaderPosition(position: Int): Boolean {
        val pendingPosition = pendingRestorePosition ?: return false
        return readerSpreadStartSourcePosition(position) == readerSpreadStartSourcePosition(pendingPosition)
    }

    private fun readerPageDecodeScale(): Int {
        return HIGH_QUALITY_READER_DECODE_SCALE
    }

    private fun handleVolumePageTurnKey(event: KeyEvent): Boolean {
        if (!volumeKeyPageTurnEnabled ||
            readerControlsVisible ||
            readerPreviewPanelVisible ||
            pageEnhancementDialog != null ||
            !isVolumePageTurnKey(event.keyCode)
        ) {
            return false
        }

        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastVolumePageTurnAt >= VOLUME_KEY_PAGE_TURN_MIN_INTERVAL_MS) {
                lastVolumePageTurnAt = now
                val delta = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                    1
                } else {
                    -1
                }
                turnReaderPage(delta)
            }
        }
        return true
    }

    private fun isVolumePageTurnKey(keyCode: Int): Boolean {
        return keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP
    }

    private fun showReaderControlsTemporarily() {
        readerControlsController.showTemporarily()
    }

    private fun setReaderControlsVisible(visible: Boolean) {
        if (!visible && readerPreviewPanelVisible) {
            return
        }

        readerControlsController.setVisible(visible)
    }

    private fun updateReaderGestureExclusionRects() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !::rootView.isInitialized) {
            return
        }

        val width = rootView.width
        val height = rootView.height
        val exclusionRects = if (!readerControlsVisible &&
            !readerPreviewPanelVisible &&
            width > 0 &&
            height > 0
        ) {
            val edgeWidth = (resources.displayMetrics.density *
                READER_GESTURE_EXCLUSION_EDGE_WIDTH_DP)
                .roundToInt()
                .coerceAtLeast(1)
                .coerceAtMost((width / 4).coerceAtLeast(1))
            listOf(
                Rect(0, 0, edgeWidth, height),
                Rect(width - edgeWidth, 0, width, height)
            )
        } else {
            emptyList()
        }
        rootView.systemGestureExclusionRects = exclusionRects
    }

    private fun showError(message: String) {
        tvReaderStatus.text = message
        tvReaderStatus.visibility = View.VISIBLE
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun executeReaderLoadTask(block: () -> Unit) {
        executeReaderLoadTask(cacheLease = null, block = block)
    }

    private fun executeReaderLoadTask(
        cacheLease: PreparedReaderCacheLeaseRegistry.Lease?,
        block: () -> Unit
    ) {
        if (destroyed || !sourcePrivacy.canRead()) {
            cacheLease?.close()
            return
        }

        if (cacheLease != null) {
            val task = PreparedReaderCacheLeaseTask(
                lease = cacheLease,
                shouldRun = { !destroyed && sourcePrivacy.canRead() }
            ) {
                runReaderLoadBlock(block)
            }
            try {
                readerLoadExecutor.execute(task)
            } catch (throwable: Throwable) {
                task.cancelBeforeRun()
                failureLog.error(READER_LOG_TAG, "reader load task was rejected", throwable)
            }
            return
        }

        try {
            readerLoadExecutor.execute {
                if (!destroyed && sourcePrivacy.canRead()) {
                    runReaderLoadBlock(block)
                }
            }
        } catch (throwable: Throwable) {
            failureLog.error(READER_LOG_TAG, "reader load task was rejected", throwable)
        }
    }

    private fun runReaderLoadBlock(block: () -> Unit) {
        try {
            block()
        } catch (throwable: Throwable) {
            failureLog.error(READER_LOG_TAG, "reader load task failed", throwable)
        }
    }

    private fun isReaderActive(): Boolean {
        return !destroyed && !isFinishing && !isDestroyed && sourcePrivacy.checkAccess()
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

    companion object {
        const val EXTRA_ARCHIVE_PATH = "archive_path"
        const val EXTRA_NEXT_HANDOFF_TOKEN = "next_handoff_token"
        const val EXTRA_RETURN_TO_CURRENT_PREVIEW = "return_to_current_preview"
        private const val ACTION_NEXT_READER_READY = "com.example.comiclab.NEXT_READER_READY"
        private const val STATE_NEXT_HANDOFF_TOKEN = "state_next_handoff_token"
        private const val STATE_NEXT_READER_READY = "state_next_reader_ready"
        private const val STATE_START_FROM_BEGINNING_PENDING = "state_start_from_beginning_pending"
        const val EXTRA_START_FROM_BEGINNING = "start_from_beginning"
        const val EXTRA_START_PAGE_INDEX = "start_page_index"
        const val EXTRA_PREPARED_READER_CACHE_DIR = "prepared_reader_cache_dir"
        internal const val EXTRA_PREPARED_READER_HANDOFF_ID = "prepared_reader_handoff_id"
        const val EXTRA_READER_LOAD_STARTED_AT_NANOS = "reader_load_started_at_nanos"
        const val EXTRA_DEBUG_READER_STRESS = "debug_reader_stress"
        const val EXTRA_DEBUG_READER_STRESS_ITERATIONS = "debug_reader_stress_iterations"
        const val EXTRA_DEBUG_READER_STRESS_DELAY_MS = "debug_reader_stress_delay_ms"
        const val EXTRA_DEBUG_READER_STRESS_TRIM_EVERY = "debug_reader_stress_trim_every"

        private const val MIN_READER_IMAGE_WIDTH = 320
        private const val HIGH_QUALITY_READER_DECODE_SCALE = 3
        private const val READER_PREVIEW_PANEL_ANIMATION_MS = 180L
        private const val SUPPRESS_TAP_AFTER_ZOOM_MS = 250L
        private const val RESTORE_READER_POSITION_MAX_ATTEMPTS = 16
        private const val RESTORE_READER_POSITION_RETRY_MS = 250L
        private const val READER_VIEW_CACHE_SIZE = 2
        private const val READER_GESTURE_EXCLUSION_EDGE_WIDTH_DP = 36f
        private const val FAST_SCROLL_DY_THRESHOLD_PX = 160
        private const val VOLUME_KEY_PAGE_TURN_MIN_INTERVAL_MS = 180L
        private const val SCROLL_DIRECTION_FORWARD = 1
        private const val SCROLL_DIRECTION_BACKWARD = -1
        private const val DEFAULT_DEBUG_READER_STRESS_ITERATIONS = 360
        private const val MAX_DEBUG_READER_STRESS_ITERATIONS = 5_000
        private const val DEFAULT_DEBUG_READER_STRESS_DELAY_MS = 45L
        private const val MIN_DEBUG_READER_STRESS_DELAY_MS = 16L
        private const val MAX_DEBUG_READER_STRESS_DELAY_MS = 1_000L
        private const val DEFAULT_DEBUG_READER_STRESS_TRIM_EVERY = 24
        private const val MAX_DEBUG_READER_STRESS_TRIM_EVERY = 500
        private const val DEBUG_READER_STRESS_PATTERN_SIZE = 8
        private const val DEBUG_READER_STRESS_TARGET_PATTERN_SIZE = 10
        private const val DEBUG_READER_STRESS_START_DELAY_MS = 700L
        private const val DEBUG_READER_STRESS_LOG_EVERY = 30
        private const val DEBUG_READER_STRESS_TAG = "ComicLabReaderStress"
        private const val READER_LOG_TAG = "ComicLabReader"
        private const val STATE_READER_ORIENTATION = "reader_orientation"
        private const val STATE_READER_POSITION = "reader_position"
        private const val STATE_INITIAL_READER_SOURCE_POSITION = "initial_reader_source_position"
        private const val STATE_READER_OFFSET = "reader_offset"
        private const val STATE_READER_DOUBLE_PAGE_SPREAD_ANCHOR = "reader_double_page_spread_anchor"
        private const val NO_EXPLICIT_START_PAGE = -1

        fun savedReadingProgress(context: Context, file: File): ComicLabMangaProgress? {
            return ReaderProgressStore.savedReadingProgress(context, file)
        }

        fun restoreReadingProgress(
            context: Context,
            file: File,
            progress: ComicLabMangaProgress
        ) {
            ReaderProgressStore.restoreReadingProgress(context, file, progress)
        }

        fun hasSavedReadingProgress(context: Context, file: File): Boolean {
            return ReaderProgressStore.hasSavedReadingProgress(context, file)
        }

        fun savedReadingPageCount(context: Context, file: File, totalCount: Int): Int {
            return ReaderProgressStore.savedReadingPageCount(context, file, totalCount)
        }

    }
}

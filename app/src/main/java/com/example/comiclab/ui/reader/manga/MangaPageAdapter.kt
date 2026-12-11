package com.example.comiclab.ui.reader.manga

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.example.comiclab.core.diagnostics.ReaderFailureLog
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.appcompat.widget.AppCompatImageView
import com.example.comiclab.AppSettings
import com.example.comiclab.ComicArchive
import com.example.comiclab.core.archive.PdfRenderSizePolicy
import com.example.comiclab.core.diagnostics.CrashLogManager
import com.example.comiclab.core.diagnostics.PdfReaderDiagnostics
import com.example.comiclab.core.diagnostics.formatReaderDecodeQueueTiming
import com.example.comiclab.MAX_READER_DECODE_HEIGHT
import com.example.comiclab.MAX_READER_DECODE_WIDTH
import com.example.comiclab.MAX_READER_TILE_DECODE_WIDTH
import com.example.comiclab.R
import com.example.comiclab.readerPageContentGravity
import com.example.comiclab.core.reader.decode.calculatePdfPreviewWidth
import com.example.comiclab.core.reader.decode.calculatePdfRenderWidthByPixelBudget
import com.example.comiclab.core.reader.decode.pdfDecodeThreadCountForScroll
import com.example.comiclab.core.reader.decode.fastPdfPreviewPreloadPriorityForReader
import com.example.comiclab.core.reader.decode.isReaderTileVisible
import com.example.comiclab.core.reader.decode.pdfFullBitmapCacheSizeKb
import com.example.comiclab.core.reader.decode.pdfTileBitmapCacheSizeKb
import com.example.comiclab.core.reader.decode.reducedDecodeDimensionForRetry
import com.example.comiclab.core.reader.decode.shouldCancelPreloadAfterOutOfMemory
import com.example.comiclab.core.reader.decode.shouldPreloadBackgroundFullPagesForReader
import com.example.comiclab.core.reader.decode.shouldRefreshBoundReaderPageImmediately
import com.example.comiclab.core.reader.decode.shouldReleasePreviewAfterFullDecode
import com.example.comiclab.core.reader.decode.shouldRetryFullPageAfterFailure
import com.example.comiclab.core.reader.decode.shouldRetryPdfPageAfterFailure
import com.example.comiclab.core.reader.decode.shouldScheduleImmediateFullDecodeForReader
import com.example.comiclab.core.reader.decode.shouldSkipPdfPreloadAfterMemoryTrim
import com.example.comiclab.core.reader.decode.shouldSkipTiledPdfPreviewDecodeAfterMemoryTrim
import com.example.comiclab.core.reader.decode.shouldUsePdfTiledRendering
import com.example.comiclab.core.reader.decode.visiblePreviewPriorityForReader
import com.example.comiclab.core.reader.layout.ReaderPagePositionMapper
import com.example.comiclab.ui.reader.manga.page.calculateDisplayHeight
import com.example.comiclab.ui.reader.manga.page.calculateFitInsideSize
import com.example.comiclab.ui.reader.manga.page.calculateSampleSizeForWidth
import com.example.comiclab.ui.reader.manga.page.buildPageTiles
import com.example.comiclab.ui.reader.manga.page.PageTile
import com.example.comiclab.ui.reader.manga.page.PreloadWindow
import com.example.comiclab.ui.reader.manga.page.sourceToDisplayY
import java.io.File
import java.util.Collections
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
internal class MangaPageAdapter(
    private val context: Context,
    private val recyclerView: RecyclerView,
    private val archiveFile: File,
    private val session: ComicArchive.ImageReaderSession,
    private val entries: List<String>,
    private val baseDisplayWidth: Int,
    private val baseDisplayHeight: Int,
    private val decodeWidth: Int,
    private val decodeHeight: Int,
    private val readingDirection: String,
    private val doublePageReading: Boolean,
    private val coverSinglePage: Boolean,
    private val onPageReady: (position: Int) -> Unit,
    private val onPageTap: () -> Unit,
    private val onPageDecoded: (position: Int) -> Unit = {},
    private val spreadAnchorSourcePosition: Int? = null,
    private val failureLog: ReaderFailureLog = ReaderFailureLog(context, archiveFile)
) : RecyclerView.Adapter<MangaPageAdapter.PageViewHolder>(), ReaderPageAdapterController {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isPdfSource = session.isPdfSource()
    private val pdfDiagnostics = if (isPdfSource) PdfReaderDiagnostics.begin(context, archiveFile) else null
    private val hasIndependentPdfSessions = isPdfSource &&
        archiveFile.extension.equals("pdf", ignoreCase = true)
    private val decoderSessions = Collections.synchronizedSet(mutableSetOf(session))
    private val nextPdfWorkerSession = AtomicInteger(0)
    private val additionalPdfSessionLock = Any()
    @Volatile
    private var additionalPdfSession: ComicArchive.ImageReaderSession? = null
    private val decodeSessionForWorker: ThreadLocal<ComicArchive.ImageReaderSession> =
        ThreadLocal.withInitial<ComicArchive.ImageReaderSession> {
            if (!hasIndependentPdfSessions || nextPdfWorkerSession.getAndIncrement() == 0) {
                session
            } else {
                additionalPdfDecodeSession()
            }
        }
    private var decodeExecutor = ThreadPoolExecutor(
        READER_DECODE_THREAD_COUNT,
        if (hasIndependentPdfSessions) PDF_FAST_SCROLL_DECODE_THREAD_COUNT else READER_DECODE_THREAD_COUNT,
        0L,
        TimeUnit.MILLISECONDS,
        PriorityBlockingQueue<Runnable>()
    )
    private val taskSequence = AtomicLong(0L)
    private val preloadGeneration = AtomicInteger(0)
    private val loadingPreviewPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val loadingFullPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val loadingTiles = Collections.synchronizedSet(mutableSetOf<TileKey>())
    private val failedPreviewPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val visiblePdfPreviewUpgradeRequests = Collections.synchronizedSet(mutableSetOf<Int>())
    private val pendingPdfIdlePreviewUpgradeRequests =
        Collections.synchronizedMap(mutableMapOf<Int, Pair<Int, Int>>())
    private val failedFullPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val loadingZoomFullPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val failedZoomFullPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val highQualityFullPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val zoomQualityRequestedPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val failedTileKeys = Collections.synchronizedSet(mutableSetOf<TileKey>())
    private val pdfPreviewRetryUsedPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val pdfFullFailureRetryUsedPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val fullDecodeRetriedPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val tiledPages = Collections.synchronizedSet(mutableSetOf<Int>())
    private val boundPositions = Collections.synchronizedSet(mutableSetOf<Int>())
    private val pendingRefreshPositions = Collections.synchronizedSet(mutableSetOf<Int>())
    private val pendingPdfIdleFullDecodeCallbacks = mutableMapOf<Int, Runnable>()
    private val pageBounds = Collections.synchronizedMap(mutableMapOf<Int, ComicArchive.ImageBounds>())
    @Volatile
    private var pdfFastScrollMode = false
    @Volatile
    private var pdfPreviewUpgradeAllowed = true
    @Volatile
    private var pdfIdlePreviewPreloadMode = false
    private val positionMapper = ReaderPagePositionMapper(
        sourceItemCount = entries.size,
        doublePageReading = doublePageReading,
        coverSinglePage = coverSinglePage,
        spreadAnchorSourcePosition = spreadAnchorSourcePosition
    )
    private val cacheLock = Any()
    private val previewBitmapDecodeWidths = Collections.synchronizedMap(mutableMapOf<Int, Int>())
    private val fullBitmapDecodeWidths = Collections.synchronizedMap(mutableMapOf<Int, Int>())
    private val previewBitmapCache = object : LruCache<Int, Bitmap>(previewBitmapCacheSizeKb(isPdfSource)) {
        override fun sizeOf(key: Int, value: Bitmap): Int {
            return (value.byteCount / 1024).coerceAtLeast(1)
        }

        override fun entryRemoved(evicted: Boolean, key: Int, oldValue: Bitmap, newValue: Bitmap?) {
            previewBitmapDecodeWidths.remove(key)
            if (isPdfSource && newValue == null) pdfDiagnostics?.note("preview_removed",
                "page=${key + 1} reason=${if (evicted) "lru" else "explicit"} bytes=${oldValue.byteCount}")
        }
    }
    private val fullBitmapCache = object : LruCache<Int, Bitmap>(
        fullBitmapCacheSizeKb(isPdfSource, doublePageReading)
    ) {
        override fun sizeOf(key: Int, value: Bitmap): Int {
            return (value.byteCount / 1024).coerceAtLeast(1)
        }
    }
    private val tileBitmapCache = object : LruCache<TileKey, Bitmap>(tileBitmapCacheSizeKb(isPdfSource)) {
        override fun sizeOf(key: TileKey, value: Bitmap): Int {
            return (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    @Volatile
    private var closed = false

    @Volatile
    private var pdfLowMemoryMode = false

    @Volatile
    private var preloadWindowStart = 0

    @Volatile
    private var preloadWindowEnd = -1

    @Volatile
    private var visibleWindowStart = 0

    @Volatile
    private var visibleWindowEnd = -1

    @Volatile
    private var protectedWindowStart = 0

    @Volatile
    private var protectedWindowEnd = -1

    @Volatile
    private var refreshScheduled = false

    private val flushRefreshRunnable = Runnable {
        flushPendingRefreshes()
    }

    private val pdfDiagnosticFlushRunnable = object : Runnable {
        override fun run() {
            if (!closed) {
                persistPdfDiagnostics()
                mainHandler.postDelayed(this, 2_000L)
            }
        }
    }

    private fun persistPdfDiagnostics() {
        pdfDiagnostics?.let {
            it.note("pipeline", "pending=${decodeExecutor.queue.size} workers=${decodeExecutor.activeCount} " +
                "loadingPreview=${loadingPreviewPages.size} loadingFull=${loadingFullPages.size} lowMemory=$pdfLowMemoryMode")
            runCatching { PdfReaderDiagnostics.persist(context, it) }
        }
    }

    init {
        setHasStableIds(true)
        if (isPdfSource) {
            persistPdfDiagnostics()
        }
    }

    private val adapterItemCount = positionMapper.adapterItemCount

    override fun getItemCount(): Int = adapterItemCount

    override fun readerItemCount(): Int = entries.size

    override fun getItemId(position: Int): Long = position.toLong()

    private fun initialContainerLayoutParams(): RecyclerView.LayoutParams {
        return if (isHorizontalReading()) {
            RecyclerView.LayoutParams(
                baseDisplayWidth,
                baseDisplayHeight
            )
        } else {
            RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                MIN_READER_PAGE_HEIGHT
            )
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
        val container = ReaderPageZoomLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            clipChildren = true
            isClickable = true
            layoutParams = initialContainerLayoutParams()
        }
        var holderForDraw: PageViewHolder? = null
        val imageView = object : AppCompatImageView(context) {
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val holder = holderForDraw ?: return
                if (holder.pdfDiagnosticDrawId != 0L && drawable != null &&
                    holder.pdfDiagnosticDrawPosition == holder.boundPosition
                ) {
                    pdfDiagnostics?.drawn(holder.pdfDiagnosticDrawId)
                    holder.pdfDiagnosticDrawId = 0L
                }
            }
        }.apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_XY
            adjustViewBounds = false
            contentDescription = context.getString(R.string.reader_image)
        }
        val tileContainer = FrameLayout(context).apply {
            visibility = View.GONE
            clipChildren = true
        }
        val statusText = TextView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                if (isHorizontalReading()) Gravity.CENTER else Gravity.TOP
            )
            setText(R.string.reader_page_load_failed)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            val padding = (12 * resources.displayMetrics.density).roundToInt()
            setPadding(padding, padding, padding, padding)
            textSize = 14f
            visibility = View.GONE
        }
        container.addView(imageView)
        container.addView(tileContainer)
        container.addView(statusText)
        return PageViewHolder(container, imageView, tileContainer, statusText).also { holder ->
            holderForDraw = holder
            holder.container.onTap = onPageTap
            holder.container.onZoomThresholdChanged = { isActive ->
                if (isActive) {
                    requestZoomQuality(holder)
                } else {
                    cancelZoomQuality(holder)
                }
            }
            holder.container.onTransformChanged = {
                scheduleVisibleTileRefresh(holder)
            }
        }
    }

    override fun onBindViewHolder(holder: PageViewHolder, adapterPosition: Int) {
        if (isPdfSource) pdfPreviewUpgradeAllowed = recyclerView.scrollState == RecyclerView.SCROLL_STATE_IDLE
        val previousPosition = holder.boundPosition
        if (previousPosition != RecyclerView.NO_POSITION) {
            boundPositions.remove(previousPosition)
        }
        val sourcePosition = positionMapper.sourcePositionForAdapterPosition(adapterPosition)
        if (holder.pdfPlaceholderPosition != sourcePosition) {
            finishPdfPlaceholder(holder, outcome = "abandoned", source = "rebound")
        }
        holder.boundPosition = sourcePosition ?: RecyclerView.NO_POSITION
        if (previousPosition != holder.boundPosition) {
            abandonPdfDraw(holder, "rebound")
            if (previousPosition != RecyclerView.NO_POSITION) {
                zoomQualityRequestedPages.remove(previousPosition)
                cancelPendingPdfIdleFullDecode(previousPosition)
                cancelQueuedPreloadForPosition(previousPosition, DecodeTaskKind.PREVIEW)
                cancelQueuedPreloadForPosition(previousPosition, DecodeTaskKind.ZOOM_FULL)
            }
            holder.container.resetZoom()
        }
        holder.container.onZoomThresholdChanged = { isActive ->
            if (isActive) {
                requestZoomQuality(holder)
            } else {
                cancelZoomQuality(holder)
            }
        }
        holder.container.onTransformChanged = {
            scheduleVisibleTileRefresh(holder)
        }
        if (sourcePosition == null || sourcePosition !in entries.indices) {
            bindBlankPage(holder)
            return
        }
        boundPositions.add(sourcePosition)
        bindBestAvailable(holder, sourcePosition, adapterPosition)
        if (previewBitmap(sourcePosition) != null || fullBitmap(sourcePosition) != null) {
            mainHandler.post {
                if (!closed && holder.boundPosition == sourcePosition) onPageDecoded(sourcePosition)
            }
        }
        ensureVisiblePage(sourcePosition)
    }

    override fun onViewAttachedToWindow(holder: PageViewHolder) {
        super.onViewAttachedToWindow(holder)
        val position = holder.boundPosition
        if (!isPdfSource || closed || position !in entries.indices) return
        val refresh = Runnable {
            if (closed || holder.boundPosition != position || holder.itemView.parent !== recyclerView) return@Runnable
            if (recyclerView.isComputingLayout) {
                requestItemRefresh(position, immediate = true)
            } else if (previewBitmap(position) != null || fullBitmap(position) != null) {
                val adapterPosition = positionMapper.adapterPositionForSourcePosition(position)
                if (adapterPosition >= 0) {
                    pdfDiagnostics?.note("attach_cache_bind", "page=${position + 1}")
                    bindBestAvailable(holder, position, adapterPosition)
                }
            }
        }
        // 挂载可能发生在RecyclerView布局中，等布局退出后再更新图片与页面尺寸。
        if (recyclerView.isComputingLayout) mainHandler.post(refresh) else refresh.run()
    }

    override fun onViewRecycled(holder: PageViewHolder) {
        abandonPdfDraw(holder, "recycled")
        cancelPendingTileRefresh(holder)
        finishPdfPlaceholder(holder, outcome = "abandoned", source = "recycled")
        if (holder.boundPosition != RecyclerView.NO_POSITION) {
            boundPositions.remove(holder.boundPosition)
            zoomQualityRequestedPages.remove(holder.boundPosition)
            cancelPendingPdfIdleFullDecode(holder.boundPosition)
            cancelQueuedPreloadForPosition(holder.boundPosition, DecodeTaskKind.PREVIEW)
            cancelQueuedPreloadForPosition(holder.boundPosition, DecodeTaskKind.ZOOM_FULL)
        }
        holder.boundPosition = RecyclerView.NO_POSITION
        holder.container.onZoomThresholdChanged = null
        holder.container.onTransformChanged = null
        holder.container.resetZoom()
        holder.imageView.setImageDrawable(null)
        holder.tileContainer.removeAllViews()
        holder.statusText.visibility = View.GONE
        super.onViewRecycled(holder)
    }

    override fun preloadAround(
        firstVisiblePosition: Int,
        visibleItemCount: Int,
        scrollDirection: Int,
        isFastScroll: Boolean,
        isIdle: Boolean,
        isDiscreteJump: Boolean
    ) {
        if (entries.isEmpty() || closed) {
            return
        }
        pdfFastScrollMode = isPdfSource && isFastScroll && !isIdle && !isDiscreteJump
        pdfPreviewUpgradeAllowed = isIdle || isDiscreteJump
        pdfIdlePreviewPreloadMode = isPdfSource && isIdle && !isDiscreteJump
        val desiredDecodeThreadCount = pdfDecodeThreadCountForScroll(
            isPdfSource = isPdfSource,
            isFastScroll = pdfFastScrollMode,
            hasIndependentSessions = hasIndependentPdfSessions
        ).coerceAtMost(decodeExecutor.maximumPoolSize)
        if (decodeExecutor.corePoolSize != desiredDecodeThreadCount) {
            decodeExecutor.corePoolSize = desiredDecodeThreadCount
        }
        if (isPdfSource && (!isIdle || isDiscreteJump)) {
            cancelPendingPdfIdleFullDecodes()
        }

        val firstVisibleAdapterPosition = positionMapper
            .spreadStartAdapterPosition(firstVisiblePosition)
        val visiblePositions = positionMapper.sourcePositionsInAdapterRange(
            firstAdapterPosition = firstVisibleAdapterPosition,
            visibleItemCount = visibleItemCount.coerceAtLeast(1)
        )
        if (visiblePositions.isEmpty()) {
            return
        }
        val firstVisible = visiblePositions.first()
        val lastVisible = visiblePositions.last()
        val generation = preloadGeneration.incrementAndGet()
        val window = PreloadWindow.from(
            firstVisible = firstVisible,
            lastVisible = lastVisible,
            lastIndex = entries.lastIndex,
            scrollDirection = scrollDirection,
            isFastScroll = isFastScroll,
            isIdle = isIdle,
            isPdfSource = isPdfSource
        )

        visibleWindowStart = firstVisible
        visibleWindowEnd = lastVisible
        pdfDiagnostics?.note("viewport", "first=${firstVisible + 1} last=${lastVisible + 1} " +
            "direction=$scrollDirection fast=$isFastScroll idle=$isIdle jump=$isDiscreteJump")
        protectedWindowStart = window.protectedStart
        protectedWindowEnd = window.protectedEnd
        preloadWindowStart = window.previewStart
        preloadWindowEnd = window.previewEnd

        cancelStaleZoomQualityRequests()
        cancelStalePreloadTasks(generation)
        trimDistantCaches()

        // 预取 holder 进入视口时 RecyclerView 不一定再次 onBind；每次视口变化都补齐首图请求。
        if (isPdfSource) {
            (firstVisible..lastVisible).forEach { position ->
                ensurePreview(
                    position,
                    visiblePreviewPriorityForReader(
                        isPdfSource = true,
                        previewPriority = PRIORITY_VISIBLE_PREVIEW + 1,
                        fullPriority = PRIORITY_VISIBLE
                    ),
                    generation = 0,
                    isPreload = false
                )
            }
        }

        if (!shouldSkipPdfPreloadAfterMemoryTrim(
                isPdfSource = isPdfSource,
                lowMemoryMode = pdfLowMemoryMode,
                isPreload = true
            )
        ) {
            val adjacentPdfPreviewCount = if (isPdfSource && isIdle && !isDiscreteJump) {
                if (doublePageReading) 2 else 1
            } else {
                0
            }
            val indexedPreviewPositions = window.previewPositions.withIndex()
            val previewPositionsInDecodeOrder = if (adjacentPdfPreviewCount > 0) {
                indexedPreviewPositions.drop(adjacentPdfPreviewCount) +
                    indexedPreviewPositions.take(adjacentPdfPreviewCount)
            } else {
                indexedPreviewPositions
            }
            previewPositionsInDecodeOrder.forEach { (index, position) ->
                val isAheadOfViewport = if (scrollDirection >= 0) {
                    position > lastVisible
                } else {
                    position < firstVisible
                }
                val priority = if (isPdfSource && isFastScroll && isAheadOfViewport) {
                    fastPdfPreviewPreloadPriorityForReader(
                        distanceFromViewport = index,
                        visiblePriority = PRIORITY_VISIBLE_PREVIEW,
                        backgroundPriority = PRIORITY_PRELOAD_PREVIEW
                    )
                } else {
                    PRIORITY_PRELOAD_PREVIEW
                }
                if (isPdfSource) {
                    updateQueuedPdfPreviewPriority(position, priority)
                }
                ensurePreview(
                    position,
                    priority,
                    generation,
                    isPreload = true,
                    targetWidthOverride = if (index < adjacentPdfPreviewCount) {
                        previewDecodeWidth(isPreload = false)
                    } else {
                        null
                    }
                )
            }
        }

        if (isPdfSource && isIdle && !isDiscreteJump) {
            (firstVisible..lastVisible).forEach(::schedulePdfIdleFullDecode)
        } else if (isPdfSource && shouldScheduleImmediateFullDecodeForReader(
                isPdfSource = true,
                isDiscreteJump = isDiscreteJump
            )
        ) {
            (firstVisible..lastVisible).forEach { position ->
                ensureFullOrTiledPage(
                    position,
                    PRIORITY_VISIBLE,
                    generation = 0,
                    isPreload = false
                )
            }
        }

        if (shouldPreloadFullPages(isFastScroll, isIdle)) {
            window.fullPositions.forEach { position ->
                ensureFullOrTiledPage(position, PRIORITY_PRELOAD, generation, isPreload = true)
            }
        }

        if (isPdfSource) {
            mainHandler.post {
                if (!closed) {
                    ensureVisibleTilesForBoundPages()
                }
            }
        }
    }

    override fun applyDebugZoomToVisiblePages(
        recyclerView: RecyclerView,
        scale: Float,
        panX: Float,
        panY: Float
    ) {
        for (index in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(index))
                as? PageViewHolder
                ?: continue
            holder.container.setZoomForDebug(scale, panX, panY)
        }
    }

    override fun trimMemory(level: Int) {
        pdfDiagnostics?.note("memory_trim", "level=$level")
        if (isPdfSource && level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            mainHandler.removeCallbacks(pdfDiagnosticFlushRunnable)
            // 界面隐藏不代表内存不足；保留已显示页面，避免返回时重新出现占位。
            cancelPendingPdfIdleFullDecodes()
            cancelQueuedPreloadTasks()
            trimDistantCaches()
            persistPdfDiagnostics()
            return
        }
        if (isPdfSource && level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            pdfLowMemoryMode = true
            cancelQueuedPreloadTasks()
            clearNonProtectedCachesAfterOom()
            if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
                synchronized(cacheLock) {
                    fullBitmapCache.evictAll()
                    clearFullBitmapMetadata()
                }
            }
            clearVisibleBitmapReferences(
                clearFullBitmaps = level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
            )
            notifyDataSetChangedSafely()
            return
        }

        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            synchronized(cacheLock) {
                previewBitmapCache.evictAll()
                tileBitmapCache.evictAll()
            }
            clearVisibleBitmapReferences(clearFullBitmaps = false)
            notifyDataSetChangedSafely()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            synchronized(cacheLock) {
                fullBitmapCache.evictAll()
                clearFullBitmapMetadata()
            }
            clearVisibleBitmapReferences(clearFullBitmaps = true)
            notifyDataSetChangedSafely()
        }
    }

    override fun onReaderResumed() {
        pdfLowMemoryMode = false
        pdfDiagnostics?.note("resumed", "lowMemory=false")
        if (isPdfSource && !closed) {
            mainHandler.removeCallbacks(pdfDiagnosticFlushRunnable)
            mainHandler.postDelayed(pdfDiagnosticFlushRunnable, 2_000L)
        }
    }

    override fun onReaderPaused() {
        pdfDiagnostics?.note("paused", "")
        mainHandler.removeCallbacks(pdfDiagnosticFlushRunnable)
        persistPdfDiagnostics()
    }

    override fun flushPendingRefreshesIfIdle() {
        mainHandler.post {
            flushPendingRefreshes()
        }
    }

    // 测试接口：仅供单元测试读取预览加载状态、触发预览请求与读取预览缓存，不参与运行时逻辑。
    internal val loadingPreviewPagesForTest: Set<Int>
        get() = loadingPreviewPages

    internal val loadingFullPagesForTest: Set<Int>
        get() = loadingFullPages

    internal val failedPreviewPagesForTest: Set<Int>
        get() = failedPreviewPages

    internal fun requestPreviewForTest(position: Int) {
        ensurePreview(position, 100, 0, false)
    }

    internal fun cachedPreviewForTest(position: Int): Bitmap? = previewBitmap(position)
    internal fun hasCachedPreviewForTest(position: Int): Boolean = synchronized(cacheLock) {
        previewBitmapDecodeWidths.containsKey(position)
    }

    internal fun shouldUseTiledPageForTest(bounds: ComicArchive.ImageBounds): Boolean =
        shouldUseTiledPage(bounds)

    internal fun ensureFullOrTiledPageForTest(position: Int, priority: Int, generation: Int, isPreload: Boolean) {
        ensureFullOrTiledPage(position, priority, generation, isPreload)
    }

    // 测试接口：仅供单元测试注入解码执行器并直接触发预览解码，不参与运行时逻辑。
    internal var decodeExecutorForTest: ThreadPoolExecutor
        get() = decodeExecutor
        set(value) {
            decodeExecutor = value
        }

    internal fun ensurePreviewForTest(position: Int, priority: Int, generation: Int, isPreload: Boolean) {
        ensurePreview(position, priority, generation, isPreload)
    }

    override fun close() {
        if (closed) {
            return
        }
        closed = true
        mainHandler.removeCallbacks(pdfDiagnosticFlushRunnable)
        mainHandler.removeCallbacks(flushRefreshRunnable)
        cancelPendingPdfIdleFullDecodes()
        pendingPdfIdlePreviewUpgradeRequests.clear()
        clearHolderCallbacks()
        clearVisibleBitmapReferences(clearFullBitmaps = true)
        decodeExecutor.shutdownNow().filterIsInstance<DecodeTask>().forEach {
            it.cancelled = true
            clearLoadingForCanceledTask(it, "reader_closed")
        }
        pdfDiagnostics?.close()
        pdfDiagnostics?.let { runCatching { PdfReaderDiagnostics.persist(context, it) } }
        synchronized(cacheLock) {
            previewBitmapCache.evictAll()
            fullBitmapCache.evictAll()
            tileBitmapCache.evictAll()
            clearFullBitmapMetadata()
        }
        loadingPreviewPages.clear()
        loadingFullPages.clear()
        loadingZoomFullPages.clear()
        loadingTiles.clear()
        failedPreviewPages.clear()
        failedFullPages.clear()
        failedZoomFullPages.clear()
        zoomQualityRequestedPages.clear()
        failedTileKeys.clear()
        pdfPreviewRetryUsedPages.clear()
        pdfFullFailureRetryUsedPages.clear()
        fullDecodeRetriedPages.clear()
        tiledPages.clear()
        boundPositions.clear()
        pendingRefreshPositions.clear()
        pageBounds.clear()
        closeSessionAfterDecoderStops()
    }

    private fun clearHolderCallbacks() {
        for (index in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(index))
                as? PageViewHolder
                ?: continue
            cancelPendingTileRefresh(holder)
            holder.container.onZoomThresholdChanged = null
            holder.container.onTransformChanged = null
        }
    }

    private fun additionalPdfDecodeSession(): ComicArchive.ImageReaderSession {
        additionalPdfSession?.let { return it }
        synchronized(additionalPdfSessionLock) {
            additionalPdfSession?.let { return it }
            PdfReaderDiagnostics.nativePhase("session_open")
            val opened = runCatching {
                ComicArchive.openReaderSession(archiveFile, context.cacheDir)
            }.onFailure {
                failureLog.warn(READER_ADAPTER_LOG_TAG, "could not open an independent PDF decode session", it)
            }.getOrNull() ?: return session
            additionalPdfSession = opened
            PdfReaderDiagnostics.nativePhase("session_ready")
            decoderSessions.add(opened)
            return opened
        }
    }

    private fun decodeSessionForCurrentThread(): ComicArchive.ImageReaderSession =
        decodeSessionForWorker.get() ?: session

    private fun clearVisibleBitmapReferences(clearFullBitmaps: Boolean) {
        for (index in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(index))
                as? PageViewHolder
                ?: continue

            cancelPendingTileRefresh(holder)
            holder.tileContainer.removeAllViews()
            val position = holder.boundPosition
            if (clearFullBitmaps ||
                position in tiledPages ||
                fullBitmap(position) == null
            ) {
                holder.imageView.setImageDrawable(null)
            }
        }
    }

    private fun closeSessionAfterDecoderStops() {
        Thread(
            CrashLogManager.readerCleanupAction(context, archiveFile) cleanup@{
                if (!awaitDecodeExecutorTermination()) {
                    return@cleanup
                }
                synchronized(cacheLock) {
                    previewBitmapCache.evictAll()
                    fullBitmapCache.evictAll()
                    tileBitmapCache.evictAll()
                    clearFullBitmapMetadata()
                }
                val sessionsToClose = synchronized(decoderSessions) { decoderSessions.toList() }
                sessionsToClose.forEach { decodeSession ->
                    runCatching { decodeSession.close() }
                        .onFailure {
                            failureLog.warn(READER_ADAPTER_LOG_TAG, "reader session close failed", it)
                        }
                }
            },
            "ComicLabReaderSessionClose"
        ).apply { isDaemon = true }.start()
    }

    private fun awaitDecodeExecutorTermination(): Boolean {
        var interrupted = false
        try {
            if (!decodeExecutor.awaitTermination(
                    READER_CLOSE_WAIT_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS
                )
            ) {
                Log.w(
                    READER_ADAPTER_LOG_TAG,
                    "reader session close timed out; waiting for active decoder tasks to finish"
                )
            }
        } catch (failure: InterruptedException) {
            interrupted = true
            failureLog.warn(
                READER_ADAPTER_LOG_TAG,
                "reader session close wait interrupted; continuing to protect the session",
                failure
            )
        }

        while (!decodeExecutor.isTerminated) {
            try {
                decodeExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
        return true
    }

    private fun bindBestAvailable(
        holder: PageViewHolder,
        sourcePosition: Int,
        adapterPosition: Int
    ) {
        val started = if (isPdfSource) SystemClock.elapsedRealtimeNanos() else 0
        try {
            bindBestAvailableContent(holder, sourcePosition, adapterPosition)
        } finally {
            pdfDiagnostics?.binding(sourcePosition, SystemClock.elapsedRealtimeNanos() - started)
        }
    }

    private fun bindBestAvailableContent(
        holder: PageViewHolder,
        sourcePosition: Int,
        adapterPosition: Int
    ) {
        holder.statusText.visibility = View.GONE
        val bounds = pageBounds[sourcePosition]
        val isTiled = sourcePosition in tiledPages && bounds != null
        if (isTiled) {
            bindTiledPage(holder, sourcePosition, bounds)
            if (holder.imageView.drawable != null) {
                finishPdfPlaceholder(holder, sourcePosition, "resolved", "tile_preview")
            }
            return
        }

        val fullBitmap = fullBitmap(sourcePosition)
        if (fullBitmap != null) {
            bindBitmap(holder, adapterPosition, fullBitmap)
            finishPdfPlaceholder(holder, sourcePosition, "resolved", "full")
            return
        }

        val previewBitmap = previewBitmap(sourcePosition)
        if (previewBitmap != null) {
            bindBitmap(holder, adapterPosition, previewBitmap)
            finishPdfPlaceholder(holder, sourcePosition, "resolved", "preview")
            return
        }

        if (pageDecodeFailed(sourcePosition)) {
            finishPdfPlaceholder(holder, sourcePosition, "abandoned", "decode_failed")
            holder.statusText.visibility = View.VISIBLE
        } else {
            startPdfPlaceholder(holder, sourcePosition)
        }
        bindPlaceholder(holder, adapterPosition, bounds)
    }

    private fun startPdfPlaceholder(holder: PageViewHolder, position: Int) {
        if (!isPdfSource) {
            return
        }
        if (holder.pdfPlaceholderPosition == position && holder.pdfPlaceholderStartedAtNanos > 0L) {
            return
        }

        finishPdfPlaceholder(holder, outcome = "abandoned", source = "rebound")
        abandonPdfDraw(holder, "bitmap_cleared")
        holder.pdfPlaceholderPosition = position
        holder.pdfDiagnosticPlaceholderId = pdfDiagnostics?.placeholderStarted(position) ?: 0
        holder.pdfPlaceholderStartedAtNanos = SystemClock.elapsedRealtimeNanos()
        Log.i(
            PDF_TIMING_LOG_TAG,
            "event=page_placeholder page=${position + 1} position=$position"
        )
    }

    private fun finishPdfPlaceholder(
        holder: PageViewHolder,
        expectedPosition: Int = holder.pdfPlaceholderPosition,
        outcome: String,
        source: String
    ) {
        val position = holder.pdfPlaceholderPosition
        val startedAtNanos = holder.pdfPlaceholderStartedAtNanos
        if (!isPdfSource || position != expectedPosition || position !in entries.indices ||
            startedAtNanos <= 0L
        ) {
            return
        }

        val elapsedMillis = (SystemClock.elapsedRealtimeNanos() - startedAtNanos) / 1_000_000.0
        if (outcome == "resolved") {
            pdfDiagnostics?.placeholderBound(holder.pdfDiagnosticPlaceholderId, source)
            holder.pdfDiagnosticDrawId = holder.pdfDiagnosticPlaceholderId
            holder.pdfDiagnosticDrawPosition = position
        } else pdfDiagnostics?.abandoned(holder.pdfDiagnosticPlaceholderId, source)
        holder.pdfDiagnosticPlaceholderId = 0
        val event = if (outcome == "resolved") "page_placeholder_resolved" else "page_placeholder_abandoned"
        Log.i(
            PDF_TIMING_LOG_TAG,
            "event=$event page=${position + 1} position=$position source=$source placeholderMs=" +
                String.format(java.util.Locale.ROOT, "%.1f", elapsedMillis)
        )
        holder.pdfPlaceholderPosition = RecyclerView.NO_POSITION
        holder.pdfPlaceholderStartedAtNanos = 0L
    }

    private fun abandonPdfDraw(holder: PageViewHolder, reason: String) {
        if (holder.pdfDiagnosticDrawId != 0L) pdfDiagnostics?.abandoned(holder.pdfDiagnosticDrawId, reason)
        holder.pdfDiagnosticDrawId = 0
    }

    private fun bindBlankPage(holder: PageViewHolder) {
        finishPdfPlaceholder(holder, outcome = "abandoned", source = "blank_slot")
        holder.statusText.visibility = View.GONE
        holder.tileContainer.visibility = View.GONE
        holder.tileContainer.removeAllViews()
        holder.imageView.visibility = View.VISIBLE
        holder.imageView.setImageDrawable(null)
        holder.imageView.setBackgroundColor(Color.BLACK)
        setContainerSize(holder.container, baseDisplayWidth, baseDisplayHeight)
        setFrameChildSize(
            holder.imageView,
            baseDisplayWidth,
            baseDisplayHeight,
            Gravity.CENTER
        )
        holder.container.refreshContentLayout()
    }

    private fun bindPlaceholder(
        holder: PageViewHolder,
        position: Int,
        bounds: ComicArchive.ImageBounds?
    ) {
        holder.tileContainer.visibility = View.GONE
        holder.tileContainer.removeAllViews()
        holder.imageView.visibility = View.VISIBLE
        holder.imageView.setImageDrawable(null)
        holder.imageView.setBackgroundColor(PLACEHOLDER_COLOR)

        if (isHorizontalReading()) {
            setContainerSize(holder.container, baseDisplayWidth, baseDisplayHeight)
            val imageWidth = baseDisplayWidth
            val imageHeight = if (bounds != null) {
                val size = calculateFitInsideSize(
                    bounds.width,
                    bounds.height,
                    baseDisplayWidth,
                    baseDisplayHeight
                )
                size.height
            } else {
                baseDisplayHeight
            }
            val centeredWidth = if (bounds != null) {
                calculateFitInsideSize(
                    bounds.width,
                    bounds.height,
                    baseDisplayWidth,
                    baseDisplayHeight
                ).width
            } else {
                imageWidth
            }
            setFrameChildSize(
                holder.imageView,
                centeredWidth,
                imageHeight,
                readerPageContentGravity(readingDirection, position, doublePageReading)
            )
            holder.container.refreshContentLayout()
            return
        }

        val imageWidth = zoomedDisplayWidth()
        val imageHeight = if (bounds != null) {
            calculateDisplayHeight(
                bounds.width,
                bounds.height,
                imageWidth,
                MIN_READER_PAGE_HEIGHT
            )
        } else {
            (imageWidth * ESTIMATED_READER_PAGE_HEIGHT_RATIO)
                .roundToInt()
                .coerceAtLeast(MIN_READER_PAGE_HEIGHT)
        }
        setContainerHeight(holder.container, imageHeight)
        setFrameChildSize(holder.imageView, imageWidth, imageHeight)
        holder.container.refreshContentLayout()
    }

    private fun bindBitmap(holder: PageViewHolder, position: Int, bitmap: Bitmap) {
        holder.tileContainer.visibility = View.GONE
        holder.tileContainer.removeAllViews()
        holder.imageView.visibility = View.VISIBLE
        holder.imageView.setBackgroundColor(Color.BLACK)

        if (isHorizontalReading()) {
            val imageSize = calculateFitInsideSize(
                bitmap.width,
                bitmap.height,
                baseDisplayWidth,
                baseDisplayHeight
            )
            setContainerSize(holder.container, baseDisplayWidth, baseDisplayHeight)
            setFrameChildSize(
                holder.imageView,
                imageSize.width,
                imageSize.height,
                readerPageContentGravity(readingDirection, position, doublePageReading)
            )
            holder.imageView.setImageBitmap(bitmap)
            holder.container.refreshContentLayout()
            return
        }

        val imageWidth = zoomedDisplayWidth()
        val imageHeight = calculateDisplayHeight(
            bitmap.width,
            bitmap.height,
            imageWidth,
            MIN_READER_PAGE_HEIGHT
        )
        setContainerHeight(holder.container, imageHeight)
        setFrameChildSize(holder.imageView, imageWidth, imageHeight)
        holder.imageView.setImageBitmap(bitmap)
        holder.container.refreshContentLayout()
    }

    private fun bindTiledPage(
        holder: PageViewHolder,
        sourcePosition: Int,
        bounds: ComicArchive.ImageBounds
    ) {
        val imageWidth = zoomedDisplayWidth()
        val imageHeight = calculateDisplayHeight(
            bounds.width,
            bounds.height,
            imageWidth,
            MIN_READER_PAGE_HEIGHT
        )
        setContainerHeight(holder.container, imageHeight)
        setFrameChildSize(holder.imageView, imageWidth, imageHeight)
        setFrameChildSize(holder.tileContainer, imageWidth, imageHeight)
        holder.imageView.visibility = View.VISIBLE
        holder.tileContainer.visibility = View.VISIBLE
        holder.imageView.setBackgroundColor(Color.BLACK)
        holder.imageView.setImageBitmap(previewBitmap(sourcePosition))

        val tileDecodeWidth = tileDecodeWidth(imageWidth, bounds.width)
        val tiles = buildPageTiles(
            sourceWidth = bounds.width,
            sourceHeight = bounds.height,
            imageWidth = imageWidth,
            tileDecodeWidth = tileDecodeWidth,
            isPdfSource = isPdfSource
        )
        holder.tileContainer.removeAllViews()
        holder.container.refreshContentLayout()
        mainHandler.post {
            if (!closed && holder.boundPosition == sourcePosition) {
                ensureVisibleTiles(holder, sourcePosition, bounds, imageWidth, tileDecodeWidth, tiles)
            }
        }
    }

    private fun ensureVisibleTilesForHolder(holder: PageViewHolder) {
        val position = holder.boundPosition
        if (position !in tiledPages) {
            return
        }

        val bounds = pageBounds[position] ?: return
        val imageWidth = zoomedDisplayWidth()
        val tileDecodeWidth = tileDecodeWidth(imageWidth, bounds.width)
        val tiles = buildPageTiles(
            sourceWidth = bounds.width,
            sourceHeight = bounds.height,
            imageWidth = imageWidth,
            tileDecodeWidth = tileDecodeWidth,
            isPdfSource = isPdfSource
        )
        ensureVisibleTiles(holder, position, bounds, imageWidth, tileDecodeWidth, tiles)
    }

    private fun scheduleVisibleTileRefresh(holder: PageViewHolder) {
        if (closed || holder.boundPosition !in tiledPages || holder.tileRefreshRunnable != null) {
            return
        }

        val runnable = Runnable {
            holder.tileRefreshRunnable = null
            if (!closed) {
                ensureVisibleTilesForHolder(holder)
            }
        }
        holder.tileRefreshRunnable = runnable
        mainHandler.post(runnable)
    }

    private fun cancelPendingTileRefresh(holder: PageViewHolder) {
        holder.tileRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        holder.tileRefreshRunnable = null
    }

    private fun ensureVisibleTilesForBoundPages() {
        for (index in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(index))
                as? PageViewHolder
                ?: continue
            ensureVisibleTilesForHolder(holder)
        }
    }

    private fun ensureVisibleTiles(
        holder: PageViewHolder,
        position: Int,
        bounds: ComicArchive.ImageBounds,
        imageWidth: Int,
        tileDecodeWidth: Int,
        tiles: List<PageTile>
    ) {
        if (closed || holder.boundPosition != position) {
            return
        }

        val imageHeight = calculateDisplayHeight(
            bounds.width,
            bounds.height,
            imageWidth,
            MIN_READER_PAGE_HEIGHT
        )
        val containerTop = holder.container.top
        val pageViewportTop = (-containerTop).coerceIn(0, imageHeight).toFloat()
        val pageViewportBottom = (recyclerView.height - containerTop)
            .coerceIn(0, imageHeight)
            .toFloat()
        val transformedViewport = holder.container.contentViewportForContainerRect(
            left = 0f,
            top = pageViewportTop,
            right = holder.container.width.toFloat().coerceAtLeast(imageWidth.toFloat()),
            bottom = pageViewportBottom
        ) ?: return
        val viewportTop = transformedViewport.top.coerceIn(0f, imageHeight.toFloat())
        val viewportBottom = transformedViewport.bottom.coerceIn(0f, imageHeight.toFloat())
        if (viewportBottom <= viewportTop) {
            holder.tileContainer.removeAllViews()
            return
        }

        val visibleKeys = mutableSetOf<TileKey>()
        tiles.forEach { tile ->
            val tileTop = sourceToDisplayY(tile.sourceRect.top, bounds.height, imageHeight)
            val tileBottom = sourceToDisplayY(tile.sourceRect.bottom, bounds.height, imageHeight)
                .coerceAtLeast(tileTop + 1)
            if (!isReaderTileVisible(tileTop, tileBottom, viewportTop, viewportBottom)) {
                return@forEach
            }

            val key = TileKey(position, tile.index, imageWidth, tileDecodeWidth)
            visibleKeys.add(key)
            val tileView = (0 until holder.tileContainer.childCount)
                .asSequence()
                .mapNotNull { childIndex -> holder.tileContainer.getChildAt(childIndex) as? ImageView }
                .firstOrNull { it.tag == key }
                ?: ImageView(context).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                    scaleType = ImageView.ScaleType.FIT_XY
                    adjustViewBounds = false
                    tag = key
                    setTileChildSize(this, bounds, tile.sourceRect, imageWidth, imageHeight)
                    holder.tileContainer.addView(this)
                }
            val cachedTile = tileBitmap(key)
            if (cachedTile != null) {
                tileView.setImageBitmap(cachedTile)
            } else {
                ensureTile(position, tile, tileDecodeWidth, tileView, holder)
            }
        }

        for (childIndex in holder.tileContainer.childCount - 1 downTo 0) {
            val tileView = holder.tileContainer.getChildAt(childIndex)
            if (tileView.tag !in visibleKeys) {
                holder.tileContainer.removeViewAt(childIndex)
            }
        }
    }

    private fun ensureVisiblePage(position: Int) {
        if (isPdfSource) {
            ensurePreview(
                position,
                visiblePreviewPriorityForReader(
                    isPdfSource = true,
                    previewPriority = PRIORITY_VISIBLE_PREVIEW,
                    fullPriority = PRIORITY_VISIBLE
                ),
                generation = 0,
                isPreload = false
            )
            if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                schedulePdfIdleFullDecode(position)
            }
            return
        }

        ensurePreview(position, PRIORITY_VISIBLE_PREVIEW, generation = 0, isPreload = false)
        ensureFullOrTiledPage(position, PRIORITY_VISIBLE, generation = 0, isPreload = false)
    }

    private fun requestZoomQuality(holder: PageViewHolder) {
        if (closed || !isPdfSource || !isHorizontalReading() ||
            !holder.itemView.isAttachedToWindow
        ) {
            return
        }

        val position = holder.boundPosition
        if (position !in entries.indices) {
            return
        }

        zoomQualityRequestedPages.add(position)
        ensureZoomQualityPage(position)
    }

    private fun cancelZoomQuality(holder: PageViewHolder) {
        val position = holder.boundPosition
        if (position !in entries.indices) {
            return
        }

        zoomQualityRequestedPages.remove(position)
        cancelQueuedPreloadForPosition(position, DecodeTaskKind.ZOOM_FULL)
    }

    private fun ensurePreview(
        position: Int,
        priority: Int,
        generation: Int,
        isPreload: Boolean,
        targetWidthOverride: Int? = null
    ) {
        if (!isPreload) {
            cancelQueuedPreloadForPosition(position, DecodeTaskKind.PREVIEW)
        }

        if (position !in entries.indices || closed) {
            return
        }
        val requestedTargetWidth =
            (targetWidthOverride ?: previewDecodeWidth(isPreload)).coerceAtLeast(1)
        val stageVisiblePdfPreview = isPdfSource && !isPreload &&
            position !in failedPreviewPages &&
            position in boundPositions &&
            previewBitmap(position) == null &&
            requestedTargetWidth > PDF_VISIBLE_PREVIEW_FIRST_STAGE_WIDTH
        if (isPdfSource && fullBitmap(position) != null) {
            return
        }
        // 已有首图时先保留它，移动中不反复升级大预览并挤出邻页的紧凑首图。
        if (isPdfSource && previewBitmap(position) != null &&
            (!pdfPreviewUpgradeAllowed || pdfFastScrollMode)
        ) return
        if (previewBitmap(position) != null &&
            (!isPdfSource || previewBitmapDecodeWidth(position) >= requestedTargetWidth)
        ) {
            return
        }
        if (position in failedPreviewPages) {
            if (isPreload) {
                return
            }
            if (isPdfSource && !shouldRetryPdfPageAfterFailure(
                    isPdfSource = true,
                    isPreload = isPreload,
                    retryAlreadyUsed = position in pdfPreviewRetryUsedPages
                )
            ) {
                return
            }
            failedPreviewPages.remove(position)
            if (isPdfSource) {
                pdfPreviewRetryUsedPages.add(position)
            }
        }

        val registeredLoading = loadingPreviewPages.add(position)
        if (!registeredLoading) {
            if (isPdfSource && !isPreload &&
                previewBitmapDecodeWidth(position) < requestedTargetWidth
            ) {
                visiblePdfPreviewUpgradeRequests.add(position)
            } else if (isPdfSource && isPreload && targetWidthOverride != null &&
                previewBitmapDecodeWidth(position) < requestedTargetWidth
            ) {
                pendingPdfIdlePreviewUpgradeRequests[position] = requestedTargetWidth to generation
            }
            return
        }
        if (stageVisiblePdfPreview) {
            visiblePdfPreviewUpgradeRequests.add(position)
        }
        submitTask(
            priority = if (isPdfSource && previewBitmap(position) != null) PRIORITY_VISIBLE_PREVIEW else priority,
            position = position,
            generation = generation,
            kind = DecodeTaskKind.PREVIEW,
            cancelable = isPreload
        ) {
            var previewAdmissionRejected = false
            try {
                if (isPreload && !isUsefulPreviewPreload(position, generation)) {
                    return@submitTask
                }
                if (!isPreload && !isCurrentPdfPreviewRequest(position)) return@submitTask
                if (isPdfSource && previewBitmap(position) != null &&
                    (!pdfPreviewUpgradeAllowed || pdfFastScrollMode)
                ) return@submitTask
                val requestedDecodeWidth =
                    (targetWidthOverride ?: previewDecodeWidth(isPreload)).coerceAtLeast(1)
                        .let { width -> if (isPdfSource && pdfFastScrollMode && !isPreload)
                            minOf(width, PDF_FAST_PREVIEW_DECODE_WIDTH) else width }
                var targetWidth = if (stageVisiblePdfPreview &&
                    previewBitmapDecodeWidth(position) == 0
                ) {
                    minOf(requestedDecodeWidth, PDF_VISIBLE_PREVIEW_FIRST_STAGE_WIDTH)
                } else {
                    requestedDecodeWidth
                }
                if (previewBitmapDecodeWidth(position) >= targetWidth) {
                    return@submitTask
                }
                // 缓存放不下的预加载不渲染：等同被拒收，等视口变化后再按新的优先级判断。
                if (isPdfSource && isPreload && !canAdmitPdfPreview(position, targetWidth)) {
                    previewAdmissionRejected = true
                    PdfReaderDiagnostics.nativePhase("stale", "page=${position + 1} reason=preview_wont_fit")
                    return@submitTask
                }

                var skippedStalePreview = false
                val bitmap = decodeWithRenderDiagnostics(
                    position = position,
                    kind = "PREVIEW",
                    targetWidth = targetWidth,
                    targetHeight = null
                ) {
                    runCatching {
                        val decoder = decodeSessionForCurrentThread()
                        if ((!isPreload && !isCurrentPdfPreviewRequest(position)) ||
                            (isPdfSource && previewBitmap(position) != null &&
                                (!pdfPreviewUpgradeAllowed || pdfFastScrollMode))
                        ) {
                            skippedStalePreview = true
                            PdfReaderDiagnostics.nativePhase("stale", "page=${position + 1} reason=preview_no_longer_needed")
                            null
                        } else {
                            if (isPdfSource && pdfFastScrollMode && !isPreload) {
                                targetWidth = minOf(targetWidth, PDF_FAST_PREVIEW_DECODE_WIDTH)
                            }
                            decoder.decodePreviewForWidth(entries[position], targetWidth)
                        }
                    }.onFailure {
                        handleDecodeFailure(
                            position = position,
                            kind = DecodeTaskKind.PREVIEW,
                            throwable = it,
                            targetWidth = targetWidth
                        )
                    }.getOrNull()
                }

                if (skippedStalePreview) return@submitTask
                if (bitmap == null) {
                    if ((isPdfSource || !isPreload) && failedPreviewPages.add(position)) {
                        refreshFailedPage(position)
                    }
                    return@submitTask
                }

                CrashLogManager.recordReaderRender(
                    context = context,
                    file = archiveFile,
                    position = position,
                    kind = "PREVIEW",
                    targetWidth = targetWidth,
                    targetHeight = null,
                    bitmapBytes = bitmap.byteCount
                )

                if (isPreload && !isUsefulPreviewPreload(position, generation)) {
                    bitmap.recycle()
                    return@submitTask
                }
                if (shouldSkipPdfPreloadAfterMemoryTrim(
                        isPdfSource = isPdfSource,
                        lowMemoryMode = pdfLowMemoryMode,
                        isPreload = isPreload
                    )
                ) {
                    PdfReaderDiagnostics.nativePhase("discard", "page=${position + 1} reason=memory_trim tier=preview")
                    bitmap.recycle()
                    return@submitTask
                }

                previewAdmissionRejected = !putPreviewBitmap(position, bitmap, targetWidth)
                if (!previewAdmissionRejected) {
                    requestItemRefresh(position, immediate = !isPreload)
                    mainHandler.post { if (!closed) onPageDecoded(position) }
                }
            } finally {
                if (registeredLoading) {
                    loadingPreviewPages.remove(position)
                }
                if (isPdfSource && visiblePdfPreviewUpgradeRequests.remove(position) && !previewAdmissionRejected) {
                    mainHandler.post {
                        if (!closed && position in boundPositions &&
                            previewBitmapDecodeWidth(position) < previewDecodeWidth(isPreload = false)
                        ) {
                            ensurePreview(
                                position,
                                visiblePreviewPriorityForReader(
                                    isPdfSource = true,
                                    previewPriority = PRIORITY_VISIBLE_PREVIEW + 1,
                                    fullPriority = PRIORITY_VISIBLE
                                ),
                                generation = 0,
                                isPreload = false
                            )
                        }
                    }
                }
                pendingPdfIdlePreviewUpgradeRequests.remove(position)?.takeUnless { previewAdmissionRejected }?.let { request ->
                    val (targetWidth, requestGeneration) = request
                    mainHandler.post {
                        if (!closed && !pdfFastScrollMode && pdfIdlePreviewPreloadMode &&
                            requestGeneration == preloadGeneration.get() &&
                            position in preloadWindowStart..preloadWindowEnd &&
                            previewBitmapDecodeWidth(position) < targetWidth
                        ) {
                            ensurePreview(
                                position,
                                PRIORITY_PRELOAD_PREVIEW,
                                generation = requestGeneration,
                                isPreload = true,
                                targetWidthOverride = targetWidth
                            )
                        }
                    }
                }
            }
        }
    }

    private fun ensureFullOrTiledPage(
        position: Int,
        priority: Int,
        generation: Int,
        isPreload: Boolean
    ) {
        if (!isPreload) {
            cancelPendingPdfIdleFullDecode(position)
            cancelQueuedPreloadForPosition(position, DecodeTaskKind.FULL)
        }

        if (position !in entries.indices ||
            closed ||
            position in tiledPages ||
            fullBitmap(position) != null
        ) {
            return
        }
        if (position in failedFullPages) {
            if (isPdfSource) {
                if (!shouldRetryPdfPageAfterFailure(
                        isPdfSource = true,
                        isPreload = isPreload,
                        retryAlreadyUsed = position in pdfFullFailureRetryUsedPages
                    )
                ) {
                    return
                }
                failedFullPages.remove(position)
                pdfFullFailureRetryUsedPages.add(position)
            }
            if (!isPdfSource && isPreload) {
                return
            }
            if (!isPdfSource) {
                failedFullPages.remove(position)
            }
        }

        val registeredLoading = loadingFullPages.add(position)
        if (!registeredLoading && (isPreload || isPdfSource)) {
            return
        }

        submitTask(
            priority = priority,
            position = position,
            generation = generation,
            kind = DecodeTaskKind.FULL,
            cancelable = isPreload
        ) {
            try {
                if (!isPreload && !isCurrentPdfFullRequest(position)) {
                    return@submitTask
                }
                if (isPreload && !isUsefulPreload(position, generation)) {
                    return@submitTask
                }
                if (position in tiledPages || fullBitmap(position) != null) {
                    return@submitTask
                }

                val bounds = pageBounds[position]
                    ?: runCatching { decodeSessionForCurrentThread().readBounds(entries[position]) }
                        .onFailure { handleDecodeFailure(position, DecodeTaskKind.FULL, it) }
                        .getOrNull()
                        ?.also { pageBounds[position] = it }

                if (bounds == null) {
                    markFullPageFailed(position, isPreload)
                    return@submitTask
                }

                if (isPreload && !isUsefulPreload(position, generation)) {
                    return@submitTask
                }

                val shouldUseTiles = shouldUseTiledPage(bounds)
                if (!isPreload && !isCurrentPdfFullRequest(position)) {
                    return@submitTask
                }
                if (shouldUseTiles) {
                    if (shouldSkipTiledPdfPreviewDecodeAfterMemoryTrim(
                            isPdfSource = isPdfSource,
                            lowMemoryMode = pdfLowMemoryMode,
                            isPreload = isPreload
                        )
                    ) {
                        return@submitTask
                    }

                    if (previewBitmap(position) == null) {
                        val previewWidth = previewDecodeWidth()
                        val previewBitmap = decodeWithRenderDiagnostics(
                            position = position,
                            kind = "PREVIEW",
                            targetWidth = previewWidth,
                            targetHeight = null
                        ) {
                            runCatching {
                                decodeSessionForCurrentThread()
                                    .decodePreviewForWidth(entries[position], previewWidth)
                            }.onFailure {
                                handleDecodeFailure(
                                    position = position,
                                    kind = DecodeTaskKind.PREVIEW,
                                    throwable = it,
                                    targetWidth = previewWidth
                                )
                            }.getOrNull()
                        }
                        if (previewBitmap != null) {
                            if (shouldSkipTiledPdfPreviewDecodeAfterMemoryTrim(
                                    isPdfSource = isPdfSource,
                                    lowMemoryMode = pdfLowMemoryMode,
                                    isPreload = isPreload
                                )
                            ) {
                                previewBitmap.recycle()
                                return@submitTask
                            }
                            putPreviewBitmap(position, previewBitmap, previewWidth)
                        }
                    }
                    if (previewBitmap(position) != null) {
                        if (isPreload && !isUsefulPreload(position, generation)) {
                            return@submitTask
                        }
                        tiledPages.add(position)
                        notifyPageReady(position, immediate = !isPreload)
                        return@submitTask
                    }

                    // 背景预加载不因预览失败而解码整张大图，等页面真正可见时再重试。
                    if (isPreload) {
                        return@submitTask
                    }
                }

                // 分块预览失败时退回整页低分辨率解码，避免页面没有任何可显示内容。
                val targetWidth = if (shouldUseTiles) {
                    previewDecodeWidth()
                } else {
                    fullPageDecodeWidth(bounds)
                }
                val targetHeight = fullPageDecodeHeight(bounds)
                var bitmap = decodeFullPage(
                    position = position,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight,
                    fitWithinBounds = shouldUseTiles
                )

                if (bitmap == null && isPdfSource && isCurrentPdfFullRequest(position) && shouldRetryFullPageAfterFailure(
                        isPreload = isPreload,
                        alreadyRetried = position in fullDecodeRetriedPages
                    )
                ) {
                    fullDecodeRetriedPages.add(position)
                    val retryWidth = reducedDecodeDimensionForRetry(
                        currentDimension = targetWidth,
                        minimumDimension = previewDecodeWidth()
                    )
                    val retryHeight = reducedDecodeDimensionForRetry(
                        currentDimension = targetHeight,
                        minimumDimension = baseDisplayHeight
                    )
                    bitmap = decodeFullPage(
                        position = position,
                        targetWidth = retryWidth,
                        targetHeight = retryHeight,
                        fitWithinBounds = shouldUseTiles
                    )
                }

                if (bitmap == null) {
                    markFullPageFailed(position, isPreload)
                    return@submitTask
                }

                if (isPreload && !isUsefulPreload(position, generation)) {
                    bitmap.recycle()
                    return@submitTask
                }
                if (shouldSkipPdfPreloadAfterMemoryTrim(
                        isPdfSource = isPdfSource,
                        lowMemoryMode = pdfLowMemoryMode,
                        isPreload = isPreload
                    )
                ) {
                    bitmap.recycle()
                    return@submitTask
                }

                // PDF 的全图被接受后才处理预览：全图被拒收时页面仍保有原图；全图之后被裁掉时，
                // 页面也还有一张紧凑首图可显示，不会回到空白占位。
                val releasePreview = shouldReleasePreviewAfterFullDecode(position in tiledPages)
                if (releasePreview && !isPdfSource) {
                    removePreviewBitmap(position)
                }
                if (putFullBitmap(position, bitmap)) {
                    if (releasePreview && isPdfSource) {
                        replacePreviewWithCompact(position, bitmap)
                    }
                    notifyPageReady(position, immediate = !isPreload)
                }
            } finally {
                if (registeredLoading) {
                    loadingFullPages.remove(position)
                }
            }
        }
    }

    private fun ensureZoomQualityPage(position: Int) {
        // 普通图片已经按最大缩放级别解码；PDF 横屏双页受像素预算限制，进入高倍缩放时再升级。
        if (closed || !isPdfSource || !isHorizontalReading() || pdfLowMemoryMode ||
            position !in entries.indices || position in tiledPages
        ) {
            return
        }

        if (position in highQualityFullPages && fullBitmap(position) != null) {
            return
        }
        highQualityFullPages.remove(position)
        if (position in failedZoomFullPages || !loadingZoomFullPages.add(position)) {
            return
        }

        submitTask(
            priority = PRIORITY_ZOOM_FULL,
            position = position,
            generation = preloadGeneration.get(),
            kind = DecodeTaskKind.ZOOM_FULL,
            cancelable = true
        ) {
            try {
                if (closed || pdfLowMemoryMode || position !in zoomQualityRequestedPages) {
                    return@submitTask
                }

                val bounds = pageBounds[position]
                    ?: runCatching { decodeSessionForCurrentThread().readBounds(entries[position]) }
                        .onFailure {
                            handleDecodeFailure(position, DecodeTaskKind.ZOOM_FULL, it)
                        }
                        .getOrNull()
                        ?.also { pageBounds[position] = it }
                    ?: run {
                        failedZoomFullPages.add(position)
                        return@submitTask
                    }

                val targetWidth = zoomFullPageDecodeWidth(bounds)
                val currentBitmap = fullBitmap(position)
                if (currentBitmap != null && fullBitmapDecodeWidth(position) >= targetWidth) {
                    highQualityFullPages.add(position)
                    return@submitTask
                }

                val targetHeight = zoomFullPageDecodeHeight(bounds, targetWidth)
                if (!canFitFullBitmapInCache(targetWidth, targetHeight)) {
                    return@submitTask
                }

                val bitmap = decodeFullPage(
                    position = position,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight,
                    kind = DecodeTaskKind.ZOOM_FULL
                ) ?: run {
                    failedZoomFullPages.add(position)
                    return@submitTask
                }

                if (closed || pdfLowMemoryMode || position !in zoomQualityRequestedPages) {
                    bitmap.recycle()
                    return@submitTask
                }

                failedZoomFullPages.remove(position)
                if (putFullBitmap(position, bitmap, bitmap.width)) {
                    highQualityFullPages.add(position)
                    notifyPageReady(position, immediate = true)
                }
            } finally {
                loadingZoomFullPages.remove(position)
            }
        }
    }

    private fun <T> decodeWithRenderDiagnostics(
        position: Int,
        kind: String,
        targetWidth: Int?,
        targetHeight: Int?,
        block: () -> T
    ): T {
        val diagnosticStarted = if (isPdfSource) SystemClock.elapsedRealtimeNanos() else 0
        if (isPdfSource) PdfReaderDiagnostics.nativePhase("legacy_diagnostic_begin")
        runCatching {
            if (isPdfSource) {
                CrashLogManager.recordReaderRenderStarted(
                    context = context,
                    file = archiveFile,
                    position = position,
                    kind = kind,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight
                )
            } else {
                CrashLogManager.recordReaderRender(
                    context = context,
                    file = archiveFile,
                    position = position,
                    kind = kind,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight
                )
            }
        }

        if (isPdfSource) {
            val duration = SystemClock.elapsedRealtimeNanos() - diagnosticStarted
            PdfReaderDiagnostics.nativePhase("legacy_diagnostic", "writeMs=${duration / 1_000_000.0}", duration)
        }

        return try {
            block().also {
                if (isPdfSource) PdfReaderDiagnostics.nativePhase(if (it == null) "decode_empty" else "bitmap_ready",
                    "page=${position + 1} kind=$kind")
            }
        } finally {
            if (isPdfSource) {
                PdfReaderDiagnostics.nativePhase("legacy_diagnostic_finish_begin")
                val finishStarted = SystemClock.elapsedRealtimeNanos()
                runCatching {
                    CrashLogManager.recordReaderRenderCompleted(context)
                }
                val duration = SystemClock.elapsedRealtimeNanos() - finishStarted
                PdfReaderDiagnostics.nativePhase("legacy_diagnostic_finish", "writeMs=${duration / 1_000_000.0}", duration)
            }
        }
    }

    private fun decodeFullPage(
        position: Int,
        targetWidth: Int,
        targetHeight: Int,
        kind: DecodeTaskKind = DecodeTaskKind.FULL,
        fitWithinBounds: Boolean = false
    ): Bitmap? {
        val renderKind = if (kind == DecodeTaskKind.ZOOM_FULL) "ZOOM_FULL" else "FULL"
        return decodeWithRenderDiagnostics(
            position = position,
            kind = renderKind,
            targetWidth = targetWidth,
            targetHeight = targetHeight
        ) {
            runCatching {
                if (isHorizontalReading() || fitWithinBounds) {
                    decodeSessionForCurrentThread().decodeImageForPage(
                        entryName = entries[position],
                        targetWidth = targetWidth,
                        targetHeight = targetHeight
                    )
                } else {
                    decodeSessionForCurrentThread().decodeImageForWidth(
                        entries[position],
                        targetWidth
                    )
                }
            }.onFailure {
                handleDecodeFailure(
                    position = position,
                    kind = kind,
                    throwable = it,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight
                )
            }.getOrNull()
        }?.also { bitmap ->
            CrashLogManager.recordReaderRender(
                context = context,
                file = archiveFile,
                position = position,
                kind = renderKind,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                bitmapBytes = bitmap.byteCount
            )
        }
    }

    private fun ensureTile(
        position: Int,
        tile: PageTile,
        tileDecodeWidth: Int,
        tileView: ImageView,
        holder: PageViewHolder
    ) {
        if (closed || position !in entries.indices) {
            return
        }

        val displayImageWidth = (tileView.layoutParams?.width ?: zoomedDisplayWidth())
            .coerceAtLeast(baseDisplayWidth)
        val key = TileKey(position, tile.index, displayImageWidth, tileDecodeWidth)
        if (tileBitmap(key) != null || key in failedTileKeys || !loadingTiles.add(key)) {
            return
        }

        submitTask(
            priority = PRIORITY_TILE,
            position = position,
            generation = preloadGeneration.get(),
            kind = DecodeTaskKind.TILE,
            cancelable = true,
            tileKey = key
        ) {
            try {
                val targetHeight = (
                    tile.sourceRect.height().toLong() * tileDecodeWidth /
                        tile.sourceRect.width().coerceAtLeast(1)
                    ).toInt().coerceAtLeast(1)
                val bitmap = decodeWithRenderDiagnostics(
                    position = position,
                    kind = "TILE",
                    targetWidth = tileDecodeWidth,
                    targetHeight = targetHeight
                ) {
                    runCatching {
                            decodeSessionForCurrentThread().decodeRegionForWidth(
                            entries[position],
                            tile.sourceRect,
                            tileDecodeWidth
                        )
                    }.onFailure {
                        handleDecodeFailure(
                            position = position,
                            kind = DecodeTaskKind.TILE,
                            throwable = it,
                            targetWidth = tileDecodeWidth,
                            targetHeight = targetHeight
                        )
                    }.getOrNull()
                } ?: run {
                    failedTileKeys.add(key)
                    return@submitTask
                }

                CrashLogManager.recordReaderRender(
                    context = context,
                    file = archiveFile,
                    position = position,
                    kind = "TILE",
                    targetWidth = tileDecodeWidth,
                    targetHeight = targetHeight,
                    bitmapBytes = bitmap.byteCount
                )

                mainHandler.post {
                    if (!closed &&
                        holder.itemView.isAttachedToWindow &&
                        holder.boundPosition == position &&
                        tileView.parent === holder.tileContainer &&
                        tileView.tag == key &&
                        putTileBitmap(key, bitmap)
                    ) {
                        tileView.setImageBitmap(bitmap)
                    } else {
                        bitmap.recycle()
                    }
                }
            } finally {
                loadingTiles.remove(key)
            }
        }
    }

    private fun pageDecodeFailed(position: Int): Boolean =
        position in failedPreviewPages && position in failedFullPages

    private fun refreshFailedPage(position: Int) {
        if (pageDecodeFailed(position)) requestItemRefresh(position, immediate = true)
    }

    private fun markFullPageFailed(position: Int, isPreload: Boolean) {
        if (isPdfSource && !isPreload) {
            pdfFullFailureRetryUsedPages.add(position)
        }
        if ((isPdfSource || !isPreload) && failedFullPages.add(position)) {
            refreshFailedPage(position)
        }
    }

    private fun notifyPageReady(position: Int, immediate: Boolean) {
        mainHandler.post {
            if (closed || position !in entries.indices) {
                return@post
            }

            requestItemRefresh(position, immediate || position in boundPositions)
            onPageDecoded(position)
            onPageReady(position)
        }
    }

    private fun requestItemRefresh(position: Int, immediate: Boolean) {
        val refreshImmediately = immediate || (isPdfSource && position in boundPositions)
        val requestedAt = SystemClock.elapsedRealtimeNanos()
        pdfDiagnostics?.note("refresh_requested", "page=${position + 1} request=$requestedAt immediate=$refreshImmediately")
        if (closed || position !in entries.indices || !shouldRefreshPosition(position)) {
            pdfDiagnostics?.note("refresh_skipped", "page=${position + 1} request=$requestedAt reason=closed_or_not_needed")
            return
        }

        if (refreshImmediately) {
            mainHandler.post {
                pdfDiagnostics?.note("refresh_main", "page=${position + 1} request=$requestedAt immediate=true postWaitMs=${(SystemClock.elapsedRealtimeNanos() - requestedAt) / 1_000_000.0}")
                if (!closed && position in entries.indices && shouldRefreshPosition(position)) {
                    if (refreshBoundPositionDirectly(position)) {
                        return@post
                    }
                    refreshPositionOrDefer(position)
                }
            }
            return
        }

        mainHandler.post {
            pdfDiagnostics?.note("refresh_main", "page=${position + 1} request=$requestedAt immediate=false postWaitMs=${(SystemClock.elapsedRealtimeNanos() - requestedAt) / 1_000_000.0}")
            if (closed || position !in entries.indices || !shouldRefreshPosition(position)) {
                return@post
            }

            if (isPdfSource && position in boundPositions) {
                refreshPositionOrDefer(position)
                return@post
            }

            pendingRefreshPositions.add(position)
            pdfDiagnostics?.note("refresh_pending", "page=${position + 1} request=$requestedAt reason=coalesce scheduled=$refreshScheduled")
            if (!refreshScheduled) {
                refreshScheduled = true
                mainHandler.postDelayed(flushRefreshRunnable, UI_REFRESH_THROTTLE_MS)
            }
        }
    }

    private fun flushPendingRefreshes() {
        refreshScheduled = false
        pdfDiagnostics?.note("refresh_flush", "pending=${pendingRefreshPositions.size} layout=${recyclerView.isComputingLayout}")
        if (closed) {
            return
        }
        if (recyclerView.isComputingLayout) {
            pdfDiagnostics?.note("refresh_flush_wait", "reason=layout")
            scheduleRefreshFlush()
            return
        }

        val positions = synchronized(pendingRefreshPositions) {
            pendingRefreshPositions.toList().also {
                pendingRefreshPositions.clear()
            }
        }

        positions.forEach { position ->
            pdfDiagnostics?.note("refresh_flush_page", "page=${position + 1}")
            if (closed || position !in entries.indices || !shouldRefreshPosition(position)) {
                return@forEach
            }

            if (refreshBoundPositionDirectly(position)) {
                return@forEach
            }

            if (canNotifyRecyclerView()) {
                val adapterPosition = positionMapper.adapterPositionForSourcePosition(position)
                if (adapterPosition >= 0) {
                    notifyItemChanged(adapterPosition)
                }
            } else {
                pdfDiagnostics?.note("refresh_pending", "page=${position + 1} reason=notify_unavailable scroll=${recyclerView.scrollState} layout=${recyclerView.isComputingLayout}")
                pendingRefreshPositions.add(position)
            }
        }

        if (pendingRefreshPositions.isNotEmpty()) {
            scheduleRefreshFlush()
        }
    }

    private fun refreshPositionOrDefer(position: Int) {
        if (refreshBoundPositionDirectly(position)) {
            return
        }

        if (canNotifyRecyclerView()) {
            val adapterPosition = positionMapper.adapterPositionForSourcePosition(position)
            if (adapterPosition >= 0) {
                notifyItemChanged(adapterPosition)
            }
            return
        }

        pendingRefreshPositions.add(position)
        pdfDiagnostics?.note("refresh_pending", "page=${position + 1} reason=notify_unavailable scroll=${recyclerView.scrollState} layout=${recyclerView.isComputingLayout}")
        scheduleRefreshFlush()
    }

    private fun scheduleRefreshFlush() {
        if (refreshScheduled || closed) {
            return
        }

        refreshScheduled = true
        mainHandler.postDelayed(flushRefreshRunnable, UI_REFRESH_RETRY_MS)
    }

    private fun refreshBoundPositionDirectly(position: Int): Boolean {
        if (recyclerView.isComputingLayout) {
            pdfDiagnostics?.note("refresh_direct_wait", "page=${position + 1} reason=layout")
            return false
        }

        val adapterPosition = positionMapper.adapterPositionForSourcePosition(position)
        if (adapterPosition < 0) {
            pdfDiagnostics?.note("refresh_direct_wait", "page=${position + 1} reason=no_adapter_position")
            return false
        }

        val holder = recyclerView.findViewHolderForAdapterPosition(adapterPosition) as? PageViewHolder
        if (holder == null) {
            if (pdfDiagnostics != null) {
                val attached = (0 until recyclerView.childCount).asSequence()
                    .map { recyclerView.getChildViewHolder(recyclerView.getChildAt(it)) }
                    .filterIsInstance<PageViewHolder>().firstOrNull { it.boundPosition == position }
                pdfDiagnostics.note("refresh_direct_wait", "page=${position + 1} reason=holder_missing " +
                    "attached=${attached != null} pendingUpdates=${recyclerView.hasPendingAdapterUpdates()} " +
                    "bindingPosition=${attached?.bindingAdapterPosition} layoutPosition=${attached?.layoutPosition}")
            }
            return false
        }
        if (!shouldRefreshBoundReaderPageImmediately(
                isBoundToPosition = holder.boundPosition == position,
                isComputingLayout = recyclerView.isComputingLayout
            )
        ) {
            pdfDiagnostics?.note("refresh_direct_wait", "page=${position + 1} reason=holder_changed bound=${holder.boundPosition}")
            return false
        }

        pdfDiagnostics?.note("refresh_direct_bind", "page=${position + 1}")
        bindBestAvailable(holder, position, adapterPosition)
        return true
    }

    private fun canNotifyRecyclerView(): Boolean {
        return !recyclerView.isComputingLayout &&
            recyclerView.scrollState == RecyclerView.SCROLL_STATE_IDLE
    }

    private fun notifyDataSetChangedSafely() {
        mainHandler.post {
            if (!closed && canNotifyRecyclerView()) {
                notifyDataSetChanged()
            } else if (!closed) {
                mainHandler.postDelayed(
                    {
                        if (!closed) {
                            notifyDataSetChangedSafely()
                        }
                    },
                    UI_REFRESH_RETRY_MS
                )
            }
        }
    }

    private fun submitTask(
        priority: Int,
        position: Int,
        generation: Int,
        kind: DecodeTaskKind,
        cancelable: Boolean,
        tileKey: TileKey? = null,
        block: () -> Unit
    ) {
        if (closed) {
            return
        }

        val task = DecodeTask(
            priority = priority,
            position = position,
            generation = generation,
            kind = kind,
            cancelable = cancelable,
            tileKey = tileKey,
            sequence = taskSequence.getAndIncrement(),
            enqueuedAtNanos = SystemClock.elapsedRealtimeNanos(),
            pendingBefore = decodeExecutor.queue.size + decodeExecutor.activeCount,
            logPdfTiming = isPdfSource,
            diagnostics = pdfDiagnostics,
            failureLog = failureLog,
            block = block
        )
        pdfDiagnostics?.queued(task.sequence, position, kind.name, cancelable, decodeExecutor.queue.size)
        runCatching {
            decodeExecutor.execute(task)
        }.onFailure {
            clearLoadingForCanceledTask(task, "executor_rejected")
            handleDecodeFailure(position, kind, it)
        }
    }

    private fun handleDecodeFailure(
        position: Int,
        kind: DecodeTaskKind,
        throwable: Throwable,
        targetWidth: Int? = null,
        targetHeight: Int? = null
    ) {
        if (closed) {
            return
        }

        PdfReaderDiagnostics.nativePhase("decode_failure", "page=${position + 1} kind=${kind.name} error=${throwable.javaClass.simpleName}")

        val runtime = Runtime.getRuntime()
        val usedHeapKb = (runtime.totalMemory() - runtime.freeMemory()) / 1024L
        val maxHeapKb = runtime.maxMemory() / 1024L
        val target = "${targetWidth ?: "?"}x${targetHeight ?: "?"}"
        runCatching {
            CrashLogManager.recordReaderRender(
                context = context,
                file = archiveFile,
                position = position,
                kind = kind.name,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                usedHeapKb = usedHeapKb,
                maxHeapKb = maxHeapKb
            )
        }
        if (throwable is OutOfMemoryError) {
            failureLog.warn(
                READER_ADAPTER_LOG_TAG,
                "decode OOM kind=$kind position=$position target=$target " +
                    "usedHeapKb=$usedHeapKb maxHeapKb=$maxHeapKb",
                throwable
            )
            cancelNonVisiblePreloadTasksAfterOom()
            clearNonProtectedCachesAfterOom()
            System.gc()
        } else {
            failureLog.warn(
                READER_ADAPTER_LOG_TAG,
                "decode failed kind=$kind position=$position target=$target " +
                    "usedHeapKb=$usedHeapKb maxHeapKb=$maxHeapKb",
                throwable
            )
        }
    }

    private fun cancelNonVisiblePreloadTasksAfterOom() {
        val queue = decodeExecutor.queue
        queuedDecodeTaskSnapshot().forEach { task ->
            if (!shouldCancelPreloadAfterOutOfMemory(
                    isCancelable = task.cancelable,
                    isVisible = task.position in visibleWindowStart..visibleWindowEnd
                )
            ) {
                return@forEach
            }

            if (queue.remove(task)) {
                task.cancelled = true
                clearLoadingForCanceledTask(task, "out_of_memory")
            }
        }
    }

    private fun cancelQueuedPreloadTasks() {
        val queue = decodeExecutor.queue
        queuedDecodeTaskSnapshot().forEach { task ->
            if (!task.cancelable) {
                return@forEach
            }

            if (queue.remove(task)) {
                task.cancelled = true
                clearLoadingForCanceledTask(task, "preload_suspended")
            }
        }
    }

    private fun clearNonProtectedCachesAfterOom() {
        val fullPositionsToRemove = synchronized(cacheLock) {
            previewBitmapCache.evictAll()
            tileBitmapCache.evictAll()
            fullBitmapCache.snapshot().keys
                .filter { it !in protectedWindowStart..protectedWindowEnd }
        }
        fullPositionsToRemove.forEach(::removeFullBitmap)
    }

    private fun removeFullBitmap(position: Int) {
        synchronized(cacheLock) {
            fullBitmapCache.remove(position)
            fullBitmapDecodeWidths.remove(position)
        }
        highQualityFullPages.remove(position)
    }

    private fun isUsefulPreload(position: Int, generation: Int): Boolean {
        val useful = !closed &&
            generation == preloadGeneration.get() &&
            position in preloadWindowStart..preloadWindowEnd
        if (isPdfSource && !useful) PdfReaderDiagnostics.nativePhase("stale", "page=${position + 1} reason=preload_window")
        return useful
    }

    private fun isUsefulPreviewPreload(position: Int, generation: Int): Boolean {
        val useful = !closed &&
            position in preloadWindowStart..preloadWindowEnd &&
            (isPdfSource || generation == preloadGeneration.get())
        if (isPdfSource && !useful) PdfReaderDiagnostics.nativePhase("stale", "page=${position + 1} reason=preview_window")
        return useful
    }

    private fun isCurrentPdfFullRequest(position: Int): Boolean {
        return !isPdfSource || visibleWindowEnd < visibleWindowStart ||
            position in visibleWindowStart..visibleWindowEnd
    }

    private fun isCurrentPdfPreviewRequest(position: Int): Boolean =
        !isPdfSource || visibleWindowEnd < visibleWindowStart ||
            position in visibleWindowStart..visibleWindowEnd || position in boundPositions

    private fun schedulePdfIdleFullDecode(position: Int) {
        if (!isPdfSource || closed || position !in entries.indices ||
            position !in boundPositions || position in loadingFullPages ||
            position in pendingPdfIdleFullDecodeCallbacks
        ) {
            return
        }

        val callback = Runnable {
            pendingPdfIdleFullDecodeCallbacks.remove(position)
            if (!closed && recyclerView.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                position in boundPositions
            ) {
                ensureFullOrTiledPage(position, PRIORITY_VISIBLE, generation = 0, isPreload = false)
            }
        }
        pendingPdfIdleFullDecodeCallbacks[position] = callback
        mainHandler.postDelayed(callback, PDF_IDLE_FULL_DECODE_DELAY_MS)
    }

    private fun cancelPendingPdfIdleFullDecode(position: Int) {
        pendingPdfIdleFullDecodeCallbacks.remove(position)?.let { callback ->
            mainHandler.removeCallbacks(callback)
        }
    }

    private fun cancelPendingPdfIdleFullDecodes() {
        pendingPdfIdleFullDecodeCallbacks.values.toList().forEach { callback ->
            mainHandler.removeCallbacks(callback)
        }
        pendingPdfIdleFullDecodeCallbacks.clear()
    }

    private fun cancelStaleZoomQualityRequests() {
        zoomQualityRequestedPages.toList().forEach { position ->
            if (position !in boundPositions ||
                position !in protectedWindowStart..protectedWindowEnd
            ) {
                zoomQualityRequestedPages.remove(position)
                cancelQueuedPreloadForPosition(position, DecodeTaskKind.ZOOM_FULL)
            }
        }
    }

    private fun shouldRefreshPosition(position: Int): Boolean {
        return position in visibleWindowStart..visibleWindowEnd || position in boundPositions
    }

    private fun cancelStalePreloadTasks(currentGeneration: Int) {
        val queue = decodeExecutor.queue
        queuedDecodeTaskSnapshot().forEach { task ->
            val isVisiblePdfPreview = isPdfSource &&
                task.kind == DecodeTaskKind.PREVIEW &&
                task.generation == 0
            val isVisiblePdfFull = isPdfSource && task.kind == DecodeTaskKind.FULL && !task.cancelable
            if (!task.cancelable && !isVisiblePdfPreview && !isVisiblePdfFull) {
                return@forEach
            }

            val isStale = when {
                task.kind == DecodeTaskKind.ZOOM_FULL -> {
                    task.position !in zoomQualityRequestedPages ||
                        task.position !in boundPositions ||
                        task.position !in protectedWindowStart..protectedWindowEnd
                }

                isVisiblePdfPreview || isVisiblePdfFull -> {
                    task.position !in visibleWindowStart..visibleWindowEnd
                }

                isPdfSource && task.kind == DecodeTaskKind.PREVIEW -> {
                    task.position !in preloadWindowStart..preloadWindowEnd
                }

                else -> {
                    task.generation != currentGeneration ||
                        task.position !in preloadWindowStart..preloadWindowEnd
                }
            }
            if (isStale) {
                if (queue.remove(task)) {
                    task.cancelled = true
                    clearLoadingForCanceledTask(task, "viewport_changed")
                }
            }
        }
    }

    private fun cancelQueuedPreloadForPosition(position: Int, kind: DecodeTaskKind) {
        val queue = decodeExecutor.queue
        queuedDecodeTaskSnapshot().forEach { task ->
            val isPdfVisiblePreview = isPdfSource && kind == DecodeTaskKind.PREVIEW
            if ((task.cancelable || isPdfVisiblePreview) &&
                task.position == position &&
                task.kind == kind
            ) {
                if (queue.remove(task)) {
                    task.cancelled = true
                    clearLoadingForCanceledTask(task)
                }
            }
        }
    }

    private fun updateQueuedPdfPreviewPriority(position: Int, priority: Int) {
        val queue = decodeExecutor.queue
        queuedDecodeTaskSnapshot().forEach { task ->
            if (task.kind != DecodeTaskKind.PREVIEW ||
                !task.cancelable ||
                task.position != position ||
                task.priority == priority
            ) {
                return@forEach
            }
            if (queue.remove(task)) {
                task.priority = priority
                queue.add(task)
            }
        }
    }

    private fun queuedDecodeTaskSnapshot(): List<DecodeTask> {
        val snapshot = mutableListOf<DecodeTask>()
        val iterator = decodeExecutor.queue.iterator()
        while (iterator.hasNext()) {
            (iterator.next() as? DecodeTask)?.let(snapshot::add)
        }
        return snapshot
    }

    private fun clearLoadingForCanceledTask(task: DecodeTask, reason: String = "superseded") {
        pdfDiagnostics?.cancelled(task.sequence, reason)
        when (task.kind) {
            DecodeTaskKind.PREVIEW -> loadingPreviewPages.remove(task.position)
            DecodeTaskKind.FULL -> loadingFullPages.remove(task.position)
            DecodeTaskKind.ZOOM_FULL -> loadingZoomFullPages.remove(task.position)
            DecodeTaskKind.TILE -> task.tileKey?.let { loadingTiles.remove(it) }
        }
    }

    private fun trimDistantCaches() {
        if (protectedWindowEnd < protectedWindowStart) {
            return
        }

        val fullPositionsToRemove = synchronized(cacheLock) {
            tileBitmapCache.snapshot().keys
                .filter { it.position !in protectedWindowStart..protectedWindowEnd }
                .forEach { tileBitmapCache.remove(it) }

            if (isPdfSource ||
                fullBitmapCache.size() >= fullBitmapCache.maxSize() * FULL_CACHE_TRIM_THRESHOLD_PERCENT / 100
            ) {
                fullBitmapCache.snapshot().keys
                    .filter { it !in protectedWindowStart..protectedWindowEnd }
            } else {
                emptyList()
            }
        }
        fullPositionsToRemove.forEach(::removeFullBitmap)
    }

    private fun shouldUseTiledPage(bounds: ComicArchive.ImageBounds): Boolean {
        if (isHorizontalReading()) {
            return false
        }

        if (isPdfSource) {
            return shouldUsePdfTiledRendering(
                pageWidth = bounds.width,
                pageHeight = bounds.height,
                displayWidth = zoomedDisplayWidth(),
                renderPixelThreshold = PDF_TILED_RENDER_PIXEL_THRESHOLD
            )
        }

        // 按整页解码实际采用的宽度估算，避免横屏宽度大于原图时误判为超长页。
        val targetDecodeWidth = fullPageDecodeWidth(bounds)
        val sourcePixels = bounds.width.toLong() * bounds.height.toLong()
        val decodedHeight = calculateDisplayHeight(
            bounds.width,
            bounds.height,
            targetDecodeWidth,
            MIN_READER_PAGE_HEIGHT
        )
        val sampleSize = calculateSampleSizeForWidth(bounds.width, targetDecodeWidth)
        val decodedPixels = (bounds.width / sampleSize).toLong() *
            (bounds.height / sampleSize).toLong()
        return bounds.width > MAX_READER_DECODE_WIDTH ||
            bounds.height >= TILED_SOURCE_HEIGHT_THRESHOLD ||
            decodedHeight >= TILED_DECODED_HEIGHT_THRESHOLD ||
            sourcePixels >= TILED_SOURCE_PIXEL_THRESHOLD ||
            decodedPixels >= TILED_DECODED_PIXEL_THRESHOLD
    }

    private fun setContainerHeight(container: FrameLayout, height: Int) {
        setContainerSize(container, RecyclerView.LayoutParams.MATCH_PARENT, height)
    }

    private fun setContainerSize(container: FrameLayout, width: Int, height: Int) {
        val layoutParams = container.layoutParams as? RecyclerView.LayoutParams
            ?: RecyclerView.LayoutParams(
                width,
                height
            )
        if (layoutParams.width != width || layoutParams.height != height) {
            layoutParams.width = width
            layoutParams.height = height
            container.layoutParams = layoutParams
        }
    }

    private fun setFrameChildSize(
        view: View,
        width: Int,
        height: Int,
        gravity: Int = Gravity.CENTER_HORIZONTAL
    ) {
        val layoutParams = view.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(width, height, gravity)
        if (layoutParams.width != width ||
            layoutParams.height != height ||
            layoutParams.gravity != gravity
        ) {
            layoutParams.width = width
            layoutParams.height = height
            layoutParams.gravity = gravity
            view.layoutParams = layoutParams
        }
    }

    private fun setTileChildSize(
        view: View,
        bounds: ComicArchive.ImageBounds,
        sourceRect: Rect,
        imageWidth: Int,
        imageHeight: Int
    ) {
        val top = sourceToDisplayY(sourceRect.top, bounds.height, imageHeight)
        val bottom = sourceToDisplayY(sourceRect.bottom, bounds.height, imageHeight)
            .coerceAtLeast(top + 1)
        val height = (bottom - top).coerceAtLeast(1)
        val layoutParams = view.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(imageWidth, height)
        if (layoutParams.width != imageWidth ||
            layoutParams.height != height ||
            layoutParams.topMargin != top
        ) {
            layoutParams.width = imageWidth
            layoutParams.height = height
            layoutParams.topMargin = top
            view.layoutParams = layoutParams
        }
    }

    private fun zoomedDisplayWidth(): Int {
        return baseDisplayWidth
    }

    private fun previewDecodeWidth(isPreload: Boolean = false): Int {
        if (isPdfSource) {
            val regularWidth = calculatePdfPreviewWidth(
                baseDisplayWidth = baseDisplayWidth,
                minimumWidth = PDF_MIN_PREVIEW_DECODE_WIDTH,
                maximumWidth = PDF_MAX_PREVIEW_DECODE_WIDTH
            )
            // 预览缓存只有几MB，预加载窗口按常规宽度放不下；预加载一律用紧凑宽度，可见页自己的请求仍用常规宽度。
            return if (isPreload) minOf(regularWidth, PDF_FAST_PREVIEW_DECODE_WIDTH) else regularWidth
        }
        return (baseDisplayWidth / 2).coerceIn(MIN_PREVIEW_DECODE_WIDTH, MAX_PREVIEW_DECODE_WIDTH)
    }

    private fun fullPageDecodeWidth(bounds: ComicArchive.ImageBounds): Int {
        if (isPdfSource) {
            return calculatePdfRenderWidthByPixelBudget(
                pageWidth = bounds.width,
                pageHeight = bounds.height,
                baseDisplayWidth = baseDisplayWidth,
                renderScale = PDF_FULL_RENDER_SCALE,
                maxRenderWidth = PDF_MAX_FULL_RENDER_WIDTH,
                maxRenderPixels = if (doublePageReading) {
                    PDF_DOUBLE_PAGE_FULL_RENDER_PIXELS
                } else {
                    PDF_MAX_FULL_RENDER_PIXELS
                }
            )
        }

        val sourceWidth = bounds.width.coerceAtMost(MAX_READER_DECODE_WIDTH).coerceAtLeast(1)
        val minimumWidth = baseDisplayWidth.coerceAtMost(sourceWidth).coerceAtLeast(1)
        return decodeWidth
            .coerceAtMost(sourceWidth)
            .coerceAtLeast(minimumWidth)
    }

    private fun fullPageDecodeHeight(bounds: ComicArchive.ImageBounds): Int {
        if (isPdfSource) {
            return (baseDisplayHeight * PDF_FULL_RENDER_SCALE)
                .coerceAtLeast(baseDisplayHeight)
                .coerceAtMost(PDF_MAX_FULL_RENDER_HEIGHT)
        }

        if (!isHorizontalReading()) {
            return MAX_READER_DECODE_HEIGHT
        }

        val sourceHeight = bounds.height.coerceAtMost(MAX_READER_DECODE_HEIGHT).coerceAtLeast(1)
        val minimumHeight = baseDisplayHeight.coerceAtMost(sourceHeight).coerceAtLeast(1)
        return decodeHeight
            .coerceAtMost(sourceHeight)
            .coerceAtLeast(minimumHeight)
    }

    private fun zoomFullPageDecodeWidth(bounds: ComicArchive.ImageBounds): Int {
        return calculatePdfRenderWidthByPixelBudget(
            pageWidth = bounds.width,
            pageHeight = bounds.height,
            baseDisplayWidth = baseDisplayWidth,
            renderScale = PDF_ZOOM_RENDER_SCALE,
            maxRenderWidth = PDF_MAX_FULL_RENDER_WIDTH,
            maxRenderPixels = if (doublePageReading) {
                PDF_DOUBLE_PAGE_ZOOM_RENDER_PIXELS
            } else {
                PDF_ZOOM_RENDER_PIXELS
            }
        )
    }

    private fun zoomFullPageDecodeHeight(
        bounds: ComicArchive.ImageBounds,
        targetWidth: Int
    ): Int {
        if (bounds.width <= 0 || bounds.height <= 0 || targetWidth <= 0) {
            return baseDisplayHeight.coerceAtLeast(1)
        }

        return (bounds.height.toLong() * targetWidth / bounds.width)
            .coerceAtLeast(1L)
            .coerceAtMost(PDF_MAX_FULL_RENDER_HEIGHT.toLong())
            .toInt()
    }

    private fun tileDecodeWidth(displayImageWidth: Int, sourceWidth: Int): Int {
        if (isPdfSource) {
            return (displayImageWidth * PDF_TILE_RENDER_SCALE)
                .coerceAtLeast(displayImageWidth)
                .coerceAtMost(PDF_MAX_TILE_RENDER_WIDTH)
        }

        return maxOf(
            displayImageWidth,
            decodeWidth,
            sourceWidth.coerceAtMost(MAX_READER_TILE_DECODE_WIDTH)
        )
            .coerceAtMost(MAX_READER_TILE_DECODE_WIDTH)
    }

    private fun shouldPreloadFullPages(isFastScroll: Boolean, isIdle: Boolean): Boolean {
        return shouldPreloadBackgroundFullPagesForReader(isPdfSource, isFastScroll, isIdle)
    }

    private fun isHorizontalReading(): Boolean {
        return readingDirection == AppSettings.READING_DIRECTION_RIGHT_TO_LEFT ||
            readingDirection == AppSettings.READING_DIRECTION_LEFT_TO_RIGHT
    }

    private fun previewBitmap(position: Int): Bitmap? {
        return synchronized(cacheLock) {
            previewBitmapCache.get(position)
        }
    }

    private fun previewBitmapDecodeWidth(position: Int): Int {
        return synchronized(cacheLock) {
            val bitmap = previewBitmapCache.get(position)
            if (bitmap == null) {
                previewBitmapDecodeWidths.remove(position)
                return@synchronized 0
            }
            previewBitmapDecodeWidths[position] ?: bitmap.width
        }
    }

    private fun removePreviewBitmap(position: Int) {
        synchronized(cacheLock) {
            previewBitmapCache.remove(position)
        }
    }

    /** 用全图缩出的紧凑首图替换同页预览；约0.7MB，缩放失败时不影响已接受的全图。 */
    private fun replacePreviewWithCompact(position: Int, full: Bitmap) {
        val width = minOf(PDF_FAST_PREVIEW_DECODE_WIDTH, full.width)
        val height = (full.height.toLong() * width / full.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
        val compact = runCatching { Bitmap.createScaledBitmap(full, width, height, true) }.getOrNull() ?: return
        // 全图本身不宽于紧凑宽度时不会产生新位图；缓存里不能放与全图同一个对象。
        if (compact === full) return
        putPreviewBitmap(position, compact, width)
    }

    private fun fullBitmap(position: Int): Bitmap? {
        return synchronized(cacheLock) {
            fullBitmapCache.get(position)
        }
    }

    private fun clearFullBitmapMetadata() {
        highQualityFullPages.clear()
        fullBitmapDecodeWidths.clear()
    }

    private fun fullBitmapDecodeWidth(position: Int): Int {
        return synchronized(cacheLock) {
            val bitmap = fullBitmapCache.get(position)
            if (bitmap == null) {
                fullBitmapDecodeWidths.remove(position)
                return@synchronized 0
            }
            fullBitmapDecodeWidths[position] ?: bitmap.width
        }
    }

    private fun tileBitmap(key: TileKey): Bitmap? {
        return synchronized(cacheLock) {
            tileBitmapCache.get(key)
        }
    }

    private fun putPreviewBitmap(position: Int, bitmap: Bitmap, decodeWidth: Int): Boolean {
        if (closed) {
            bitmap.recycle()
            return false
        }
        val accepted = synchronized(cacheLock) {
            if (isPdfSource) {
                val incomingKb = (bitmap.byteCount / 1024).coerceAtLeast(1)
                val evictable = pdfPreviewEvictionsFor(position, decodeWidth, incomingKb)
                    ?: return@synchronized false
                evictable.forEach { previewBitmapCache.remove(it) }
            }
            previewBitmapCache.put(position, bitmap)
            val isAccepted = previewBitmapCache.get(position) === bitmap
            if (isAccepted) {
                previewBitmapDecodeWidths[position] = decodeWidth.coerceAtLeast(1)
            } else {
                previewBitmapDecodeWidths.remove(position)
            }
            isAccepted
        }
        if (isPdfSource) PdfReaderDiagnostics.nativePhase(if (accepted) "cache_accepted" else "discard",
            "tier=preview page=${position + 1} width=$decodeWidth bytes=${bitmap.byteCount}")
        if (!accepted) {
            bitmap.recycle()
        }
        return accepted
    }

    /**
     * 把 [incomingKb] 大小的预览放进缓存需要先淘汰哪些页；放不下则返回 null。必须在 cacheLock 内调用。
     * 准入判定只此一处：解码前的预检与解码后的入缓存都走它，两处不会各自漂移。
     * 普通LRU会把早已预取、即将进入视口的首图先淘汰，所以按保留优先级先让远处预览让位；
     * 已有首图的页做升级时不得挤掉其他可见页，否则同屏两页会轮流丢失缓存；
     * 可见页的首图仍可让位，保证每个可见页总有图可显示。
     */
    private fun pdfPreviewEvictionsFor(position: Int, decodeWidth: Int, incomingKb: Int): List<Int>? {
        val oldKb = previewBitmapCache.get(position)?.let { (it.byteCount / 1024).coerceAtLeast(1) } ?: 0
        val neededKb = previewBitmapCache.size() - oldKb + incomingKb - previewBitmapCache.maxSize()
        if (incomingKb > previewBitmapCache.maxSize()) return null
        if (neededKb <= 0) return emptyList()
        val priority = pdfPreviewRetentionPriority(position, decodeWidth)
        val candidates = previewBitmapCache.snapshot().entries
            .filter {
                val retained = pdfPreviewRetentionPriority(it.key)
                it.key != position && retained <= priority &&
                    (retained < PDF_VISIBLE_RETENTION || oldKb == 0)
            }
            .sortedBy { pdfPreviewRetentionPriority(it.key) }
        if (candidates.sumOf { (it.value.byteCount / 1024).coerceAtLeast(1) } < neededKb) return null
        val chosen = mutableListOf<Int>()
        var freedKb = 0
        for ((key, value) in candidates) {
            chosen += key
            freedKb += (value.byteCount / 1024).coerceAtLeast(1)
            if (freedKb >= neededKb) break
        }
        return chosen
    }

    /** 目标页尺寸已知时预检最小像素占用；未知或无效时放行，由实际入缓存结果决定。 */
    private fun canAdmitPdfPreview(position: Int, targetWidth: Int): Boolean {
        val bounds = pageBounds[position] ?: return true
        val size = PdfRenderSizePolicy.calculatePreviewSize(
            pageWidth = bounds.width,
            pageHeight = bounds.height,
            targetWidth = targetWidth,
            maxWidth = PdfRenderSizePolicy.MAX_RENDER_WIDTH,
            maxHeight = PdfRenderSizePolicy.MAX_PREVIEW_HEIGHT,
            maxPixels = PdfRenderSizePolicy.MAX_PREVIEW_PIXELS
        ) ?: return true
        // PdfPageRenderer使用ARGB_8888；行对齐只会使实际占用更大，不能据此误拒可容纳的图片。
        val incomingKb = (size.width.toLong() * size.height * 4L / 1024L)
            .coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        synchronized(cacheLock) {
            return pdfPreviewEvictionsFor(position, targetWidth, incomingKb) != null
        }
    }

    private fun pdfPreviewRetentionPriority(position: Int, width: Int = previewBitmapDecodeWidths[position] ?: 0): Int = when {
        position in visibleWindowStart..visibleWindowEnd -> PDF_VISIBLE_RETENTION
        // 屏外holder的大预览不能长期占满预算，阻断前方紧凑首图。
        position in boundPositions -> if (width <=
            PDF_VISIBLE_PREVIEW_FIRST_STAGE_WIDTH) 200 else 0
        // 预加载窗口内越靠近可见区越值得保留；同分时按LRU会因近到远的访问顺序先淘汰最近的页。
        position in preloadWindowStart..preloadWindowEnd -> 199 - minOf(
            99,
            if (position < visibleWindowStart) visibleWindowStart - position else position - visibleWindowEnd
        )
        else -> 0
    }

    private fun canFitFullBitmapInCache(
        targetWidth: Int,
        targetHeight: Int
    ): Boolean {
        val safeWidth = targetWidth.coerceAtLeast(1).toLong()
        val safeHeight = targetHeight.coerceAtLeast(1).toLong()
        val estimatedBytes = (safeWidth * safeHeight * 4L)
            .coerceAtLeast(1L)

        // 解码期间旧 Bitmap 仍可能被缓存或 ImageView 持有，因此按峰值容量判断。
        return synchronized(cacheLock) {
            val residentBytes = fullBitmapCache.size().toLong() * 1024L
            val maxBytes = fullBitmapCache.maxSize().toLong() * 1024L
            estimatedBytes <= maxBytes &&
                residentBytes + estimatedBytes <= maxBytes
        }
    }

    private fun putFullBitmap(
        position: Int,
        bitmap: Bitmap,
        decodeWidth: Int = bitmap.width
    ): Boolean {
        if (closed) {
            bitmap.recycle()
            return false
        }

        val accepted = synchronized(cacheLock) {
            fullBitmapCache.put(position, bitmap)
            val isAccepted = fullBitmapCache.get(position) === bitmap
            if (isAccepted) {
                fullBitmapDecodeWidths[position] = decodeWidth.coerceAtLeast(1)
            } else {
                fullBitmapDecodeWidths.remove(position)
            }
            isAccepted
        }
        if (isPdfSource) PdfReaderDiagnostics.nativePhase(if (accepted) "cache_accepted" else "discard",
            "tier=full page=${position + 1} width=$decodeWidth bytes=${bitmap.byteCount}")
        if (!accepted) {
            bitmap.recycle()
        }
        return accepted
    }

    private fun putTileBitmap(key: TileKey, bitmap: Bitmap): Boolean {
        if (closed) {
            return false
        }
        return synchronized(cacheLock) {
            tileBitmapCache.put(key, bitmap)
            tileBitmapCache.get(key) === bitmap
        }
    }

    internal class PageViewHolder(
        val container: ReaderPageZoomLayout,
        val imageView: ImageView,
        val tileContainer: FrameLayout,
        val statusText: TextView
    ) : RecyclerView.ViewHolder(container) {
        var boundPosition: Int = RecyclerView.NO_POSITION
        var pdfPlaceholderPosition: Int = RecyclerView.NO_POSITION
        var pdfPlaceholderStartedAtNanos: Long = 0L
        var pdfDiagnosticPlaceholderId = 0L
        var pdfDiagnosticDrawId = 0L
        var pdfDiagnosticDrawPosition = RecyclerView.NO_POSITION
        var tileRefreshRunnable: Runnable? = null
    }

    private data class TileKey(
        val position: Int,
        val tileIndex: Int,
        val imageWidth: Int,
        val decodeWidth: Int
    )

    private enum class DecodeTaskKind {
        PREVIEW,
        FULL,
        ZOOM_FULL,
        TILE
    }

    private class DecodeTask(
        var priority: Int,
        val position: Int,
        val generation: Int,
        val kind: DecodeTaskKind,
        val cancelable: Boolean,
        val tileKey: TileKey?,
        val sequence: Long,
        private val enqueuedAtNanos: Long,
        private val pendingBefore: Int,
        private val logPdfTiming: Boolean,
        private val diagnostics: PdfReaderDiagnostics.Session?,
        private val failureLog: ReaderFailureLog,
        private val block: () -> Unit
    ) : Runnable, Comparable<DecodeTask> {

        @Volatile
        var cancelled = false

        override fun run() {
            if (cancelled) {
                return
            }
            val startedAtNanos = SystemClock.elapsedRealtimeNanos()
            diagnostics?.started(sequence, startedAtNanos - enqueuedAtNanos, position, kind.name)
            if (logPdfTiming) {
                Log.i(
                    PDF_TIMING_LOG_TAG,
                    formatReaderDecodeQueueTiming(
                        position = position,
                        kind = kind.name,
                        queueWaitNanos = startedAtNanos - enqueuedAtNanos,
                        pendingBefore = pendingBefore
                    )
                )
            }
            try {
                PdfReaderDiagnostics.withTask(diagnostics, sequence, block)
            } catch (throwable: Throwable) {
                diagnostics?.phase(sequence, "task_failure", "error=${throwable.javaClass.simpleName}")
                if (throwable is OutOfMemoryError) {
                    Log.w(READER_ADAPTER_LOG_TAG, "decode task OOM kind=$kind position=$position")
                    System.gc()
                } else {
                    failureLog.warn(
                        READER_ADAPTER_LOG_TAG,
                        "decode task failed kind=$kind position=$position",
                        throwable
                    )
                }
            } finally {
                diagnostics?.finished(sequence)
                if (logPdfTiming) {
                    val elapsedNanos = SystemClock.elapsedRealtimeNanos() - startedAtNanos
                    Log.i(
                        PDF_TIMING_LOG_TAG,
                        "event=decode_task_complete page=${position + 1} position=$position " +
                            "kind=${kind.name} elapsedMs=" +
                            String.format(java.util.Locale.ROOT, "%.1f", elapsedNanos / 1_000_000.0)
                    )
                }
            }
        }

        override fun compareTo(other: DecodeTask): Int {
            val priorityComparison = other.priority.compareTo(priority)
            if (priorityComparison != 0) {
                return priorityComparison
            }
            return sequence.compareTo(other.sequence)
        }
    }

    companion object {
        private const val READER_DECODE_THREAD_COUNT = 1
        private const val READER_CLOSE_WAIT_TIMEOUT_MS = 8_000L
        private const val ESTIMATED_READER_PAGE_HEIGHT_RATIO = 1.45f
        private const val MIN_READER_PAGE_HEIGHT = 320
        private const val PLACEHOLDER_COLOR = 0xFF101010.toInt()
        private const val MIN_PREVIEW_DECODE_WIDTH = 240
        private const val MAX_PREVIEW_DECODE_WIDTH = 720
        private const val PDF_MIN_PREVIEW_DECODE_WIDTH = 360
        private const val PDF_FAST_PREVIEW_DECODE_WIDTH = 360
        private const val PDF_VISIBLE_PREVIEW_FIRST_STAGE_WIDTH = 720
        private const val PDF_VISIBLE_RETENTION = 300
        private const val PDF_FAST_SCROLL_DECODE_THREAD_COUNT = 2
        private const val PDF_IDLE_FULL_DECODE_DELAY_MS = 100L
        private const val PDF_MAX_PREVIEW_DECODE_WIDTH = 1080
        private const val FULL_CACHE_TRIM_THRESHOLD_PERCENT = 88
        private const val UI_REFRESH_THROTTLE_MS = 24L
        private const val UI_REFRESH_RETRY_MS = 48L
        private const val PRIORITY_VISIBLE = 100
        private const val PRIORITY_VISIBLE_PREVIEW = 90
        private const val PRIORITY_TILE = 80
        private const val PRIORITY_ZOOM_FULL = 95
        private const val PRIORITY_PRELOAD = 30
        private const val PRIORITY_PRELOAD_PREVIEW = 20
        private const val TILED_SOURCE_HEIGHT_THRESHOLD = 5200
        private const val TILED_DECODED_HEIGHT_THRESHOLD = 5200
        private const val TILED_SOURCE_PIXEL_THRESHOLD = 12_000_000L
        private const val TILED_DECODED_PIXEL_THRESHOLD = 8_000_000L
        private const val PDF_FULL_RENDER_SCALE = 2
        private const val PDF_ZOOM_RENDER_SCALE = 3
        private const val PDF_TILE_RENDER_SCALE = 2
        private const val PDF_MAX_FULL_RENDER_WIDTH = 3072
        private const val PDF_MAX_FULL_RENDER_HEIGHT = 4096
        private const val PDF_MAX_TILE_RENDER_WIDTH = 3072
        private const val PDF_MAX_FULL_RENDER_PIXELS = 4_000_000L
        private const val PDF_DOUBLE_PAGE_FULL_RENDER_PIXELS = 2_000_000L
        private const val PDF_ZOOM_RENDER_PIXELS = 4_000_000L
        private const val PDF_DOUBLE_PAGE_ZOOM_RENDER_PIXELS = 3_000_000L
        private const val PDF_TILED_RENDER_PIXEL_THRESHOLD = 8_000_000L
        private const val READER_ADAPTER_LOG_TAG = "ComicLabReader"
        private const val PDF_TIMING_LOG_TAG = "ComicLabPdfTiming"

        private fun previewBitmapCacheSizeKb(isPdfSource: Boolean): Int {
            val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
            if (isPdfSource) {
                return (maxMemoryKb / 32)
                    .coerceAtLeast(4 * 1024)
                    .coerceAtMost(12 * 1024)
            }
            return (maxMemoryKb / 48)
                .coerceAtLeast(4 * 1024)
                .coerceAtMost(12 * 1024)
        }

        private fun fullBitmapCacheSizeKb(
            isPdfSource: Boolean,
            doublePageReading: Boolean
        ): Int {
            val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
            if (isPdfSource) {
                return pdfFullBitmapCacheSizeKb(maxMemoryKb, doublePageReading)
            }
            return (maxMemoryKb / 10)
                .coerceAtLeast(12 * 1024)
                .coerceAtMost(64 * 1024)
        }

        private fun tileBitmapCacheSizeKb(isPdfSource: Boolean): Int {
            val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
            if (isPdfSource) {
                return pdfTileBitmapCacheSizeKb(maxMemoryKb)
            }
            return (maxMemoryKb / 10)
                .coerceAtLeast(8 * 1024)
                .coerceAtMost(48 * 1024)
        }
    }
}

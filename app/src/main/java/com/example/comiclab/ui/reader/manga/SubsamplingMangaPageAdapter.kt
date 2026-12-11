package com.example.comiclab.ui.reader.manga

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.comiclab.core.diagnostics.ReaderFailureLog
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.davemorrissey.labs.subscaleview.ImageSource
import com.example.comiclab.AppSettings
import com.example.comiclab.R
import com.example.comiclab.ComicArchive
import com.example.comiclab.core.archive.cache.PreparedReaderCacheLeaseRegistry
import com.example.comiclab.core.diagnostics.CrashLogManager
import com.example.comiclab.core.reader.decode.preparedReaderNearbyPositions
import com.example.comiclab.core.reader.layout.ReaderPagePositionMapper
import com.example.comiclab.readerPageContentGravity
import com.example.comiclab.ui.reader.manga.page.calculateDisplayHeight
import java.io.File
import java.util.Collections
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

internal class SubsamplingMangaPageAdapter(
    private val context: Context,
    private val recyclerView: RecyclerView,
    private val archiveFile: File,
    private val entryNames: List<String>,
    private val pageFiles: List<File>,
    boundsByPosition: Map<Int, ComicArchive.ImageBounds>,
    private val preparedCacheDir: File,
    private val cacheUseLease: PreparedReaderCacheLeaseRegistry.Lease,
    private val baseDisplayWidth: Int,
    private val baseDisplayHeight: Int,
    private val readingDirection: String,
    private val doublePageReading: Boolean,
    private val coverSinglePage: Boolean,
    private val onPageReady: (position: Int) -> Unit,
    private val onPageTap: () -> Unit,
    private val onPageDecoded: (position: Int) -> Unit = {},
    private val closeWaitTimeoutMs: Long = PREPARED_READER_CLOSE_WAIT_TIMEOUT_MS,
    private val spreadAnchorSourcePosition: Int? = null,
    private val failureLog: ReaderFailureLog = ReaderFailureLog(context, archiveFile)
) : RecyclerView.Adapter<SubsamplingMangaPageAdapter.PageViewHolder>(),
    ReaderPageAdapterController {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var extractExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        PriorityBlockingQueue<Runnable>()
    )
    private val taskSequence = AtomicLong(0L)
    private val cacheLock = Any()
    private val cachedPositions = linkedSetOf<Int>()
    private val pinnedPositions = mutableMapOf<Int, Int>()
    private var visibleCachePositions = IntRange.EMPTY
    private val cacheTrimQueued = AtomicBoolean(false)
    private val loadingPositions = Collections.synchronizedSet(mutableSetOf<Int>())
    private val failedPositions = Collections.synchronizedSet(mutableSetOf<Int>())
    private val retryablePositions = Collections.synchronizedSet(mutableSetOf<Int>())
    private val pageBounds = Collections.synchronizedMap(boundsByPosition.toMutableMap())
    private val activeSubsamplingViews = mutableSetOf<ReaderSubsamplingImageView>()
    private val positionMapper = ReaderPagePositionMapper(
        sourceItemCount = entryNames.size,
        doublePageReading = doublePageReading,
        coverSinglePage = coverSinglePage,
        spreadAnchorSourcePosition = spreadAnchorSourcePosition
    )

    @Volatile
    private var closed = false

    @Volatile
    private var extractor: ComicArchive.PreparedImageExtractor? = null

    init {
        setHasStableIds(true)
        pageFiles.forEachIndexed { index, file ->
            if (file.isFile && file.length() > 0L) {
                cachedPositions.add(index)
            }
        }
    }

    private val adapterItemCount = positionMapper.adapterItemCount

    override fun getItemCount(): Int = adapterItemCount

    override fun readerItemCount(): Int = entryNames.size

    override fun getItemId(position: Int): Long {
        return position.toLong()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
        val container = ReaderTapFrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            layoutParams = initialPageLayoutParams()
            onReaderTap = onPageTap
        }
        val imageView = ReaderSubsamplingImageView(context).apply {
            failureLog = this@SubsamplingMangaPageAdapter.failureLog
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val statusText = TextView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            val padding = (12 * resources.displayMetrics.density).roundToInt()
            setPadding(padding, padding, padding, padding)
            textSize = 14f
            visibility = View.GONE
        }
        container.addView(imageView)
        container.addView(statusText)
        container.retryLabel = statusText
        val holder = PageViewHolder(container, imageView, statusText)
        imageView.onReaderImageLoaded = {
            reportDecodedPage(holder)
        }
        imageView.onReaderImageLoadFailed = {
            boundImagePosition(holder)?.let(::markPageFailed)
        }
        return holder
    }

    override fun onViewAttachedToWindow(holder: PageViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder.imageView.hasLoadedReaderImage()) reportDecodedPage(holder)
    }

    private fun reportDecodedPage(holder: PageViewHolder) {
        if (holder.itemView.isAttachedToWindow) boundImagePosition(holder)?.let(onPageDecoded)
    }

    private fun boundImagePosition(holder: PageViewHolder): Int? {
        if (closed) return null
        val position = positionMapper.sourcePositionForAdapterPosition(holder.bindingAdapterPosition) ?: return null
        val file = pageFiles.getOrNull(position) ?: return null
        return position.takeIf { it !in failedPositions && holder.boundFilePath == file.absolutePath }
    }

    override fun onBindViewHolder(holder: PageViewHolder, adapterPosition: Int) {
        val sourcePosition = positionMapper.sourcePositionForAdapterPosition(adapterPosition)
        if (closed || sourcePosition == null || sourcePosition !in entryNames.indices ||
            sourcePosition !in pageFiles.indices
        ) {
            bindEmptyPage(holder)
            return
        }

        val file = pageFiles[sourcePosition]
        val bounds = pageBounds[sourcePosition]
        holder.container.onReaderTap = onPageTap
        applyPageLayout(holder.container, bounds)
        applyImageLayout(holder.imageView, bounds, adapterPosition)

        val needsSource = holder.boundFilePath != file.absolutePath
        val retryable = sourcePosition in retryablePositions
        val failed = sourcePosition in failedPositions
        if (retryable || failed || !bindCachedPage(sourcePosition, pin = needsSource)) {
            bindEmptyPage(holder)
            holder.statusText.setText(
                when {
                    retryable -> R.string.reader_page_retry_extraction
                    failed -> R.string.reader_page_load_failed
                    else -> R.string.loading_reading
                }
            )
            if (retryable) {
                holder.statusText.setOnClickListener {
                    if (retryablePositions.remove(sourcePosition)) {
                        holder.statusText.isClickable = false
                        holder.statusText.setText(R.string.loading_reading)
                        submitExtraction(sourcePosition, PRIORITY_VISIBLE)
                    }
                }
            } else if (!failed) {
                submitExtraction(sourcePosition, PRIORITY_VISIBLE)
            }
            holder.statusText.visibility = View.VISIBLE
            onPageReady(sourcePosition)
            return
        }

        clearPageStatus(holder)
        holder.imageView.visibility = View.VISIBLE
        if (needsSource) {
            holder.boundFilePath = file.absolutePath
            activeSubsamplingViews += holder.imageView
            runCatching {
                holder.imageView.setReaderImage(ImageSource.uri(Uri.fromFile(file))) {
                    releaseCachedPage(sourcePosition)
                }
            }.onFailure {
                markPageFailed(sourcePosition)
            }
        }

        onPageReady(sourcePosition)
    }

    private fun clearPageStatus(holder: PageViewHolder) {
        holder.statusText.setOnClickListener(null)
        holder.statusText.isClickable = false
        holder.statusText.text = null
        holder.statusText.visibility = View.GONE
    }

    private fun bindEmptyPage(holder: PageViewHolder) {
        clearPageStatus(holder)
        holder.boundFilePath = null
        holder.imageView.visibility = View.INVISIBLE
        holder.imageView.clearReaderImage { result ->
            if (result.isFailure) {
                failureLog.warn(
                    READER_ADAPTER_LOG_TAG,
                    "prepared reader image clear failed",
                    result.exceptionOrNull()
                )
            } else if (!closed && holder.boundFilePath == null) {
                activeSubsamplingViews.remove(holder.imageView)
            }
        }
    }

    override fun onViewRecycled(holder: PageViewHolder) {
        clearPageStatus(holder)
        holder.boundFilePath = null
        if (!closed) {
            holder.imageView.clearReaderImage { result ->
                if (result.isFailure) {
                    failureLog.warn(
                        READER_ADAPTER_LOG_TAG,
                        "recycled prepared reader image clear failed",
                        result.exceptionOrNull()
                    )
                } else if (!closed && holder.boundFilePath == null) {
                    activeSubsamplingViews.remove(holder.imageView)
                }
            }
        }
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
        if (closed || entryNames.isEmpty()) {
            return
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
        val movingForward = scrollDirection >= 0
        val visibleRange = firstVisible..lastVisible
        synchronized(cacheLock) {
            visibleCachePositions = visibleRange
            for (position in visibleRange) {
                if (cachedPositions.remove(position)) cachedPositions.add(position)
            }
        }

        visibleRange.forEach { position ->
            submitExtraction(position, PRIORITY_VISIBLE)
        }

        orderedNearPositions(
            firstVisible = firstVisible,
            lastVisible = lastVisible,
            movingForward = movingForward,
            isFastScroll = isFastScroll,
            isIdle = isIdle
        ).forEach { position ->
            submitExtraction(position, PRIORITY_NEAR)
        }
        scheduleCacheTrim()
    }

    override fun applyDebugZoomToVisiblePages(
        recyclerView: RecyclerView,
        scale: Float,
        panX: Float,
        panY: Float
    ) {
        // The subsampling view owns scale state internally; stress tests still cover page jumps.
    }

    override fun trimMemory(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            return
        }

        for (index in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(index))
                as? PageViewHolder
                ?: continue
            holder.boundFilePath = null
            holder.imageView.visibility = View.INVISIBLE
            holder.imageView.clearReaderImage { result ->
                if (result.isFailure) {
                    failureLog.warn(
                        READER_ADAPTER_LOG_TAG,
                        "trimmed prepared reader image clear failed",
                        result.exceptionOrNull()
                    )
                } else if (!closed && holder.boundFilePath == null) {
                    activeSubsamplingViews.remove(holder.imageView)
                }
            }
        }
        notifyDataSetChangedSafely()
    }

    override fun flushPendingRefreshesIfIdle() = Unit

    // 测试接口：仅供单元测试直接验证页面布局计算，不参与运行时逻辑。
    internal fun applyPageLayoutForTest(container: FrameLayout, bounds: ComicArchive.ImageBounds?) {
        applyPageLayout(container, bounds)
    }

    // 测试接口：仅供单元测试注入抽取执行器并观察活动子采样视图，不参与运行时逻辑。
    internal var extractExecutorForTest: ThreadPoolExecutor
        get() = extractExecutor
        set(value) {
            extractExecutor = value
        }

    internal val activeSubsamplingViewsForTest: MutableSet<ReaderSubsamplingImageView>
        get() = activeSubsamplingViews

    override fun close() {
        if (closed) {
            return
        }
        closed = true
        extractExecutor.shutdownNow()
        loadingPositions.clear()
        failedPositions.clear()
        retryablePositions.clear()
        val viewsToClose = activeSubsamplingViews.toList()
        val closeLock = Any()
        var pendingCloseDependencies = viewsToClose.size + 1
        var allCloseDependenciesSucceeded = true
        var cacheLeaseCloseStarted = false
        val closeCacheLease = CrashLogManager.readerCleanupAction(context, archiveFile) {
            runCatching { cacheUseLease.close() }
                .onFailure { failureLog.warn(READER_ADAPTER_LOG_TAG, "prepared reader cache lease close failed", it) }
        }

        fun recordCloseDependency(result: Result<Unit>) {
            val releaseCacheLease = synchronized(closeLock) {
                if (result.isFailure) {
                    allCloseDependenciesSucceeded = false
                }
                pendingCloseDependencies -= 1
                if (pendingCloseDependencies == 0 &&
                    allCloseDependenciesSucceeded &&
                    !cacheLeaseCloseStarted
                ) {
                    cacheLeaseCloseStarted = true
                    true
                } else {
                    false
                }
            }
            if (releaseCacheLease) {
                Thread(
                    closeCacheLease,
                    "ComicLabPreparedReaderLeaseClose"
                ).apply { isDaemon = true }.start()
            }
        }

        viewsToClose.forEach { imageView ->
            imageView.closeReaderImage { result ->
                activeSubsamplingViews.remove(imageView)
                if (result.isFailure) {
                    failureLog.warn(
                        READER_ADAPTER_LOG_TAG,
                        "prepared reader Subsampling decoder close failed; cache lease retained",
                        result.exceptionOrNull()
                    )
                }
                recordCloseDependency(result)
            }
        }
        closeExtractorAfterExtractionStops(::recordCloseDependency)
    }

    private fun closeExtractorAfterExtractionStops(onClosed: (Result<Unit>) -> Unit) {
        Thread(
            CrashLogManager.readerCleanupAction(context, archiveFile) {
                if (!awaitExtractorTermination()) {
                    awaitExtractorTerminationAfterTimeout()
                }
                val closeResult = runCatching {
                    extractor?.close()
                    Unit
                }
                if (closeResult.isFailure) {
                    failureLog.warn(READER_ADAPTER_LOG_TAG, "prepared extractor close failed", closeResult.exceptionOrNull())
                }
                onClosed(closeResult)
            },
            "ComicLabPreparedReaderClose"
        ).apply { isDaemon = true }.start()
    }

    private fun awaitExtractorTerminationAfterTimeout() {
        var interrupted = false
        while (!extractExecutor.isTerminated) {
            try {
                if (extractExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) {
                    break
                }
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
    }

    private fun awaitExtractorTermination(): Boolean {
        return try {
            if (extractExecutor.awaitTermination(
                    closeWaitTimeoutMs,
                    TimeUnit.MILLISECONDS
                )
            ) {
                true
            } else {
                Log.w(
                    READER_ADAPTER_LOG_TAG,
                    "prepared reader close timed out; cache cleanup is deferred"
                )
                false
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            failureLog.warn(READER_ADAPTER_LOG_TAG, "prepared extractor close interrupted", interrupted)
            false
        }
    }

    private fun notifyDataSetChangedSafely() {
        mainHandler.post {
            if (closed) {
                return@post
            }

            if (!recyclerView.isComputingLayout) {
                notifyDataSetChanged()
            } else {
                mainHandler.postDelayed({ notifyDataSetChangedSafely() }, UI_REFRESH_RETRY_MS)
            }
        }
    }

    private fun initialPageLayoutParams(): RecyclerView.LayoutParams {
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

    private fun applyPageLayout(
        container: FrameLayout,
        bounds: ComicArchive.ImageBounds?
    ) {
        val layoutParams = container.layoutParams as? RecyclerView.LayoutParams
            ?: initialPageLayoutParams()

        val targetWidth: Int
        val targetHeight: Int
        if (isHorizontalReading()) {
            targetWidth = baseDisplayWidth
            targetHeight = baseDisplayHeight
        } else {
            targetWidth = RecyclerView.LayoutParams.MATCH_PARENT
            targetHeight = if (bounds != null) {
                calculateDisplayHeight(
                    bounds.width,
                    bounds.height,
                    baseDisplayWidth,
                    MIN_READER_PAGE_HEIGHT
                )
            } else {
                (baseDisplayWidth * ESTIMATED_READER_PAGE_HEIGHT_RATIO)
                    .roundToInt()
                    .coerceAtLeast(MIN_READER_PAGE_HEIGHT)
            }
        }

        if (layoutParams.width != targetWidth || layoutParams.height != targetHeight) {
            layoutParams.width = targetWidth
            layoutParams.height = targetHeight
            container.layoutParams = layoutParams
        }
    }

    private fun applyImageLayout(
        imageView: ReaderSubsamplingImageView,
        bounds: ComicArchive.ImageBounds?,
        position: Int
    ) {
        val layoutParams = imageView.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        val targetWidth: Int
        val targetHeight: Int
        val targetGravity: Int
        if (doublePageReading &&
            bounds != null &&
            bounds.width > 0 &&
            bounds.height > 0 &&
            baseDisplayWidth > 0 &&
            baseDisplayHeight > 0
        ) {
            val widthScale = baseDisplayWidth.toFloat() / bounds.width.toFloat()
            val heightScale = baseDisplayHeight.toFloat() / bounds.height.toFloat()
            val scale = minOf(widthScale, heightScale)
            targetWidth = (bounds.width * scale).roundToInt().coerceAtLeast(1)
            targetHeight = (bounds.height * scale).roundToInt().coerceAtLeast(1)
            targetGravity = readerPageContentGravity(
                readingDirection,
                position,
                doublePageReading = true
            )
        } else {
            targetWidth = FrameLayout.LayoutParams.MATCH_PARENT
            targetHeight = FrameLayout.LayoutParams.MATCH_PARENT
            targetGravity = Gravity.CENTER
        }

        if (layoutParams.width != targetWidth ||
            layoutParams.height != targetHeight ||
            layoutParams.gravity != targetGravity
        ) {
            layoutParams.width = targetWidth
            layoutParams.height = targetHeight
            layoutParams.gravity = targetGravity
            imageView.layoutParams = layoutParams
        }
    }

    // Pin before binding and release only once the view drains and recycles its decoder.
    private fun bindCachedPage(position: Int, pin: Boolean): Boolean = synchronized(cacheLock) {
        if (!cachedPositions.remove(position)) return@synchronized false
        val file = pageFiles[position]
        if (!file.isFile || file.length() <= 0L) return@synchronized false
        cachedPositions.add(position)
        if (pin) pinnedPositions[position] = (pinnedPositions[position] ?: 0) + 1
        true
    }

    private fun releaseCachedPage(position: Int) {
        synchronized(cacheLock) {
            val count = checkNotNull(pinnedPositions[position])
            if (count == 1) pinnedPositions.remove(position)
            else pinnedPositions[position] = count - 1
        }
        scheduleCacheTrim()
    }

    private fun scheduleCacheTrim() {
        if (closed || synchronized(cacheLock) { cachedPositions.size <= MAX_CACHED_PAGES } ||
            !cacheTrimQueued.compareAndSet(false, true)
        ) return

        try {
            extractExecutor.execute(ExtractTask(PRIORITY_TRIM, -1, taskSequence.getAndIncrement()) {
                cacheTrimQueued.set(false)
                trimPreparedCache()
            })
        } catch (_: RejectedExecutionException) {
            cacheTrimQueued.set(false)
        }
    }

    private fun trimPreparedCache() {
        val candidates = synchronized(cacheLock) {
            if (closed || cachedPositions.size <= MAX_CACHED_PAGES) return
            cachedPositions.filterNot { it in visibleCachePositions || it in pinnedPositions }
        }
        for (position in candidates) {
            val exclusive = cacheUseLease.withExclusiveUsage {
                synchronized(cacheLock) {
                    if (!closed && cachedPositions.size > MAX_CACHED_PAGES &&
                        position in cachedPositions && position !in visibleCachePositions &&
                        position !in pinnedPositions
                    ) {
                        val file = pageFiles[position]
                        ComicArchive.discardPreparedImageFile(file)
                        if (!file.isFile) cachedPositions.remove(position)
                    }
                }
            }
            if (!exclusive || synchronized(cacheLock) { closed || cachedPositions.size <= MAX_CACHED_PAGES }) return
        }
    }

    private fun submitExtraction(position: Int, priority: Int) {
        if (closed ||
            position !in entryNames.indices ||
            position !in pageFiles.indices ||
            synchronized(cacheLock) { position in cachedPositions } ||
            position in failedPositions ||
            position in retryablePositions
        ) {
            return
        }
        val wasAlreadyLoading = !loadingPositions.add(position)
        if (wasAlreadyLoading && !promoteQueuedExtraction(position, priority)) {
            return
        }

        val task = ExtractTask(
            priority = priority,
            position = position,
            sequence = taskSequence.getAndIncrement()
        ) {
            extractPage(position)
        }
        runCatching {
            extractExecutor.execute(task)
        }.onFailure {
            loadingPositions.remove(position)
            markExtractionFailed(position)
        }
    }

    private fun promoteQueuedExtraction(position: Int, priority: Int): Boolean {
        val queue = extractExecutor.queue
        val queuedTask = queue.toList()
            .filterIsInstance<ExtractTask>()
            .firstOrNull { it.position == position }
            ?: return false

        if (queuedTask.priority >= priority) {
            return false
        }

        return if (queue.remove(queuedTask)) {
            queuedTask.cancelled = true
            true
        } else {
            false
        }
    }

    private fun extractPage(position: Int) {
        var extractionFailed = false
        try {
            if (closed || position !in entryNames.indices || position !in pageFiles.indices) {
                return
            }

            val extractedFile = preparedExtractor()?.extract(position, entryNames[position])

            if (closed) {
                return
            }

            if (extractedFile != null && extractedFile.isFile && extractedFile.length() > 0L) {
                ComicArchive.preparedImageDisplayBounds(extractedFile)?.let { bounds ->
                    pageBounds[position] = bounds
                }
                synchronized(cacheLock) {
                    cachedPositions.remove(position)
                    cachedPositions.add(position)
                }
                notifyPageFileChanged(position, ready = true)
            } else {
                extractionFailed = true
            }
        } catch (throwable: Throwable) {
            extractionFailed = true
            if (throwable is OutOfMemoryError) {
                Log.w(READER_ADAPTER_LOG_TAG, "prepared page extraction OOM position=$position")
                System.gc()
            } else {
                failureLog.warn(
                    READER_ADAPTER_LOG_TAG,
                    "prepared page extraction failed position=$position",
                    throwable
                )
            }
        } finally {
            // Record the failure before allowing another normal preload to enqueue the page.
            val notifyFailure = extractionFailed && !closed && retryablePositions.add(position)
            loadingPositions.remove(position)
            if (notifyFailure) notifyPageFileChanged(position, ready = false)
        }
        trimPreparedCache()
    }

    private fun markExtractionFailed(position: Int) {
        if (!closed && retryablePositions.add(position)) {
            notifyPageFileChanged(position, ready = false)
        }
    }

    private fun markPageFailed(position: Int) {
        if (!closed && failedPositions.add(position)) {
            notifyPageFileChanged(position, ready = false)
        }
    }

    private fun notifyPageFileChanged(position: Int, ready: Boolean) {
        mainHandler.post {
            if (closed || position !in entryNames.indices) {
                return@post
            }

            if (recyclerView.isComputingLayout) {
                mainHandler.postDelayed({ notifyPageFileChanged(position, ready) }, UI_REFRESH_RETRY_MS)
                return@post
            }

            val adapterPosition = positionMapper.adapterPositionForSourcePosition(position)
            if (adapterPosition >= 0) {
                notifyItemChanged(adapterPosition)
            }
            if (ready) onPageReady(position)
        }
    }

    private fun preparedExtractor(): ComicArchive.PreparedImageExtractor? {
        extractor?.let { return it }
        return synchronized(this) {
            extractor ?: runCatching {
                ComicArchive.openPreparedImageExtractor(archiveFile, preparedCacheDir)
            }.getOrNull().also { createdExtractor ->
                extractor = createdExtractor
            }
        }
    }

    private fun orderedNearPositions(
        firstVisible: Int,
        lastVisible: Int,
        movingForward: Boolean,
        isFastScroll: Boolean,
        isIdle: Boolean
    ): List<Int> = preparedReaderNearbyPositions(
        firstVisible = firstVisible,
        lastVisible = lastVisible,
        entryCount = entryNames.size,
        movingForward = movingForward,
        beforeCount = if (isIdle) IDLE_PREPARE_BEFORE_COUNT else NORMAL_PREPARE_BEFORE_COUNT,
        afterCount = when {
            isFastScroll -> FAST_PREPARE_FORWARD_COUNT
            isIdle -> IDLE_PREPARE_FORWARD_COUNT
            else -> NORMAL_PREPARE_FORWARD_COUNT
        }
    )

    private fun isHorizontalReading(): Boolean {
        return readingDirection == AppSettings.READING_DIRECTION_RIGHT_TO_LEFT ||
            readingDirection == AppSettings.READING_DIRECTION_LEFT_TO_RIGHT
    }

    private class ExtractTask(
        val priority: Int,
        val position: Int,
        private val sequence: Long,
        private val block: () -> Unit
    ) : Runnable, Comparable<ExtractTask> {

        @Volatile
        var cancelled = false

        override fun run() {
            if (!cancelled) {
                block()
            }
        }

        override fun compareTo(other: ExtractTask): Int {
            val priorityComparison = other.priority.compareTo(priority)
            if (priorityComparison != 0) {
                return priorityComparison
            }
            return sequence.compareTo(other.sequence)
        }
    }

    internal class ReaderTapFrameLayout(context: Context) : FrameLayout(context) {
        var onReaderTap: (() -> Unit)? = null
        var retryLabel: TextView? = null
        private var tappingRetryLabel = false

        private val tapDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean {
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    performClick()
                    return true
                }
            }
        )

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                tappingRetryLabel = retryLabel?.let { label ->
                    label.isShown && label.isClickable &&
                        event.x >= label.left && event.x < label.right &&
                        event.y >= label.top && event.y < label.bottom
                } == true
            }
            if (!tappingRetryLabel) tapDetector.onTouchEvent(event)
            return super.dispatchTouchEvent(event)
        }

        override fun performClick(): Boolean {
            super.performClick()
            onReaderTap?.invoke()
            return true
        }
    }

    internal class PageViewHolder(
        val container: ReaderTapFrameLayout,
        val imageView: ReaderSubsamplingImageView,
        val statusText: TextView
    ) : RecyclerView.ViewHolder(container) {
        var boundFilePath: String? = null
    }

    companion object {
        private const val ESTIMATED_READER_PAGE_HEIGHT_RATIO = 1.45f
        private const val MIN_READER_PAGE_HEIGHT = 320
        private const val PRIORITY_VISIBLE = 100
        private const val PRIORITY_NEAR = 60
        private const val PRIORITY_TRIM = 0
        private const val MAX_CACHED_PAGES = 32
        private const val NORMAL_PREPARE_BEFORE_COUNT = 1
        private const val NORMAL_PREPARE_FORWARD_COUNT = 8
        private const val FAST_PREPARE_FORWARD_COUNT = 14
        private const val IDLE_PREPARE_BEFORE_COUNT = 3
        private const val IDLE_PREPARE_FORWARD_COUNT = 18
        private const val UI_REFRESH_RETRY_MS = 48L
        private const val PREPARED_READER_CLOSE_WAIT_TIMEOUT_MS = 8_000L
        private const val READER_ADAPTER_LOG_TAG = "ComicLabReader"
    }
}

package com.example.comiclab.ui.browser

import android.content.Context
import android.content.res.ColorStateList
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.get
import androidx.core.view.doOnNextLayout
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.OrientationHelper
import androidx.recyclerview.widget.RecyclerView
import com.example.comiclab.ComicArchive
import com.example.comiclab.R
import com.example.comiclab.core.concurrent.BoundedKeyedTaskQueue
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.ebook.EbookReaderProgressMapper
import com.example.comiclab.ebook.ReaderFileDetector
import com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget
import com.example.comiclab.ui.browser.panels.captureOrdinaryDirectoryTarget
import com.example.comiclab.ui.common.RoundedPopupMenu
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

internal enum class HomeBookSection {
    HERO,
    RECENT,
    FAVORITES
}

internal enum class HomeBookAction {
    HISTORY_RESUME,
    FAVORITE_OPEN,
    PREVIEW,
    LOCATE
}

internal sealed interface HomeBookProgress {
    data object Hidden : HomeBookProgress
    data object MissingNasCache : HomeBookProgress
    data class MangaPages(val readPages: Int, val totalPages: Int) : HomeBookProgress
    data class EbookPercent(val sliderProgress: Int, val sliderMax: Int) : HomeBookProgress
}

internal data class HomeBookEntry(
    val file: File,
    val title: String,
    val timestamp: Long,
    val target: PrivacyAccessGuard.OrdinaryBookRemovalTarget,
    val domain: PrivacyAccessGuard.OrdinaryBookDomain,
    val versionKey: String,
    val progress: HomeBookProgress
)

internal data class HomePathEntry(
    val item: FavoritePathStore.Item,
    val target: PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget
)

/**
 * 首页独立内容视图与数据绑定控制器。
 *
 * 负责以只读方式投影普通域的历史、收藏漫画与本地收藏路径，协调后台合并刷新、
 * 分绑定隔离封面加载、普通域操作菜单及纵横滚动位置保留。
 */
internal class HomeContent(
    private val context: Context,
    private val rootView: View,
    private val snapshotExecutor: ExecutorService,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun isActive(): Boolean
        fun isNasFeatureEnabled(): Boolean
        fun onOpenBook(entry: HomeBookEntry, action: HomeBookAction)
        fun onOpenFavoritePath(entry: HomePathEntry)
        fun onOpenAllHistory(ordinaryItems: List<ReadingHistoryStore.Item>)
        fun onOpenAllFavorites(ordinaryItems: List<FavoriteComicStore.Item>)
        fun onOpenAllPaths(ordinaryItems: List<FavoritePathStore.Item>)
        fun onBrowseLocal()
        fun onBrowseNas()
        fun onRequestStoragePermission()
        fun onOrdinaryDataChanged() {}
    }

    private sealed interface SectionData<out T> {
        data class Success<T>(val items: List<T>) : SectionData<T>
        data object Failure : SectionData<Nothing>
    }

    private data class SnapshotResult(
        val generation: Int,
        val hasStoragePermission: Boolean,
        val historyData: SectionData<HistoryProjection>,
        val favoriteData: SectionData<FavoriteProjection>,
        val pathData: SectionData<HomePathEntry>
    ) {
        // 读取失败时保留对应的重试入口。
        val isEmpty = listOf(historyData, favoriteData, pathData).all {
            it is SectionData.Success && it.items.isEmpty()
        }
    }

    private data class HistoryProjection(
        val item: ReadingHistoryStore.Item,
        val entry: HomeBookEntry
    )

    private data class FavoriteProjection(
        val item: FavoriteComicStore.Item,
        val entry: HomeBookEntry
    )

    private class RunningSnapshot(
        val generation: Int,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var future: Future<*>? = null
    )

    private data class HorizontalScrollAnchor(
        val position: Int,
        val offset: Int
    )

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val coverCache = object : LruCache<String, Bitmap>(COVER_CACHE_SIZE) {
        // Charge larger banner images against the same thumbnail budget.
        override fun sizeOf(key: String, value: Bitmap): Int {
            val unit = HOME_COVER_MAX_SIZE * HOME_COVER_MAX_SIZE * 4
            return (value.byteCount + unit - 1) / unit
        }
    }
    private val pageCounts = object : LruCache<String, Int>(COVER_CACHE_SIZE) {}
    private val failedCovers = mutableSetOf<String>()
    // 仅主线程维护。同一封面只解码一次，直到结果交付前都可加入或撤销绑定。
    private val pendingCovers = mutableMapOf<String, MutableMap<ImageView, (Bitmap?, Int?) -> Unit>>()
    private var coverTasks: BoundedKeyedTaskQueue? = null

    private val scrollRoot: NestedScrollView = rootView.findViewById(R.id.homeContentRoot)
    private val sections: LinearLayout = rootView.findViewById(R.id.layoutHomeSections)
    private val firstBook: ImageView = rootView.findViewById(R.id.imgHomeFirstBook)
    private class Illustration(val requestedWidth: Int, val bitmap: Bitmap)
    private var illustration: Illustration? = null
    private val shelves = listOf<View>(
        rootView.findViewById(R.id.cardHomeRecent),
        rootView.findViewById(R.id.cardHomeFavorites),
        rootView.findViewById(R.id.cardHomePaths)
    )
    private val btnGrantPermission: Button = rootView.findViewById(R.id.btnHomeGrantPermission)

    private val layoutHeroContent: View = rootView.findViewById(R.id.layoutHomeHeroContent)
    private val imgHeroCover: ImageView = rootView.findViewById(R.id.imgHomeHeroCover)
    private val tvHeroTitle: TextView = rootView.findViewById(R.id.tvHomeHeroTitle)
    private val tvHeroMeta: TextView = rootView.findViewById(R.id.tvHomeHeroMeta)
    private val tvHeroProgressText: TextView = rootView.findViewById(R.id.tvHomeHeroProgressText)
    private val progressHero: ProgressBar = rootView.findViewById(R.id.progressHomeHero)
    private val btnHeroContinue: Button = rootView.findViewById(R.id.btnHomeHeroContinue)
    private val layoutHeroEmpty: View = rootView.findViewById(R.id.layoutHomeHeroEmpty)
    private val btnHeroBrowseLocal: Button = rootView.findViewById(R.id.btnHomeHeroBrowseLocal)
    private val btnHeroBrowseNas: Button = rootView.findViewById(R.id.btnHomeHeroBrowseNas)
    private val layoutHeroError: View = rootView.findViewById(R.id.layoutHomeHeroError)
    private val btnHeroRetry: Button = rootView.findViewById(R.id.btnHomeHeroRetry)

    private val btnRecentAll: View = rootView.findViewById(R.id.btnHomeRecentAll)
    private val listRecent: RecyclerView = rootView.findViewById(R.id.listHomeRecent)
    private val tvRecentEmpty: View = rootView.findViewById(R.id.tvHomeRecentEmpty)
    private val layoutRecentError: View = rootView.findViewById(R.id.layoutHomeRecentError)
    private val btnRecentRetry: Button = rootView.findViewById(R.id.btnHomeRecentRetry)

    private val btnFavoritesAll: View = rootView.findViewById(R.id.btnHomeFavoritesAll)
    private val listFavorites: RecyclerView = rootView.findViewById(R.id.listHomeFavorites)
    private val tvFavoritesEmpty: View = rootView.findViewById(R.id.tvHomeFavoritesEmptyMessage)
    private val layoutFavoritesError: View = rootView.findViewById(R.id.layoutHomeFavoritesError)
    private val btnFavoritesRetry: Button = rootView.findViewById(R.id.btnHomeFavoritesRetry)

    private val btnPathsAll: View = rootView.findViewById(R.id.btnHomePathsAll)
    private val listPaths: RecyclerView = rootView.findViewById(R.id.listHomePaths)
    private val pathsAdapter = PathAdapter()
    private val pathsLayoutManager = GridLayoutManager(context, 1, RecyclerView.HORIZONTAL, false)
    private val tvPathsEmpty: View = rootView.findViewById(R.id.tvHomePathsEmpty)
    private val layoutPathsError: View = rootView.findViewById(R.id.layoutHomePathsError)
    private val btnPathsRetry: Button = rootView.findViewById(R.id.btnHomePathsRetry)

    private val recentLayoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
    private val favoritesLayoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
    private val recentAdapter = HomeBookShelfAdapter(HomeBookSection.RECENT)
    private val favoritesAdapter = HomeBookShelfAdapter(HomeBookSection.FAVORITES)

    private var isShowing = false
    private var displayedForCapture = false
    private var destroyed = false
    private var listenersRegistered = false
    private var displayGeneration = 0
    private var currentEpoch = PrivacySessionManager.sessionEpoch
    private var runningSnapshot: RunningSnapshot? = null
    private var pendingRefresh = false
    private var activeContextMenu: PopupWindow? = null

    private var hasStoragePermission = Environment.isExternalStorageManager()
    private var heroEntry: HomeBookEntry? = null
    private var historySectionData: SectionData<HistoryProjection> = SectionData.Success(emptyList())
    private var favoriteSectionData: SectionData<FavoriteProjection> = SectionData.Success(emptyList())
    private var pathSectionData: SectionData<HomePathEntry> = SectionData.Success(emptyList())

    private var savedVerticalScrollY = 0
    private var savedRecentAnchor: HorizontalScrollAnchor? = null
    private var savedPathsAnchor: HorizontalScrollAnchor? = null
    private var savedFavoritesAnchor: HorizontalScrollAnchor? = null

    private val scheduledRefresh = Runnable {
        if (!destroyed && isShowing && callbacks.isActive()) {
            requestRefresh()
        }
    }

    private val progressListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (destroyed || !isShowing || !callbacks.isActive()) return@OnSharedPreferenceChangeListener
        mainHandler.removeCallbacks(scheduledRefresh)
        mainHandler.post(scheduledRefresh)
    }

    init {
        // 大字体下允许按钮按可用宽度缩至 14dp，小字体保留 XML 的 14sp～16sp。
        val minPx = (14 * context.resources.displayMetrics.density).roundToInt()
        if (btnHeroContinue.autoSizeMinTextSize > minPx) {
            btnHeroContinue.setAutoSizeTextTypeUniformWithConfiguration(
                minPx, btnHeroContinue.autoSizeMaxTextSize, 1, TypedValue.COMPLEX_UNIT_PX
            )
        }
        // 按父容器可用宽度判断，避免按钮自身宽度随箭头显隐反复变化。
        with(btnHeroContinue) {
            val arrow = compoundDrawablesRelative[2]
            val minPaint = Paint(paint).apply { textSize = autoSizeMinTextSize.toFloat() }
            val widthWithArrow = minPaint.measureText(text.toString()) + paddingStart + paddingEnd +
                compoundDrawablePadding + (arrow?.intrinsicWidth ?: 0)
            (parent as View).addOnLayoutChangeListener { row, _, _, _, _, _, _, _, _ ->
                val end = if (row.width - row.paddingLeft - row.paddingRight >= widthWithArrow) arrow else null
                if (compoundDrawablesRelative[2] !== end) setCompoundDrawablesRelative(null, null, end, null)
            }
        }
        listRecent.layoutManager = recentLayoutManager
        listRecent.adapter = recentAdapter
        listFavorites.layoutManager = favoritesLayoutManager
        listFavorites.adapter = favoritesAdapter
        listPaths.layoutManager = pathsLayoutManager
        listPaths.adapter = pathsAdapter
        listPaths.itemAnimator = null
        listPaths.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val width = right - left
            if (width > 0 && width != oldRight - oldLeft) {
                // 等本轮布局结束再按新宽度绑定，避免重排请求被当前布局吞掉。
                listPaths.post {
                    if (!destroyed && listPaths.width == width && pathsAdapter.itemCount > 0) {
                        pathsAdapter.notifyItemRangeChanged(0, pathsAdapter.itemCount)
                    }
                }
            }
        }
        setAllActionEnabled(btnRecentAll, false)
        setAllActionEnabled(btnFavoritesAll, false)
        setAllActionEnabled(btnPathsAll, false)

        btnGrantPermission.setOnClickListener {
            if (!isOperational() || !btnGrantPermission.isVisible || Environment.isExternalStorageManager()) return@setOnClickListener
            callbacks.onRequestStoragePermission()
        }
        btnHeroBrowseLocal.setOnClickListener {
            if (!isOperational()) return@setOnClickListener
            callbacks.onBrowseLocal()
        }
        btnHeroBrowseNas.setOnClickListener {
            if (!isOperational()) return@setOnClickListener
            callbacks.onBrowseNas()
        }

        val retryAction = View.OnClickListener {
            if (!isOperational()) return@OnClickListener
            requestRefresh()
        }
        btnHeroRetry.setOnClickListener(retryAction)
        btnRecentRetry.setOnClickListener(retryAction)
        btnFavoritesRetry.setOnClickListener(retryAction)
        btnPathsRetry.setOnClickListener(retryAction)

        btnRecentAll.setOnClickListener {
            if (!isOperational()) return@setOnClickListener
            val items = (historySectionData as? SectionData.Success)?.items?.map { it.item } ?: return@setOnClickListener
            callbacks.onOpenAllHistory(items)
        }
        btnFavoritesAll.setOnClickListener {
            if (!isOperational()) return@setOnClickListener
            val items = (favoriteSectionData as? SectionData.Success)?.items?.map { it.item } ?: return@setOnClickListener
            callbacks.onOpenAllFavorites(items)
        }
        btnPathsAll.setOnClickListener {
            if (!isOperational()) return@setOnClickListener
            val items = (pathSectionData as? SectionData.Success)?.items?.map { it.item } ?: return@setOnClickListener
            callbacks.onOpenAllPaths(items)
        }
    }

    fun onShow() {
        if (destroyed) return
        isShowing = true
        currentEpoch = PrivacySessionManager.sessionEpoch
        ensureCoverQueue()
        registerProgressListeners()
        requestRefresh()
    }

    fun onHide() {
        if (!isShowing && activeContextMenu == null && runningSnapshot == null) {
            unregisterProgressListeners()
            return
        }
        captureScrollAnchors()
        concealInternal(clearAnchors = false, keepShelves = true)
        isShowing = false
    }

    fun onStop() {
        if (!isShowing && activeContextMenu == null && runningSnapshot == null &&
            recentAdapter.itemCount == 0 && favoritesAdapter.itemCount == 0 && pathsAdapter.itemCount == 0
        ) {
            unregisterProgressListeners()
            return
        }
        captureScrollAnchors()
        concealInternal(clearAnchors = false)
        isShowing = false
    }

    fun requestRefresh() {
        if (destroyed || !isShowing || !callbacks.isActive()) return
        currentEpoch = PrivacySessionManager.sessionEpoch
        if (runningSnapshot != null) {
            pendingRefresh = true
            return
        }
        startSnapshotLoad(displayGeneration)
    }

    fun invalidateAndConceal() {
        if (destroyed) return
        captureScrollAnchors()
        concealInternal(clearAnchors = false)
        if (isShowing && callbacks.isActive()) {
            registerProgressListeners()
            requestRefresh()
        }
    }

    fun onPermissionStateChanged() {
        if (destroyed) return
        invalidateAndConceal()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        isShowing = false
        concealInternal(clearAnchors = true)
    }

    private fun isOperational(): Boolean = !destroyed && isShowing && callbacks.isActive()

    private fun registerProgressListeners() {
        if (listenersRegistered || destroyed) return
        listenersRegistered = true
        ReaderProgressStore.registerChangeListener(context, progressListener)
        EbookProgressStore.registerChangeListener(context, progressListener)
    }

    private fun unregisterProgressListeners() {
        if (!listenersRegistered) return
        listenersRegistered = false
        ReaderProgressStore.unregisterChangeListener(context, progressListener)
        EbookProgressStore.unregisterChangeListener(context, progressListener)
    }

    private fun ensureCoverQueue(): BoundedKeyedTaskQueue {
        val current = coverTasks
        if (current != null) return current
        return BoundedKeyedTaskQueue(COVER_THREAD_COUNT).also { coverTasks = it }
    }

    private fun concealInternal(clearAnchors: Boolean, keepShelves: Boolean = false) {
        displayedForCapture = false
        displayGeneration++
        pendingRefresh = false
        cancelRunningSnapshot()
        unregisterProgressListeners()
        mainHandler.removeCallbacksAndMessages(null)
        dismissContextMenu()
        coverTasks?.close()
        coverTasks = null
        pendingCovers.clear()
        coverCache.evictAll()
        pageCounts.evictAll()
        failedCovers.clear()
        clearDisplayedContent(clearAnchors, keepShelves)
    }

    private fun cancelRunningSnapshot() {
        val running = runningSnapshot ?: return
        runningSnapshot = null
        running.cancelled.set(true)
        running.future?.cancel(false)
    }

    private fun clearHeroBinding() {
        heroEntry = null
        cancelCoverBind(imgHeroCover)
        layoutHeroContent.visibility = View.GONE
        layoutHeroContent.contentDescription = null
        layoutHeroContent.setOnClickListener(null)
        layoutHeroContent.setOnLongClickListener(null)
        btnHeroContinue.contentDescription = null
        btnHeroContinue.setOnClickListener(null)
        btnHeroContinue.setOnLongClickListener(null)
        tvHeroTitle.text = ""
        tvHeroMeta.text = ""
        tvHeroProgressText.text = ""
        tvHeroProgressText.visibility = View.GONE
        hideFileReadingProgressBar(progressHero)
    }

    private fun clearDisplayedContent(clearAnchors: Boolean, keepShelves: Boolean) {
        historySectionData = SectionData.Success(emptyList())
        favoriteSectionData = SectionData.Success(emptyList())
        pathSectionData = SectionData.Success(emptyList())

        clearHeroBinding()
        illustration = null
        firstBook.setImageDrawable(null)
        firstBook.isVisible = false
        shelves.forEach { it.visibility = if (keepShelves && it.isVisible) View.INVISIBLE else View.GONE }
        layoutHeroEmpty.visibility = View.GONE
        layoutHeroError.visibility = View.GONE

        // Tab changes hide the rows until a fresh, permission-checked snapshot arrives.
        if (!keepShelves) {
            recentAdapter.submitEntries(emptyList())
            favoritesAdapter.submitEntries(emptyList())
            pathsAdapter.submitEntries(emptyList())
            // 隐藏列表可能不再布局，重新挂载原适配器以立即回收旧卡片。
            listRecent.adapter = recentAdapter
            listFavorites.adapter = favoritesAdapter
            listPaths.adapter = pathsAdapter
            listRecent.visibility = View.GONE
            listFavorites.visibility = View.GONE
            listPaths.visibility = View.GONE
        }
        tvRecentEmpty.visibility = View.GONE
        layoutRecentError.visibility = View.GONE
        tvFavoritesEmpty.visibility = View.GONE
        layoutFavoritesError.visibility = View.GONE

        tvPathsEmpty.visibility = View.GONE
        layoutPathsError.visibility = View.GONE

        btnRecentAll.isEnabled = false
        btnFavoritesAll.isEnabled = false
        btnPathsAll.isEnabled = false
        btnGrantPermission.isVisible = false
        btnHeroBrowseLocal.isVisible = false
        btnHeroBrowseNas.isVisible = false

        if (clearAnchors) {
            savedVerticalScrollY = 0
            savedRecentAnchor = null
            savedFavoritesAnchor = null
            savedPathsAnchor = null
        }
    }

    private fun dismissContextMenu() {
        activeContextMenu?.dismiss()
        activeContextMenu = null
    }

    private fun startSnapshotLoad(generation: Int) {
        val snapshot = RunningSnapshot(generation = generation)
        runningSnapshot = snapshot
        val cancelFlag = snapshot.cancelled
        val emptyWidth = firstBook.maxWidth
        val heroWidth = (rootView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels) / 2
        val cachedIllustration = illustration
        try {
            snapshot.future = snapshotExecutor.submit {
                val result = try {
                    loadSnapshotInBackground(generation, cancelFlag)
                } catch (_: Exception) {
                    SnapshotResult(
                        generation = generation,
                        hasStoragePermission = Environment.isExternalStorageManager(),
                        historyData = SectionData.Failure,
                        favoriteData = SectionData.Failure,
                        pathData = SectionData.Failure
                    )
                }
                if (cancelFlag.get()) return@submit
                val hero = (result.historyData as? SectionData.Success)?.items?.firstOrNull()?.entry
                val width = when {
                    result.isEmpty -> emptyWidth
                    hero != null && ReaderFileDetector.isEbook(hero.file) -> heroWidth
                    else -> 0
                }
                // 解码不放大原图，高密度屏幕下位图可能小于请求宽度。
                val image = if (width > 0) {
                    cachedIllustration?.takeIf { it.requestedWidth == width }
                        ?: decodeIllustration(width)?.let { Illustration(width, it) }
                } else null
                if (cancelFlag.get()) return@submit
                mainHandler.post {
                    onSnapshotLoaded(snapshot, result, image)
                }
            }
        } catch (_: RejectedExecutionException) {
            if (runningSnapshot === snapshot) {
                runningSnapshot = null
            }
        }
    }

    private fun decodeIllustration(width: Int): Bitmap? = runCatching {
        val source = ImageDecoder.createSource(appContext.resources, R.drawable.home_first_book)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            if (info.size.width > width) decoder.setTargetSize(width, width)
        }
    }.getOrNull()

    private fun onSnapshotLoaded(snapshot: RunningSnapshot, result: SnapshotResult, image: Illustration?) {
        if (runningSnapshot !== snapshot) return
        runningSnapshot = null
        val shouldRefetch = pendingRefresh
        pendingRefresh = false

        val canApply = !destroyed &&
            isShowing &&
            callbacks.isActive() &&
            !snapshot.cancelled.get() &&
            result.generation == displayGeneration &&
            currentEpoch == PrivacySessionManager.sessionEpoch
        if (canApply) {
            if (displayedForCapture) {
                captureScrollAnchors()
            }
            if (hasStoragePermission != result.hasStoragePermission) {
                recentAdapter.submitEntries(emptyList())
                favoritesAdapter.submitEntries(emptyList())
                pathsAdapter.submitEntries(emptyList())
            }
            hasStoragePermission = result.hasStoragePermission
            historySectionData = result.historyData
            favoriteSectionData = result.favoriteData
            pathSectionData = result.pathData
            illustration = image
            renderAllSections(result.isEmpty)
        }

        if (shouldRefetch && !destroyed && isShowing && callbacks.isActive() && runningSnapshot == null) {
            startSnapshotLoad(displayGeneration)
        }
    }

    private fun loadSnapshotInBackground(
        generation: Int,
        cancelled: AtomicBoolean
    ): SnapshotResult {
        val permitted = Environment.isExternalStorageManager()
        if (cancelled.get()) {
            return cancelledSnapshotPlaceholder(generation, permitted)
        }

        val rawHistory = ReadingHistoryStore.itemsOrNull(appContext) {
            PrivacyAccessGuard.isOrdinaryBookPath(appContext, it)
        }
        val historyData = if (rawHistory == null) {
            SectionData.Failure
        } else {
            val projections = rawHistory.mapNotNull { item ->
                if (cancelled.get()) return cancelledSnapshotPlaceholder(generation, permitted)
                buildBookEntry(item.file, item.lastReadAt)?.let { entry ->
                    HistoryProjection(item, entry)
                }
            }
            SectionData.Success(projections)
        }

        if (cancelled.get()) return cancelledSnapshotPlaceholder(generation, permitted)

        val rawFavorites = FavoriteComicStore.itemsOrNull(appContext) {
            PrivacyAccessGuard.isOrdinaryBookPath(appContext, it)
        }
        val favoriteData = if (rawFavorites == null) {
            SectionData.Failure
        } else {
            val projections = rawFavorites.mapNotNull { item ->
                if (cancelled.get()) return cancelledSnapshotPlaceholder(generation, permitted)
                buildBookEntry(item.file, item.addedAt)?.let { entry ->
                    FavoriteProjection(item, entry)
                }
            }
            SectionData.Success(projections)
        }

        if (cancelled.get()) return cancelledSnapshotPlaceholder(generation, permitted)

        val rawPaths = FavoritePathStore.itemsOrNull(appContext) {
            PrivacyAccessGuard.isOrdinaryLocalDirectoryPath(appContext, it)
        }
        val pathData = if (rawPaths == null) {
            SectionData.Failure
        } else {
            val paths = rawPaths.mapNotNull { item ->
                if (cancelled.get()) return cancelledSnapshotPlaceholder(generation, permitted)
                captureOrdinaryDirectoryTarget(appContext, item.directory)?.let { target ->
                    HomePathEntry(item, target)
                }
            }
            SectionData.Success(paths)
        }

        return SnapshotResult(
            generation = generation,
            hasStoragePermission = permitted,
            historyData = historyData,
            favoriteData = favoriteData,
            pathData = pathData
        )
    }

    private fun cancelledSnapshotPlaceholder(generation: Int, permitted: Boolean): SnapshotResult =
        SnapshotResult(
            generation = generation,
            hasStoragePermission = permitted,
            historyData = SectionData.Success(emptyList()),
            favoriteData = SectionData.Success(emptyList()),
            pathData = SectionData.Success(emptyList())
        )

    private fun buildBookEntry(file: File, timestamp: Long): HomeBookEntry? {
        val target = captureOrdinaryBookTarget(appContext, file) ?: return null
        val domain = if (NasCachedArchiveStore.isCacheFile(appContext, file)) {
            PrivacyAccessGuard.OrdinaryBookDomain.NAS_CACHE
        } else {
            PrivacyAccessGuard.OrdinaryBookDomain.LOCAL
        }
        val versionKey = when (target) {
            is PrivacyAccessGuard.OrdinaryBookRemovalTarget.MissingNasCache ->
                "missing:${file.absolutePath}"
            is PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile ->
                "${file.absolutePath}:${target.fileVersion.modifiedAt}:${target.fileVersion.fileSize}"
        }
        val cachedPages = if (target is PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile) {
            pageCounts.get(versionKey) ?: 0
        } else {
            0
        }
        val progress = readBookProgress(
            file = file,
            target = target,
            domain = domain,
            fallbackMangaTotalPages = cachedPages
        )
        return HomeBookEntry(
            file = file,
            title = stripTrailingExtension(file),
            timestamp = timestamp,
            target = target,
            domain = domain,
            versionKey = versionKey,
            progress = progress
        )
    }

    private fun readBookProgress(
        file: File,
        target: PrivacyAccessGuard.OrdinaryBookRemovalTarget,
        domain: PrivacyAccessGuard.OrdinaryBookDomain,
        fallbackMangaTotalPages: Int
    ): HomeBookProgress {
        if (target is PrivacyAccessGuard.OrdinaryBookRemovalTarget.MissingNasCache) {
            return HomeBookProgress.MissingNasCache
        }
        if (ReaderFileDetector.isEbook(file)) {
            val slider = runCatching { EbookProgressStore.savedSliderProgress(appContext, file) }.getOrNull()
            return if (slider != null && slider > 0) {
                HomeBookProgress.EbookPercent(
                    sliderProgress = slider.coerceAtMost(EbookReaderProgressMapper.SLIDER_MAX),
                    sliderMax = EbookReaderProgressMapper.SLIDER_MAX
                )
            } else {
                HomeBookProgress.Hidden
            }
        }

        if (domain == PrivacyAccessGuard.OrdinaryBookDomain.NAS_CACHE) {
            val hasExactSaved = runCatching {
                ReaderProgressStore.hasSavedReadingProgress(appContext, file)
            }.getOrNull() ?: return HomeBookProgress.Hidden
            if (!hasExactSaved) return HomeBookProgress.Hidden
        }

        val total = runCatching { ReaderProgressStore.savedTotalPageCount(appContext, file) }.getOrNull()
            ?: fallbackMangaTotalPages
        if (total <= 0) return HomeBookProgress.Hidden

        val read = runCatching {
            ReaderProgressStore.savedReadingPageCount(appContext, file, total)
        }.getOrNull() ?: return HomeBookProgress.Hidden
        if (read <= 0) return HomeBookProgress.Hidden

        return HomeBookProgress.MangaPages(readPages = read.coerceAtMost(total), totalPages = total)
    }

    private fun stripTrailingExtension(file: File): String {
        val withoutExt = file.nameWithoutExtension
        return if (withoutExt.isNotBlank()) withoutExt else file.name
    }

    private fun renderAllSections(empty: Boolean) {
        ensureCoverQueue()
        btnGrantPermission.isVisible = !hasStoragePermission
        shelves.forEach { it.visibility = if (empty) View.GONE else View.VISIBLE }
        sections.gravity = if (empty) Gravity.CENTER_VERTICAL else Gravity.TOP
        firstBook.isVisible = empty && illustration != null
        if (firstBook.isVisible) firstBook.setImageBitmap(illustration?.bitmap) else firstBook.setImageDrawable(null)
        renderHistorySections()
        renderFavoritesSection()
        renderPathsSection()
        restoreScrollAnchors()
        displayedForCapture = true
    }

    private fun renderHistorySections() {
        val state = historySectionData
        val showBrowse = state is SectionData.Success && state.items.isEmpty()
        layoutHeroEmpty.isVisible = showBrowse
        btnHeroBrowseLocal.isVisible = showBrowse
        btnHeroBrowseNas.isVisible = showBrowse && callbacks.isNasFeatureEnabled()
        when (state) {
            SectionData.Failure -> {
                clearHeroBinding()
                layoutHeroError.visibility = View.VISIBLE

                recentAdapter.submitEntries(emptyList())
                listRecent.visibility = View.GONE
                tvRecentEmpty.visibility = View.GONE
                layoutRecentError.visibility = View.VISIBLE
                setAllActionEnabled(btnRecentAll, false)
            }

            is SectionData.Success -> {
                val entries = state.items.map { it.entry }
                val first = entries.firstOrNull()
                if (first == null) {
                    clearHeroBinding()
                    layoutHeroError.visibility = View.GONE

                    recentAdapter.submitEntries(emptyList())
                    listRecent.visibility = View.GONE
                    layoutRecentError.visibility = View.GONE
                    tvRecentEmpty.visibility = View.VISIBLE
                    setAllActionEnabled(btnRecentAll, true)
                } else {
                    bindHeroEntry(first)
                    val remaining = entries.drop(1)
                    recentAdapter.submitEntries(remaining)
                    layoutRecentError.visibility = View.GONE
                    if (remaining.isEmpty()) {
                        listRecent.visibility = View.GONE
                        tvRecentEmpty.visibility = View.VISIBLE
                    } else {
                        tvRecentEmpty.visibility = View.GONE
                        listRecent.visibility = View.VISIBLE
                    }
                    setAllActionEnabled(btnRecentAll, true)
                }
            }
        }
    }

    private fun bindHeroEntry(entry: HomeBookEntry) {
        heroEntry = entry
        layoutHeroError.visibility = View.GONE
        layoutHeroContent.visibility = View.VISIBLE

        tvHeroTitle.text = entry.title

        val generation = displayGeneration
        val epoch = currentEpoch
        val onResumeClick = View.OnClickListener {
            dispatchBookClick(entry, HomeBookAction.HISTORY_RESUME, generation, epoch)
        }
        layoutHeroContent.setOnClickListener(onResumeClick)
        btnHeroContinue.setOnClickListener(onResumeClick)

        val onLongClick = View.OnLongClickListener { anchor ->
            showBookContextMenu(anchor, HomeBookSection.HERO, entry, generation, epoch)
            true
        }
        layoutHeroContent.setOnLongClickListener(onLongClick)
        btnHeroContinue.setOnLongClickListener(onLongClick)

        applyHeroProgressAndAccessibility(entry)
        bindCoverImage(
            imageView = imgHeroCover,
            entry = entry,
            generation = generation,
            epoch = epoch,
            onDecodedPageCount = { resolvedTotal, _ ->
                val currentHero = heroEntry ?: return@bindCoverImage
                if (currentHero.versionKey == entry.versionKey &&
                    currentHero.progress is HomeBookProgress.Hidden &&
                    resolvedTotal > 0
                ) {
                    val refreshedProgress = readBookProgress(
                        file = currentHero.file,
                        target = currentHero.target,
                        domain = currentHero.domain,
                        fallbackMangaTotalPages = resolvedTotal
                    )
                    if (refreshedProgress != HomeBookProgress.Hidden) {
                        val updatedEntry = currentHero.copy(progress = refreshedProgress)
                        heroEntry = updatedEntry
                        applyHeroProgressAndAccessibility(updatedEntry)
                    }
                }
            }
        )
    }

    private fun applyHeroProgressAndAccessibility(entry: HomeBookEntry) {
        val notice = if (entry.progress is HomeBookProgress.MissingNasCache) {
            context.getString(R.string.home_nas_cache_redownload)
        } else null
        tvHeroMeta.text = notice
        tvHeroMeta.visibility = if (notice == null) View.GONE else View.VISIBLE
        val progressLabel = bindProgressViews(entry.progress, progressHero, tvHeroProgressText)
        layoutHeroContent.contentDescription = (notice ?: progressLabel)?.let {
            context.getString(R.string.home_a11y_book_summary, entry.title, it)
        } ?: entry.title
        btnHeroContinue.contentDescription =
            context.getString(R.string.home_a11y_continue_reading_book, entry.title)
    }

    private fun renderFavoritesSection() {
        when (val state = favoriteSectionData) {
            SectionData.Failure -> {
                favoritesAdapter.submitEntries(emptyList())
                listFavorites.visibility = View.GONE
                tvFavoritesEmpty.visibility = View.GONE
                layoutFavoritesError.visibility = View.VISIBLE
                setAllActionEnabled(btnFavoritesAll, false)
            }

            is SectionData.Success -> {
                val entries = state.items.map { it.entry }
                favoritesAdapter.submitEntries(entries)
                layoutFavoritesError.visibility = View.GONE
                if (entries.isEmpty()) {
                    listFavorites.visibility = View.GONE
                    tvFavoritesEmpty.visibility = View.VISIBLE
                } else {
                    tvFavoritesEmpty.visibility = View.GONE
                    listFavorites.visibility = View.VISIBLE
                }
                setAllActionEnabled(btnFavoritesAll, true)
            }
        }
    }

    private fun renderPathsSection() {
        val entries = (pathSectionData as? SectionData.Success)?.items
        pathsAdapter.submitEntries(entries.orEmpty())
        listPaths.visibility = if (entries.isNullOrEmpty()) View.GONE else View.VISIBLE
        tvPathsEmpty.visibility = if (entries != null && entries.isEmpty()) View.VISIBLE else View.GONE
        layoutPathsError.visibility = if (entries == null) View.VISIBLE else View.GONE
        setAllActionEnabled(btnPathsAll, entries != null)
    }

    private class PathHolder(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.tvHomePathName)
        val meta: TextView = view.findViewById(R.id.tvHomePathMeta)
    }

    private inner class PathAdapter : RecyclerView.Adapter<PathHolder>() {
        private val gap = context.resources.getDimensionPixelSize(R.dimen.space_sm)
        private var entries = emptyList<HomePathEntry>()
        private var duplicateNames = emptySet<String>()

        private var boundEpoch = currentEpoch

        fun submitEntries(items: List<HomePathEntry>) {
            if (boundEpoch == currentEpoch && entries == items) return
            boundEpoch = currentEpoch
            entries = items
            pathsLayoutManager.spanCount = if (items.size > 2) 2 else 1
            duplicateNames = items.groupingBy { it.item.directory.name }.eachCount().filterValues { it > 1 }.keys
            notifyDataSetChanged()
        }

        override fun getItemCount() = entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PathHolder {
            val card = LayoutInflater.from(parent.context).inflate(R.layout.item_home_path, parent, false)
            // 按两行文字的自然高度预留空间，放大字体时单行和同名目录仍对齐。
            val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            card.measure(unspecified, unspecified)
            card.minimumHeight = card.measuredHeight
            val holder = PathHolder(card)
            // 空卡片宽度已包含图标和间距，另给目录名预留一个全宽字和省略号。
            card.minimumWidth = card.measuredWidth + (holder.name.textSize * 2).roundToInt()
            return holder
        }

        override fun onBindViewHolder(holder: PathHolder, position: Int) {
            val rows = pathsLayoutManager.spanCount
            val width = pathsLayoutManager.width
            val params = holder.itemView.layoutParams as RecyclerView.LayoutParams
            // 超过两列时留出 24dp 的下一列预览，少量目录铺满可用宽度。
            val column = position / rows
            val extra = if (itemCount > 4) gap + context.resources.getDimensionPixelSize(R.dimen.space_xl) else 0
            val available = (width - gap - extra).coerceAtLeast(2)
            params.width = when {
                itemCount == 1 -> width
                column % 2 == 0 -> (available + 1) / 2
                else -> available / 2
            }.coerceAtLeast(holder.itemView.minimumWidth).coerceAtMost(width)
            params.marginEnd = if (column == (itemCount - 1) / rows) 0 else gap
            params.topMargin = if (rows == 2 && position % 2 == 1) gap / 2 else 0
            params.bottomMargin = if (rows == 2 && position % 2 == 0) gap - gap / 2 else 0
            params.resolveLayoutDirection(pathsLayoutManager.layoutDirection)
            bindPathSlot(holder, entries[position], duplicateNames)
        }

        override fun onViewRecycled(holder: PathHolder) {
            holder.itemView.setOnClickListener(null)
            holder.itemView.setOnLongClickListener(null)
            holder.itemView.contentDescription = null
            holder.name.text = ""
            holder.meta.text = ""
        }
    }

    private fun bindPathSlot(
        holder: PathHolder,
        entry: HomePathEntry,
        duplicateNames: Set<String>
    ) {
        val dirName = entry.item.directory.name
        val displayName = dirName.ifBlank { entry.item.directory.absolutePath }
        val localLabel = context.getString(R.string.home_source_local)
        val parentName = entry.item.directory.parentFile?.name?.takeIf { dirName in duplicateNames && it.isNotBlank() }
        val metaText = if (parentName != null) {
            context.getString(R.string.home_hero_meta_two, localLabel, parentName)
        } else {
            localLabel
        }
        holder.name.text = displayName
        holder.meta.text = parentName
        holder.meta.isVisible = parentName != null
        holder.itemView.contentDescription = context.getString(R.string.home_a11y_folder_summary, displayName, metaText)

        val epoch = currentEpoch
        holder.itemView.setOnClickListener {
            if (!isOperational() || !displayedForCapture || epoch != PrivacySessionManager.sessionEpoch ||
                holder.bindingAdapterPosition == RecyclerView.NO_POSITION
            ) {
                return@setOnClickListener
            }
            if (PrivacyAccessGuard.verifyOrdinaryDirectoryForRemoval(context, entry.target)) {
                callbacks.onOpenFavoritePath(entry)
            } else {
                Toast.makeText(context, R.string.home_item_removed_retry, Toast.LENGTH_SHORT).show()
                requestRefresh()
            }
        }
        holder.itemView.setOnLongClickListener { anchor ->
            if (!isOperational() || !displayedForCapture || epoch != PrivacySessionManager.sessionEpoch ||
                holder.bindingAdapterPosition == RecyclerView.NO_POSITION
            ) {
                return@setOnLongClickListener true
            }
            showPathContextMenu(anchor, entry, displayGeneration, epoch)
            true
        }
    }

    private fun setAllActionEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.alpha = if (enabled) 1f else DISABLED_ACTION_ALPHA
    }

    private fun buildShelfMetaText(entry: HomeBookEntry): String {
        if (entry.progress is HomeBookProgress.MissingNasCache) {
            return context.getString(R.string.home_nas_cache_redownload)
        }
        val sourceLabel = when (entry.domain) {
            PrivacyAccessGuard.OrdinaryBookDomain.NAS_CACHE -> context.getString(R.string.source_nas)
            PrivacyAccessGuard.OrdinaryBookDomain.LOCAL -> context.getString(R.string.home_source_local)
        }
        return when (val progress = entry.progress) {
            is HomeBookProgress.MangaPages ->
                context.getString(R.string.home_progress_pages, progress.readPages, progress.totalPages)
            is HomeBookProgress.EbookPercent -> {
                val percent = (progress.sliderProgress * 100f / progress.sliderMax).roundToInt()
                context.getString(R.string.home_progress_percent, percent)
            }
            HomeBookProgress.Hidden, HomeBookProgress.MissingNasCache -> sourceLabel
        }
    }

    private fun bindProgressViews(
        progress: HomeBookProgress,
        progressBar: ProgressBar,
        progressTextView: TextView?
    ): String? {
        progressBar.visibility = View.GONE
        progressBar.max = 1
        progressBar.progress = 0
        progressBar.contentDescription = null
        applyReadingProgressBarTint(progressBar, completed = false)
        progressTextView?.visibility = View.GONE
        progressTextView?.text = ""

        return when (progress) {
            HomeBookProgress.Hidden, HomeBookProgress.MissingNasCache -> null
            is HomeBookProgress.MangaPages -> {
                val label = context.getString(
                    R.string.home_progress_pages,
                    progress.readPages,
                    progress.totalPages
                )
                progressBar.max = progress.totalPages
                progressBar.progress = progress.readPages
                progressBar.contentDescription = label
                applyReadingProgressBarTint(
                    progressBar,
                    completed = progress.totalPages > 0 && progress.readPages >= progress.totalPages
                )
                progressBar.visibility = View.VISIBLE
                progressTextView?.text = label
                progressTextView?.visibility = View.VISIBLE
                label
            }

            is HomeBookProgress.EbookPercent -> {
                val percent = (progress.sliderProgress * 100f / progress.sliderMax).roundToInt()
                val label = context.getString(R.string.home_progress_percent, percent)
                progressBar.max = progress.sliderMax
                progressBar.progress = progress.sliderProgress
                progressBar.contentDescription = label
                applyReadingProgressBarTint(
                    progressBar,
                    completed = progress.sliderMax > 0 && progress.sliderProgress >= progress.sliderMax
                )
                progressBar.visibility = View.VISIBLE
                progressTextView?.text = label
                progressTextView?.visibility = View.VISIBLE
                label
            }
        }
    }

    private fun isEntryActionValid(entry: HomeBookEntry, generation: Int, epoch: Long): Boolean {
        if (!isOperational()) return false
        if (generation != displayGeneration || epoch != PrivacySessionManager.sessionEpoch) return false
        return PrivacyAccessGuard.verifyOrdinaryBookForRemoval(context, entry.target)
    }

    private fun dispatchBookClick(
        entry: HomeBookEntry,
        action: HomeBookAction,
        generation: Int,
        epoch: Long
    ) {
        if (!isOperational()) return
        if (isEntryActionValid(entry, generation, epoch)) {
            callbacks.onOpenBook(entry, action)
        } else if (generation == displayGeneration && epoch == PrivacySessionManager.sessionEpoch) {
            Toast.makeText(context, R.string.home_item_removed_retry, Toast.LENGTH_SHORT).show()
            requestRefresh()
        }
    }

    private fun showBookContextMenu(
        anchor: View,
        section: HomeBookSection,
        entry: HomeBookEntry,
        generation: Int,
        epoch: Long
    ) {
        if (!isEntryActionValid(entry, generation, epoch)) {
            if (isOperational() && generation == displayGeneration && epoch == PrivacySessionManager.sessionEpoch) {
                Toast.makeText(context, R.string.home_item_removed_retry, Toast.LENGTH_SHORT).show()
                requestRefresh()
            }
            return
        }
        dismissContextMenu()
        val removeLabel = when (section) {
            HomeBookSection.HERO, HomeBookSection.RECENT -> context.getString(R.string.home_menu_remove_history)
            HomeBookSection.FAVORITES -> context.getString(R.string.home_menu_remove_favorite)
        }
        activeContextMenu = RoundedPopupMenu.show(
            context = context,
            anchor = anchor,
            widthDp = CONTEXT_MENU_WIDTH_DP,
            items = listOf(
                RoundedPopupMenu.Item(context.getString(R.string.reader_preview)) {
                    activeContextMenu = null
                    dispatchBookClick(entry, HomeBookAction.PREVIEW, generation, epoch)
                },
                RoundedPopupMenu.Item(context.getString(R.string.jump_to_path)) {
                    activeContextMenu = null
                    dispatchBookClick(entry, HomeBookAction.LOCATE, generation, epoch)
                },
                RoundedPopupMenu.Item(removeLabel) {
                    activeContextMenu = null
                    removeEntryFromSection(section, entry, generation, epoch)
                }
            )
        )
    }

    private fun removeEntryFromSection(
        section: HomeBookSection,
        entry: HomeBookEntry,
        generation: Int,
        epoch: Long
    ) {
        if (!isOperational()) return
        if (generation != displayGeneration || epoch != PrivacySessionManager.sessionEpoch) return
        if (!PrivacyAccessGuard.verifyOrdinaryBookForRemoval(context, entry.target)) {
            Toast.makeText(context, R.string.home_item_removed_retry, Toast.LENGTH_SHORT).show()
            requestRefresh()
            return
        }

        val targetPath = entry.file.absolutePath
        when (section) {
            HomeBookSection.HERO, HomeBookSection.RECENT -> {
                if (!ReadingHistoryStore.removeOrdinaryItem(context, entry.target, entry.timestamp)) {
                    Toast.makeText(context, R.string.home_remove_failed, Toast.LENGTH_SHORT).show()
                    requestRefresh()
                    return
                }
                val remaining = ReadingHistoryStore.itemsOrNull(context) { it.absolutePath == targetPath }
                if (remaining == null) {
                    Toast.makeText(context, R.string.reading_history_read_failed, Toast.LENGTH_SHORT).show()
                    historySectionData = SectionData.Failure
                    renderHistorySections()
                    requestRefresh()
                    return
                }
                val stillPresent = remaining.any {
                    it.file.absolutePath == targetPath && it.lastReadAt == entry.timestamp
                }
                if (stillPresent) {
                    Toast.makeText(context, R.string.home_remove_failed, Toast.LENGTH_SHORT).show()
                    requestRefresh()
                    return
                }
            }

            HomeBookSection.FAVORITES -> {
                if (!FavoriteComicStore.removeOrdinaryItem(context, entry.target, entry.timestamp)) {
                    Toast.makeText(context, R.string.home_remove_failed, Toast.LENGTH_SHORT).show()
                    requestRefresh()
                    return
                }
                val remaining = FavoriteComicStore.itemsOrNull(context) { it.absolutePath == targetPath }
                if (remaining == null) {
                    Toast.makeText(context, R.string.favorite_comics_read_failed, Toast.LENGTH_SHORT).show()
                    favoriteSectionData = SectionData.Failure
                    renderFavoritesSection()
                    requestRefresh()
                    return
                }
                val stillPresent = remaining.any {
                    it.file.absolutePath == targetPath && it.addedAt == entry.timestamp
                }
                if (stillPresent) {
                    Toast.makeText(context, R.string.home_remove_failed, Toast.LENGTH_SHORT).show()
                    requestRefresh()
                    return
                }
            }
        }

        callbacks.onOrdinaryDataChanged()
        requestRefresh()
    }

    private fun showPathContextMenu(
        anchor: View,
        entry: HomePathEntry,
        generation: Int,
        epoch: Long
    ) {
        if (!isOperational() || !displayedForCapture ||
            generation != displayGeneration || epoch != PrivacySessionManager.sessionEpoch
        ) {
            return
        }
        if (!PrivacyAccessGuard.verifyOrdinaryDirectoryForRemoval(context, entry.target)) {
            Toast.makeText(context, R.string.home_item_removed_retry, Toast.LENGTH_SHORT).show()
            requestRefresh()
            return
        }
        dismissContextMenu()
        activeContextMenu = RoundedPopupMenu.show(
            context = context,
            anchor = anchor,
            widthDp = CONTEXT_MENU_WIDTH_DP,
            items = listOf(
                RoundedPopupMenu.Item(context.getString(R.string.home_menu_remove_favorite)) {
                    activeContextMenu = null
                    removeFavoritePath(entry, generation, epoch)
                }
            )
        )
    }

    private fun removeFavoritePath(
        entry: HomePathEntry,
        generation: Int,
        epoch: Long
    ) {
        if (!isOperational()) return
        if (generation != displayGeneration || epoch != PrivacySessionManager.sessionEpoch) return
        if (!PrivacyAccessGuard.verifyOrdinaryDirectoryForRemoval(context, entry.target)) {
            Toast.makeText(context, R.string.home_item_removed_retry, Toast.LENGTH_SHORT).show()
            requestRefresh()
            return
        }

        val targetPath = entry.item.directory.absolutePath
        if (!FavoritePathStore.removeOrdinaryItem(context, entry.target, entry.item.addedAt)) {
            Toast.makeText(context, R.string.home_remove_failed, Toast.LENGTH_SHORT).show()
            requestRefresh()
            return
        }
        val remaining = FavoritePathStore.itemsOrNull(context) { it.absolutePath == targetPath }
        if (remaining == null) {
            Toast.makeText(context, R.string.favorite_paths_read_failed, Toast.LENGTH_SHORT).show()
            pathSectionData = SectionData.Failure
            renderPathsSection()
            requestRefresh()
            return
        }
        val stillPresent = remaining.any {
            it.directory.absolutePath == targetPath && it.addedAt == entry.item.addedAt
        }
        if (stillPresent) {
            Toast.makeText(context, R.string.home_remove_failed, Toast.LENGTH_SHORT).show()
            requestRefresh()
            return
        }

        callbacks.onOrdinaryDataChanged()
        requestRefresh()
    }

    private fun cancelCoverBind(imageView: ImageView) {
        val previousKey = imageView.tag as? String
        if (previousKey != null) {
            imageView.tag = null
            pendingCovers[previousKey]?.let { bindings ->
                bindings.remove(imageView)
                if (bindings.isEmpty() && coverTasks?.cancelQueued(previousKey) == true) {
                    pendingCovers.remove(previousKey)
                }
            }
        }
        setCoverPlaceholder(imageView)
    }

    private fun setCoverPlaceholder(imageView: ImageView) {
        imageView.background = null
        if (imageView === imgHeroCover) {
            layoutHeroContent.backgroundTintList = null
            imageView.foreground = null
        }
        imageView.contentDescription = null
        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageView.imageTintList = AppCompatResources.getColorStateList(context, R.color.comiclab_icon)
        imageView.setImageResource(R.drawable.png_press_package_icon)
    }

    private fun showCover(imageView: ImageView, cover: Bitmap) {
        imageView.imageTintList = null
        imageView.scaleType = ImageView.ScaleType.CENTER_CROP
        imageView.setImageBitmap(cover)
        if (imageView !== imgHeroCover) return

        // A small sample from the existing thumbnail keeps the text side opaque in both themes.
        val base = context.getColor(R.color.home_tint)
        val tint = if (cover.config == Bitmap.Config.HARDWARE) base else {
            ColorUtils.blendARGB(base, cover[cover.width / 4, cover.height / 2], 0.1f)
        }
        val color = ColorUtils.setAlphaComponent(tint, 255)
        layoutHeroContent.backgroundTintList = ColorStateList.valueOf(color)
        imageView.foreground = GradientDrawable().apply {
            orientation = if (context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                GradientDrawable.Orientation.RIGHT_LEFT
            } else GradientDrawable.Orientation.LEFT_RIGHT
            setColors(intArrayOf(color, ColorUtils.setAlphaComponent(color, 0)), floatArrayOf(0f, 0.38f))
        }
    }

    private fun bindCoverImage(
        imageView: ImageView,
        entry: HomeBookEntry,
        generation: Int,
        epoch: Long,
        ebookCover: TextView? = null,
        onDecodedPageCount: (Int, Boolean) -> Unit
    ) {
        cancelCoverBind(imageView)
        ebookCover?.visibility = View.GONE
        ebookCover?.text = ""
        if (entry.target is PrivacyAccessGuard.OrdinaryBookRemovalTarget.MissingNasCache) {
            return
        }
        if (ReaderFileDetector.isEbook(entry.file)) {
            if (ebookCover == null) {
                imageView.imageTintList = null
                imageView.scaleType = ImageView.ScaleType.FIT_CENTER
                illustration?.let { imageView.setImageBitmap(it.bitmap) }
            } else {
                ebookCover.visibility = View.VISIBLE
                ebookCover.text = entry.title
                imageView.setImageDrawable(null)
                val color = when (Math.floorMod(entry.title.hashCode(), 3)) {
                    0 -> R.color.home_book_pine
                    1 -> R.color.home_book_dusk
                    else -> R.color.home_book_ocean
                }
                imageView.setBackgroundColor(context.getColor(color))
            }
            return
        }

        val versionKey = entry.versionKey
        val maxSize = if (imageView === imgHeroCover) HERO_COVER_MAX_SIZE else HOME_COVER_MAX_SIZE
        val coverKey = "$maxSize|$versionKey"
        val requestKey = "$generation|$epoch|$coverKey"
        imageView.tag = requestKey

        fun isCurrentBinding() = isOperational() && generation == displayGeneration &&
            epoch == PrivacySessionManager.sessionEpoch && imageView.tag == requestKey

        fun invalidateCover() {
            if (!isCurrentBinding()) return
            imageView.tag = null
            setCoverPlaceholder(imageView)
            mainHandler.removeCallbacks(scheduledRefresh)
            mainHandler.post(scheduledRefresh)
        }

        val cachedCover = coverCache.get(coverKey)
        val cachedPages = pageCounts.get(versionKey)
        if (cachedCover != null) {
            if (!isEntryActionValid(entry, generation, epoch)) {
                invalidateCover()
                return
            }
            showCover(imageView, cachedCover)
            if (cachedPages != null) {
                onDecodedPageCount(cachedPages, true)
                return
            }
        } else if (coverKey in failedCovers && cachedPages != null) {
            onDecodedPageCount(cachedPages, false)
            return
        }

        val deliver: (Bitmap?, Int?) -> Unit = { cover, count ->
            if (count == null) {
                invalidateCover()
            } else if (isCurrentBinding()) {
                if (cover != null) showCover(imageView, cover) else setCoverPlaceholder(imageView)
                onDecodedPageCount(count, cover != null)
            }
        }
        pendingCovers[requestKey]?.let {
            it[imageView] = deliver
            return
        }
        val bindings = mutableMapOf(imageView to deliver)
        pendingCovers[requestKey] = bindings
        ensureCoverQueue().executeCancellable(
            key = requestKey,
            onRejected = { pendingCovers.remove(requestKey) }
        ) { isActive ->
            fun postResult(cover: Bitmap?, count: Int?) {
                mainHandler.post {
                    if (pendingCovers[requestKey] !== bindings) return@post
                    pendingCovers.remove(requestKey)
                    if (!isOperational() || generation != displayGeneration || epoch != PrivacySessionManager.sessionEpoch ||
                        bindings.keys.none { it.tag == requestKey }
                    ) return@post
                    if (count == null || !PrivacyAccessGuard.verifyOrdinaryBookForRemoval(context, entry.target)) {
                        bindings.values.forEach { it(null, null) }
                        return@post
                    }
                    // 与隐私清理在主线程串行执行，防止旧任务在清空后回写。
                    pageCounts.put(versionKey, count)
                    if (cover != null) coverCache.put(coverKey, cover) else failedCovers.add(coverKey)
                    bindings.values.forEach { it(cover, count) }
                }
            }
            if (destroyed || !isShowing || !isActive()) return@executeCancellable
            if (!PrivacyAccessGuard.verifyOrdinaryBookForRemoval(appContext, entry.target)) {
                postResult(null, null)
                return@executeCancellable
            }
            val entries = runCatching { ComicArchive.imageEntries(entry.file) }.getOrDefault(emptyList())
            if (destroyed || !isShowing || !isActive()) return@executeCancellable
            val cover = entries.firstOrNull()?.let { entryName ->
                runCatching {
                    ComicArchive.decodeImage(entry.file, entryName, maxSize, appContext.cacheDir)
                }.getOrNull()
            }
            if (destroyed || !isShowing || !isActive()) return@executeCancellable
            if (PrivacyAccessGuard.verifyOrdinaryBookForRemoval(appContext, entry.target)) {
                postResult(cover, entries.size)
            } else {
                postResult(null, null)
            }
        }
    }

    private fun captureScrollAnchors() {
        if (!displayedForCapture) return
        savedVerticalScrollY = scrollRoot.scrollY
        if (recentAdapter.itemCount > 0 && listRecent.isVisible) {
            captureHorizontalAnchor(recentLayoutManager)?.let { savedRecentAnchor = it }
        }
        if (favoritesAdapter.itemCount > 0 && listFavorites.isVisible) {
            captureHorizontalAnchor(favoritesLayoutManager)?.let { savedFavoritesAnchor = it }
        }
        if (pathsAdapter.itemCount > 0 && listPaths.isVisible) {
            captureHorizontalAnchor(pathsLayoutManager)?.let { savedPathsAnchor = it }
        }
    }

    private fun captureHorizontalAnchor(layoutManager: LinearLayoutManager): HorizontalScrollAnchor? {
        val pos = layoutManager.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION) return null
        val firstView = layoutManager.findViewByPosition(pos) ?: return null
        val axis = OrientationHelper.createHorizontalHelper(layoutManager)
        // Match scrollToPositionWithOffset's start edge, including item margins.
        val offset = if (layoutManager.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            axis.endAfterPadding - axis.getDecoratedEnd(firstView)
        } else {
            axis.getDecoratedStart(firstView) - axis.startAfterPadding
        }
        return HorizontalScrollAnchor(pos, offset)
    }

    private fun restoreScrollAnchors() {
        val targetY = savedVerticalScrollY.coerceAtLeast(0)
        scrollRoot.scrollTo(0, targetY)
        if (targetY > 0) {
            scrollRoot.post {
                if (!destroyed && isShowing) {
                    scrollRoot.scrollTo(0, targetY)
                }
            }
            scrollRoot.doOnNextLayout {
                if (!destroyed && isShowing) {
                    scrollRoot.scrollTo(0, targetY)
                }
            }
            scrollRoot.doOnPreDraw {
                if (!destroyed && isShowing) {
                    scrollRoot.scrollTo(0, targetY)
                }
            }
        }
        restoreHorizontalAnchor(recentLayoutManager, savedRecentAnchor, recentAdapter.itemCount)
        restoreHorizontalAnchor(pathsLayoutManager, savedPathsAnchor, pathsAdapter.itemCount)
        restoreHorizontalAnchor(favoritesLayoutManager, savedFavoritesAnchor, favoritesAdapter.itemCount)
    }

    private fun restoreHorizontalAnchor(
        layoutManager: LinearLayoutManager,
        anchor: HorizontalScrollAnchor?,
        itemCount: Int
    ) {
        if (anchor == null || itemCount <= 0 || captureHorizontalAnchor(layoutManager) == anchor) return
        val safePos = anchor.position.coerceIn(0, itemCount - 1)
        val safeOffset = if (anchor.position < itemCount) anchor.offset else 0
        layoutManager.scrollToPositionWithOffset(safePos, safeOffset)
    }

    private inner class HomeBookShelfAdapter(
        private val section: HomeBookSection
    ) : RecyclerView.Adapter<HomeBookShelfAdapter.BookViewHolder>() {

        private val entries = mutableListOf<HomeBookEntry>()
        private val nextBindingId = AtomicInteger(0)
        private var boundGeneration = displayGeneration
        private var boundEpoch = currentEpoch

        private val unfinishedCovers = mutableSetOf<Int>()

        fun submitEntries(newEntries: List<HomeBookEntry>) {
            // Cancelled or failed covers need a full bind even when the book list is identical.
            if (boundGeneration != displayGeneration && boundEpoch == currentEpoch &&
                unfinishedCovers.isEmpty() && newEntries == entries
            ) {
                boundGeneration = displayGeneration
                return
            }
            unfinishedCovers.clear()
            entries.clear()
            entries.addAll(newEntries)
            boundGeneration = displayGeneration
            boundEpoch = currentEpoch
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BookViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_home_book, parent, false)
            return BookViewHolder(view, nextBindingId.incrementAndGet())
        }

        override fun getItemCount(): Int = entries.size

        override fun onViewRecycled(holder: BookViewHolder) {
            unfinishedCovers.remove(holder.bindingId)
            cancelCoverBind(holder.imgCover)
            holder.tvTitle.text = ""
            holder.tvMeta.text = ""
            holder.ebookCover.text = ""
            holder.progress.tag = null
            holder.progress.visibility = View.GONE
            holder.progress.max = 1
            holder.progress.progress = 0
            holder.progress.contentDescription = null
            applyReadingProgressBarTint(holder.progress, completed = false)
            holder.itemView.setOnClickListener(null)
            holder.itemView.setOnLongClickListener(null)
            holder.itemView.contentDescription = null
            super.onViewRecycled(holder)
        }

        override fun onBindViewHolder(holder: BookViewHolder, position: Int) {
            val entry = entries[position]
            val bindGen = boundGeneration
            val bindEpoch = boundEpoch
            holder.tvTitle.text = entry.title
            val metaText = buildShelfMetaText(entry)
            holder.tvMeta.maxLines = if (entry.progress is HomeBookProgress.MissingNasCache) 2 else 1
            holder.tvMeta.text = metaText
            applyItemProgressAndA11y(holder, entry, metaText)

            val clickAction = when (section) {
                HomeBookSection.HERO, HomeBookSection.RECENT -> HomeBookAction.HISTORY_RESUME
                HomeBookSection.FAVORITES -> HomeBookAction.FAVORITE_OPEN
            }
            holder.itemView.setOnClickListener {
                val idx = holder.bindingAdapterPosition
                val current = entries.getOrNull(idx) ?: return@setOnClickListener
                dispatchBookClick(current, clickAction, boundGeneration, bindEpoch)
            }
            holder.itemView.setOnLongClickListener { anchor ->
                val idx = holder.bindingAdapterPosition
                val current = entries.getOrNull(idx) ?: return@setOnLongClickListener true
                showBookContextMenu(anchor, section, current, boundGeneration, bindEpoch)
                true
            }

            if (entry.target is PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile &&
                !ReaderFileDetector.isEbook(entry.file)
            ) {
                unfinishedCovers.add(holder.bindingId)
            } else {
                unfinishedCovers.remove(holder.bindingId)
            }
            bindCoverImage(
                imageView = holder.imgCover,
                ebookCover = holder.ebookCover,
                entry = entry,
                generation = bindGen,
                epoch = bindEpoch,
                onDecodedPageCount = { resolvedTotal, hasCover ->
                    if (hasCover) unfinishedCovers.remove(holder.bindingId)
                    val idx = holder.bindingAdapterPosition
                    if (idx in entries.indices &&
                        entries[idx].versionKey == entry.versionKey &&
                        entries[idx].progress is HomeBookProgress.Hidden &&
                        resolvedTotal > 0
                    ) {
                        val refreshed = readBookProgress(
                            file = entry.file,
                            target = entry.target,
                            domain = entry.domain,
                            fallbackMangaTotalPages = resolvedTotal
                        )
                        if (refreshed != HomeBookProgress.Hidden) {
                            val updated = entries[idx].copy(progress = refreshed)
                            entries[idx] = updated
                            val updatedMeta = buildShelfMetaText(updated)
                            holder.tvMeta.text = updatedMeta
                            applyItemProgressAndA11y(holder, updated, updatedMeta)
                        }
                    }
                }
            )
        }

        private fun applyItemProgressAndA11y(
            holder: BookViewHolder,
            entry: HomeBookEntry,
            metaText: String
        ) {
            val progressLabel = bindProgressViews(entry.progress, holder.progress, null)
            val details = if (progressLabel != null && !metaText.contains(progressLabel)) {
                "$metaText, $progressLabel"
            } else {
                metaText
            }
            holder.itemView.contentDescription =
                context.getString(R.string.home_a11y_book_summary, entry.title, details)
        }

        inner class BookViewHolder(itemView: View, val bindingId: Int) : RecyclerView.ViewHolder(itemView) {
            val imgCover: ImageView = itemView.findViewById(R.id.imgHomeBookCover)
            val ebookCover: TextView = itemView.findViewById(R.id.tvHomeEbookCover)
            val progress: ProgressBar = itemView.findViewById(R.id.progressHomeBook)
            val tvTitle: TextView = itemView.findViewById(R.id.tvHomeBookTitle)
            val tvMeta: TextView = itemView.findViewById(R.id.tvHomeBookMeta)
        }
    }

    companion object {
        private const val COVER_CACHE_SIZE = 40
        private const val HOME_COVER_MAX_SIZE = 256
        private const val HERO_COVER_MAX_SIZE = 300
        private const val COVER_THREAD_COUNT = 2
        private const val CONTEXT_MENU_WIDTH_DP = 148
        private const val DISABLED_ACTION_ALPHA = 0.4f
    }
}

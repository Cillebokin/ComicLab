package com.example.comiclab.ui.browser

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.comiclab.ui.browser.bookcase.AbsListViewScrollStateTracker
import com.example.comiclab.AppSettings
import com.example.comiclab.ui.browser.bookcase.BookcaseRowViewTypes
import com.example.comiclab.core.concurrent.BoundedKeyedTaskQueue
import com.example.comiclab.ComicArchive
import com.example.comiclab.core.diagnostics.ComicLabPerformance
import com.example.comiclab.CommonFunc
import com.example.comiclab.core.settings.AppSettingsStore
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.ui.browser.bookcase.MangaCollectionCoverAdapter
import com.example.comiclab.ui.browser.bookcase.MangaCollectionCoverClickHandler
import com.example.comiclab.ui.browser.bookcase.MangaCollectionCoverLoadTracker
import com.example.comiclab.ui.browser.bookcase.MangaCollectionCoverPlanner
import com.example.comiclab.ui.browser.bookcase.MangaCollectionCoverRecyclerView
import com.example.comiclab.ui.browser.bookcase.MangaCollectionCoverScrollState
import com.example.comiclab.ui.browser.bookcase.MangaCollectionCoverSource
import com.example.comiclab.R
import com.example.comiclab.ebook.ReaderFileDetector
import com.example.comiclab.ui.browser.bookcase.hasActiveCollectionCoverInteraction
import com.example.comiclab.ui.browser.model.FileItem
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class FileListAdapter(
    context: Context,
    private val items: MutableList<FileItem>,
    private val onCollectionCoverClick: ((File) -> Unit)? = null,
    private val onDirectoryLongClick: ((File) -> Unit)? = null,
    private val onDirectoryChildCountRequested: ((File) -> Unit)? = null,
    private val canShowCollectionSource: (File) -> Boolean = { true }
) : ArrayAdapter<FileItem>(context, 0, items) {

    private val archiveCoverCache = object : LruCache<String, Bitmap>(ARCHIVE_COVER_CACHE_SIZE) {}
    private val archivePageCounts = object : LruCache<String, Int>(ARCHIVE_COVER_CACHE_SIZE) {}
    private val collectionSourceCache = object : LruCache<String, List<MangaCollectionCoverSource>>(ARCHIVE_COVER_CACHE_SIZE) {}
    private val collectionScrollState = MangaCollectionCoverScrollState()
    private val collectionCoverLoadTracker = MangaCollectionCoverLoadTracker<ImageView>()
    private val listScrollState = AbsListViewScrollStateTracker()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var attachedListView: AbsListView? = null
    internal var searchHighlightPath: String? = null
    private val refreshProgress = Runnable {
        if (closed) return@Runnable
        val listView = attachedListView
        if (listView != null && listView.isAttachedToWindow) {
            notifyDataSetChangedWhenIdle(listView)
        } else {
            notifyDataSetChanged()
        }
    }
    private val progressListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (!closed && AppSettings.isShowFileReadingProgressEnabled(context)) {
            mainHandler.removeCallbacks(refreshProgress)
            mainHandler.post(refreshProgress)
        }
    }
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!closed && (key == null || key == AppSettingsStore.KEY_SHOW_FILE_READING_PROGRESS)) {
            mainHandler.removeCallbacks(refreshProgress)
            mainHandler.post(refreshProgress)
        }
    }
    private val refreshFavorites = Runnable {
        if (closed) return@Runnable
        val latestComics = FavoriteComicStore.storedFilePaths(context)
        val latestDirectories = FavoritePathStore.storedDirectoryPaths(context)
        if (latestComics == favoriteComicPaths && latestDirectories == favoriteDirectoryPaths) {
            return@Runnable
        }
        val listView = attachedListView
        if (listView != null && listView.isAttachedToWindow) {
            notifyDataSetChangedWhenIdle(listView)
        } else {
            favoriteComicPaths = latestComics
            favoriteDirectoryPaths = latestDirectories
            super.notifyDataSetChanged()
        }
    }
    private val favoriteListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (!closed) {
            mainHandler.removeCallbacks(refreshFavorites)
            mainHandler.post(refreshFavorites)
        }
    }
    private val loadingArchiveCovers = Collections.synchronizedSet(mutableSetOf<String>())
    private val failedArchiveCovers = Collections.synchronizedSet(mutableSetOf<String>())
    private val collectionSourceRequestIds = ConcurrentHashMap<String, Long>()
    private val nextCollectionSourceRequestId = AtomicLong()
    private val collectionVisibilityRevision = AtomicLong()
    private val failedCollectionSources = Collections.synchronizedSet(mutableSetOf<String>())
    private val collectionRefreshLock = Any()
    @Volatile
    private var collectionRefreshScheduled = false
    private var pendingFullListRefresh = false
    private val pendingCollectionRefreshKeys = mutableSetOf<String>()
    private val archiveCoverTasks = BoundedKeyedTaskQueue(ARCHIVE_COVER_THREAD_COUNT)
    private var favoriteComicPaths = FavoriteComicStore.storedFilePaths(context)
    private var favoriteDirectoryPaths = FavoritePathStore.storedDirectoryPaths(context)
    @Volatile
    private var closed = false

    init {
        ReaderProgressStore.registerChangeListener(context, progressListener)
        EbookProgressStore.registerChangeListener(context, progressListener)
        AppSettingsStore.registerChangeListener(context, settingsListener)
        FavoriteComicStore.registerChangeListener(context, favoriteListener)
        FavoritePathStore.registerChangeListener(context, favoriteListener)
    }

    override fun getViewTypeCount(): Int = BookcaseRowViewTypes.COUNT

    override fun getItemViewType(position: Int): Int {
        return BookcaseRowViewTypes.forBookcase(
            isBookcase = getItemLayoutResId(items[position].file) == R.layout.file_item_manga_collection
        )
    }

    override fun notifyDataSetChanged() {
        refreshFavoriteMarkerCache()
        super.notifyDataSetChanged()
    }

    internal fun syncFavoriteMarkersIfChanged() {
        if (closed) return
        val latestComics = FavoriteComicStore.storedFilePaths(context)
        val latestDirectories = FavoritePathStore.storedDirectoryPaths(context)
        if (latestComics != favoriteComicPaths || latestDirectories != favoriteDirectoryPaths) {
            favoriteComicPaths = latestComics
            favoriteDirectoryPaths = latestDirectories
            super.notifyDataSetChanged()
        }
    }

    internal fun invalidateCollectionVisibility() {
        collectionVisibilityRevision.incrementAndGet()
        collectionSourceCache.evictAll()
        failedCollectionSources.clear()
    }

    fun notifyDataSetChangedWhenIdle(listView: AbsListView) {
        synchronized(collectionRefreshLock) {
            if (closed) {
                return
            }
            pendingFullListRefresh = true
        }
        schedulePendingCollectionRefresh(listView)
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        (parent as? AbsListView)?.let {
            attachedListView = it
            listScrollState.attach(it)
        }
        val item = items[position]
        val file = item.file
        val layoutResId = getItemLayoutResId(file)
        val view = convertView
            ?.takeIf { it.tag == layoutResId }
            ?: LayoutInflater.from(context).inflate(layoutResId, parent, false).also {
                it.tag = layoutResId
            }

        view.isPressed = false
        view.isSelected = false
        view.isActivated = file != null && file.absolutePath == searchHighlightPath
        view.setOnClickListener(null)
        view.isClickable = false
        view.setOnLongClickListener(null)
        view.isLongClickable = false

        val imgIcon = view.findViewById<ImageView>(R.id.imgIcon)
        val iconContainer = view.findViewById<ViewGroup>(R.id.iconContainer)
        val collectionCoverList = view.findViewById<RecyclerView>(R.id.collectionCoverList)
        val infoContainer = view.findViewById<ViewGroup>(R.id.itemInfoContainer)
        val imgFavoriteMarker = view.findViewById<ImageView>(R.id.imgFavoriteMarker)
        val progressFileReading = view.findViewById<ProgressBar>(R.id.progressFileReading)
        val tvName = view.findViewById<TextView>(R.id.tvName)
        val tvInfo = view.findViewById<TextView>(R.id.tvInfo)
        val tvTypeMarker = view.findViewById<TextView>(R.id.tvTypeMarker)
        val tvDate = view.findViewById<TextView>(R.id.tvDate)

        hideFavoriteMarker(imgFavoriteMarker)
        hideFileReadingProgressBar(progressFileReading)

        if (item.isParent) {
            imgIcon.tag = null
            resetCollectionCoverContainer(iconContainer, infoContainer, imgIcon, collectionCoverList)
            setDefaultIconLayout(imgIcon)
            imgIcon.scaleType = ImageView.ScaleType.CENTER_INSIDE
            imgIcon.setImageResource(R.drawable.ic_lucide_corner_up_left)
            tvName.text = ".."
            tvInfo.text = context.getString(R.string.parent_directory)
            tvTypeMarker.text = "(D)"
            tvDate.text = ""
            return view
        }

        if (file == null) {
            imgIcon.tag = null
            resetCollectionCoverContainer(iconContainer, infoContainer, imgIcon, collectionCoverList)
            setDefaultIconLayout(imgIcon)
            imgIcon.scaleType = ImageView.ScaleType.CENTER_INSIDE
            imgIcon.setImageResource(R.drawable.ic_lucide_file)
            tvName.text = context.getString(R.string.unknown_item)
            tvInfo.text = ""
            tvTypeMarker.text = ""
            tvDate.text = ""
            return view
        }

        tvName.text = file.name
        tvTypeMarker.text = if (file.isDirectory) "(D)" else "(F)"
        tvDate.text = CommonFunc.formatDate(file.lastModified())
        bindFavoriteMarker(file, imgFavoriteMarker)

        if (file.isDirectory) {
            bindDirectoryIcon(file, view, iconContainer, infoContainer, imgIcon, collectionCoverList)
            val childCount = item.childCount
            if (childCount == null) {
                tvInfo.text = context.getString(R.string.item_count_pending)
                onDirectoryChildCountRequested?.invoke(file)
            } else {
                tvInfo.text = context.getString(R.string.item_count, childCount)
            }
            return view
        }

        if (ComicArchive.isArchive(file) || ReaderFileDetector.isEbook(file)) {
            bindArchiveIcon(file, iconContainer, infoContainer, imgIcon, collectionCoverList, progressFileReading)
        } else {
            imgIcon.tag = null
            resetCollectionCoverContainer(iconContainer, infoContainer, imgIcon, collectionCoverList)
            setDefaultIconLayout(imgIcon)
            imgIcon.scaleType = ImageView.ScaleType.CENTER_INSIDE
            imgIcon.setImageResource(R.drawable.ic_lucide_file)
        }
        bindFileReadingProgress(file, progressFileReading)
        tvInfo.text = CommonFunc.formatFileSize(file.length())

        return view
    }

    fun updateDirectoryChildCount(directory: File, childCount: Int, listView: ListView) {
        val position = items.indexOfFirst { it.file?.absolutePath == directory.absolutePath }
        if (position < 0) {
            return
        }

        items[position] = items[position].copy(childCount = childCount)
        val visibleIndex = position - listView.firstVisiblePosition
        if (visibleIndex in 0 until listView.childCount) {
            listView.getChildAt(visibleIndex)
                ?.findViewById<TextView>(R.id.tvInfo)
                ?.text = context.getString(R.string.item_count, childCount)
        }
    }

    private fun refreshFavoriteMarkerCache() {
        favoriteComicPaths = FavoriteComicStore.storedFilePaths(context)
        favoriteDirectoryPaths = FavoritePathStore.storedDirectoryPaths(context)
    }

    private fun getItemLayoutResId(file: File?): Int {
        return if (file?.isDirectory == true && AppSettings.isBookcaseDirectory(context, file)) {
            R.layout.file_item_manga_collection
        } else {
            R.layout.file_item
        }
    }

    private fun bindFavoriteMarker(file: File, marker: ImageView) {
        val markerIconResId = when {
            file.isDirectory && favoriteDirectoryPaths.contains(file.absolutePath) ->
                R.drawable.png_mark_direct_icon

            file.isFile &&
                ReaderFileDetector.isSupported(file) &&
                favoriteComicPaths.contains(file.absolutePath) ->
                R.drawable.png_mark_file_icon

            else -> null
        }

        if (markerIconResId == null) {
            hideFavoriteMarker(marker)
            return
        }

        marker.setImageResource(markerIconResId)
        marker.visibility = View.VISIBLE
    }

    private fun hideFavoriteMarker(marker: ImageView) {
        marker.setImageDrawable(null)
        marker.visibility = View.GONE
    }

    private fun bindFileReadingProgress(file: File, progressBar: ProgressBar?) {
        if (progressBar == null ||
            !AppSettings.isShowFileReadingProgressEnabled(context) ||
            !file.isFile ||
            !ReaderFileDetector.isSupported(file)
        ) {
            hideFileReadingProgressBar(progressBar)
            return
        }

        val cacheKey = archiveCoverCacheKey(file)
        progressBar.tag = cacheKey
        progressBar.visibility = View.VISIBLE
        bindReadingProgressBar(context, file, progressBar, archivePageCounts.get(cacheKey) ?: 0)
    }

    private fun bindDirectoryClick(
        directory: File,
        row: View,
        collectionCoverList: RecyclerView
    ): (() -> Boolean)? {
        val openDirectory: (() -> Unit)? = onCollectionCoverClick?.let { callback ->
            {
                MangaCollectionCoverClickHandler.dispatch(directory, callback)
                Unit
            }
        }
        val dispatchDirectoryLongClick: (() -> Boolean)? = onDirectoryLongClick?.let { callback ->
            {
                (collectionCoverList as? MangaCollectionCoverRecyclerView)
                    ?.onLongPressConsumed()
                MangaCollectionCoverClickHandler.dispatchLongClick(directory, callback)
            }
        }
        val directoryLongClickListener = dispatchDirectoryLongClick?.let { dispatch ->
            View.OnLongClickListener { dispatch() }
        }
        row.isClickable = openDirectory != null
        row.setOnClickListener(openDirectory?.let { action ->
            View.OnClickListener { action() }
        })
        row.setOnLongClickListener(directoryLongClickListener)
        row.isLongClickable = directoryLongClickListener != null
        val routedCoverList = collectionCoverList as? MangaCollectionCoverRecyclerView
        if (routedCoverList != null) {
            collectionCoverList.setOnLongClickListener(null)
            collectionCoverList.isLongClickable = false
            routedCoverList.apply {
                setOnRowPressStateChangedListener { pressed -> row.isPressed = pressed }
                setOnBlankClickListener(openDirectory)
                setOnBlankLongClickListener(dispatchDirectoryLongClick)
            }
        } else {
            collectionCoverList.setOnLongClickListener(directoryLongClickListener)
            collectionCoverList.isLongClickable = directoryLongClickListener != null
        }
        return dispatchDirectoryLongClick
    }

    private fun bindDirectoryIcon(
        directory: File,
        row: View,
        iconContainer: ViewGroup,
        infoContainer: ViewGroup,
        imgIcon: ImageView,
        collectionCoverList: RecyclerView
    ) {
        val cacheKey = mangaCollectionCacheKey(directory)
        val previousCacheKey = iconContainer.tag as? String
        if (previousCacheKey != cacheKey) {
            cancelCollectionSourceLoad(previousCacheKey)
        }

        if (!AppSettings.isBookcaseDirectory(context, directory)) {
            resetCollectionCoverContainer(iconContainer, infoContainer, imgIcon, collectionCoverList)
            setDefaultIconLayout(imgIcon)
            imgIcon.scaleType = ImageView.ScaleType.CENTER_INSIDE
            imgIcon.setImageResource(R.drawable.ic_lucide_folder)
            return
        }

        val cachedSources = collectionSourceCache.get(cacheKey)?.filter { canShowCollectionSource(it.file) }
        if (cachedSources.isNullOrEmpty()) {
            resetCollectionCoverContainer(iconContainer, infoContainer, imgIcon, collectionCoverList)
            bindDirectoryClick(directory, row, collectionCoverList)
            setDefaultIconLayout(
                imgIcon,
                preserveBackground = true,
                iconSizeDp = BOOKCASE_ICON_SIZE_DP
            )
            imgIcon.scaleType = ImageView.ScaleType.CENTER_INSIDE
            imgIcon.setImageResource(R.drawable.png_bookcase_icon)
            iconContainer.tag = cacheKey

            if (cachedSources != null || cacheKey in failedCollectionSources || closed) {
                return
            }

            val requestId = nextCollectionSourceRequestId.incrementAndGet()
            if (collectionSourceRequestIds.putIfAbsent(cacheKey, requestId) != null) return

            executeCoverTask(
                taskKey = "collection-sources:$cacheKey",
                onRejected = { collectionSourceRequestIds.remove(cacheKey, requestId) }
            ) {
                val sourceScanStartedAtNanos = ComicLabPerformance.nowNanos()
                val sources = ComicLabPerformance.trace("comiclab.bookcase.source_scan") {
                    runCatching {
                        MangaCollectionCoverPlanner.findCoverSourcesWithEntries(directory, isSupportedArchive = { file ->
                            canShowCollectionSource(file) && ComicArchive.isSupportedArchive(file)
                        })
                    }.getOrDefault(emptyList())
                }
                ComicLabPerformance.record(
                    event = "bookcase_source_scan",
                    startedAtNanos = sourceScanStartedAtNanos,
                    fields = "archives=${sources.size} bookcaseHash=${directory.absolutePath.hashCode()}"
                )
                if (closed || !collectionSourceRequestIds.remove(cacheKey, requestId) ||
                    cacheKey != mangaCollectionCacheKey(directory)
                ) {
                    return@executeCoverTask
                }

                collectionSourceCache.put(cacheKey, sources)
                if (sources.isEmpty()) {
                    failedCollectionSources.add(cacheKey)
                    return@executeCoverTask
                }

                scheduleCollectionRefresh(collectionCoverList, cacheKey)
            }
            return
        }

        bindCollectionCovers(
            cacheKey,
            directory,
            cachedSources,
            row,
            iconContainer,
            imgIcon,
            collectionCoverList
        )
    }

    private fun bindCollectionCovers(
        cacheKey: String,
        directory: File,
        sources: List<MangaCollectionCoverSource>,
        row: View,
        iconContainer: ViewGroup,
        imgIcon: ImageView,
        collectionCoverList: RecyclerView
    ) {
        if (sources.isEmpty()) {
            return
        }

        val previousCacheKey = collectionCoverList.tag as? String
        val needsNewAdapter = previousCacheKey != cacheKey ||
            collectionCoverList.adapter !is MangaCollectionCoverAdapter
        if (needsNewAdapter) {
            collectionScrollState.save(previousCacheKey, collectionCoverList)
        }
        setCollectionCoverContainer(imgIcon, collectionCoverList)
        val dispatchDirectoryLongClick =
            bindDirectoryClick(directory, row, collectionCoverList)
        if (needsNewAdapter) {
            collectionScrollState.attach(collectionCoverList, cacheKey)
            collectionCoverList.adapter = MangaCollectionCoverAdapter(
                sources = sources,
                bindCover = { source, imageView ->
                    bindCollectionCover(cacheKey, source, imageView)
                },
                onCoverClick = {
                    MangaCollectionCoverClickHandler.dispatch(directory, onCollectionCoverClick)
                },
                onCoverLongClick = dispatchDirectoryLongClick,
                onCoverRecycled = ::cancelCollectionCoverLoad
            )
            collectionScrollState.restore(cacheKey, collectionCoverList, sources.size)
            collectionCoverList.tag = cacheKey
        }
        iconContainer.tag = cacheKey
    }

    private fun bindCollectionCover(
        bookcaseCacheKey: String,
        source: MangaCollectionCoverSource,
        imageView: ImageView
    ) {
        val file = source.file
        if (!canShowCollectionSource(file)) return
        val cacheKey = "${archiveCoverCacheKey(file)}:collection:${source.imageEntry}"
        imageView.tag = cacheKey
        val coverRequestStartedAtNanos = ComicLabPerformance.nowNanos()

        val cachedCover = archiveCoverCache.get(cacheKey)
        if (cachedCover != null) {
            bindCollectionCoverBitmap(imageView, cachedCover)
            ComicLabPerformance.record(
                event = "bookcase_cover_ready",
                startedAtNanos = coverRequestStartedAtNanos,
                fields = "bookcaseHash=${bookcaseCacheKey.hashCode()} cache=hit"
            )
            return
        }

        if (closed || cacheKey in failedArchiveCovers ||
            !collectionCoverLoadTracker.register(cacheKey, imageView)
        ) {
            return
        }

        val requestId = collectionCoverLoadTracker.requestId(cacheKey) ?: return
        executeCoverTask(
            taskKey = "collection-cover:$cacheKey",
            onRejected = { collectionCoverLoadTracker.complete(cacheKey, requestId) }
        ) {
            if (closed || !canShowCollectionSource(file)) {
                collectionCoverLoadTracker.complete(cacheKey, requestId)
                return@executeCoverTask
            }

            val coverDecodeStartedAtNanos = ComicLabPerformance.nowNanos()
            val cover = ComicLabPerformance.trace("comiclab.bookcase.decode_cover") {
                runCatching {
                    ComicArchive.openReaderSession(file, context.cacheDir).use { session ->
                        session.decodePreviewForWidth(
                            source.imageEntry,
                            context.resources.getDimensionPixelSize(R.dimen.file_item_collection_cover_width)
                        )
                    }
                }.getOrNull()
            }

            ComicLabPerformance.record(
                event = "bookcase_cover_decode",
                startedAtNanos = coverDecodeStartedAtNanos,
                fields = "archiveHash=${file.absolutePath.hashCode()} bytes=${cover?.byteCount ?: 0}"
            )
            handleCollectionCoverResult(
                cacheKey = cacheKey,
                requestId = requestId,
                bookcaseCacheKey = bookcaseCacheKey,
                requestStartedAtNanos = coverRequestStartedAtNanos,
                archiveHash = file.absolutePath.hashCode(),
                cover = cover
            )
        }
    }

    private fun cancelCollectionCoverLoad(cacheKey: String, imageView: ImageView) {
        if (collectionCoverLoadTracker.unregister(cacheKey, imageView) == null) return
        archiveCoverTasks.cancel("collection-cover:$cacheKey")
    }

    private fun cancelCollectionSourceLoad(cacheKey: String?) {
        if (cacheKey?.startsWith("collection:") != true) return
        if (collectionSourceRequestIds.remove(cacheKey) == null) return
        archiveCoverTasks.cancel("collection-sources:$cacheKey")
    }

    private fun handleCollectionCoverResult(
        cacheKey: String,
        requestId: Long,
        bookcaseCacheKey: String,
        requestStartedAtNanos: Long?,
        archiveHash: Int,
        cover: Bitmap?
    ) {
        val waitingViews = collectionCoverLoadTracker.complete(cacheKey, requestId) ?: return
        if (cover == null) {
            failedArchiveCovers.add(cacheKey)
            return
        }

        archiveCoverCache.put(cacheKey, cover)
        if (closed) {
            return
        }

        waitingViews.forEach { imageView ->
            imageView.post {
                if (!closed && imageView.tag == cacheKey) {
                    bindCollectionCoverBitmap(imageView, cover)
                    ComicLabPerformance.record(
                        event = "bookcase_cover_ready",
                        startedAtNanos = requestStartedAtNanos,
                        fields = "bookcaseHash=${bookcaseCacheKey.hashCode()} archiveHash=$archiveHash " +
                            "bytes=${cover.byteCount} cache=miss"
                    )
                }
            }
        }
    }

    private fun bindArchiveIcon(
        file: File,
        iconContainer: ViewGroup,
        infoContainer: ViewGroup,
        imgIcon: ImageView,
        collectionCoverList: RecyclerView,
        progressFileReading: ProgressBar?
    ) {
        resetCollectionCoverContainer(iconContainer, infoContainer, imgIcon, collectionCoverList)
        setArchivePlaceholderLayout(imgIcon)
        imgIcon.scaleType = ImageView.ScaleType.CENTER_INSIDE
        val isTxt = ReaderFileDetector.isTxt(file)
        imgIcon.imageTintList = if (isTxt) {
            imgIcon.context.getColorStateList(R.color.comiclab_icon)
        } else {
            null
        }
        imgIcon.setImageResource(
            if (isTxt) R.drawable.file_txt_streamline_core else R.drawable.ic_lucide_image
        )
        if (isTxt) {
            applyHalfSizeIconPadding(imgIcon)
        }

        if (ReaderFileDetector.isEbook(file)) {
            imgIcon.tag = null
            return
        }

        if (!ComicArchive.isSupportedArchive(file)) {
            imgIcon.tag = null
            return
        }

        val cacheKey = archiveCoverCacheKey(file)
        imgIcon.tag = cacheKey

        val cachedCover = archiveCoverCache.get(cacheKey)
        if (cachedCover != null) {
            bindArchiveCoverBitmap(imgIcon, cachedCover)
            return
        }

        if (cacheKey in failedArchiveCovers || !loadingArchiveCovers.add(cacheKey)) {
            return
        }

        executeCoverTask(
            taskKey = "archive-cover:$cacheKey",
            onRejected = { loadingArchiveCovers.remove(cacheKey) }
        ) {
            val entries = runCatching { ComicArchive.imageEntries(file) }.getOrDefault(emptyList())
            val cover = entries.firstOrNull()?.let {
                runCatching {
                    ComicArchive.decodeImage(file, it, ARCHIVE_COVER_MAX_SIZE, context.cacheDir)
                }.getOrNull()
            }

            loadingArchiveCovers.remove(cacheKey)
            if (closed) {
                return@executeCoverTask
            }

            archivePageCounts.put(cacheKey, entries.size)
            if (entries.isNotEmpty() &&
                AppSettings.isShowFileReadingProgressEnabled(context) &&
                ReaderProgressStore.savedTotalPageCount(context, file) == null &&
                ReaderProgressStore.hasSavedReadingProgress(context, file)
            ) {
                mainHandler.post {
                    if (closed || !AppSettings.isShowFileReadingProgressEnabled(context)) return@post
                    if (progressFileReading != null && progressFileReading.tag == cacheKey) {
                        bindReadingProgressBar(context, file, progressFileReading, entries.size)
                    } else {
                        refreshProgress.run()
                    }
                }
            }

            if (cover == null) {
                failedArchiveCovers.add(cacheKey)
                return@executeCoverTask
            }

            archiveCoverCache.put(cacheKey, cover)
            imgIcon.post {
                if (!closed && imgIcon.tag == cacheKey) {
                    bindArchiveCoverBitmap(imgIcon, cover)
                }
            }
        }
    }

    // 测试接口：仅供单元测试注入封面任务、缓存与加载状态，并直接投递解码结果，不参与运行时逻辑。
    internal val archiveCoverTasksForTest: BoundedKeyedTaskQueue
        get() = archiveCoverTasks

    internal val collectionSourceCacheForTest: LruCache<String, List<MangaCollectionCoverSource>>
        get() = collectionSourceCache

    internal val collectionCoverLoadTrackerForTest: MangaCollectionCoverLoadTracker<ImageView>
        get() = collectionCoverLoadTracker

    internal fun handleCollectionCoverResultForTest(
        cacheKey: String,
        requestId: Long,
        bookcaseCacheKey: String,
        requestStartedAtNanos: Long?,
        archiveHash: Int,
        cover: Bitmap?
    ) {
        handleCollectionCoverResult(cacheKey, requestId, bookcaseCacheKey, requestStartedAtNanos, archiveHash, cover)
    }

    fun close() {
        closed = true
        ReaderProgressStore.unregisterChangeListener(context, progressListener)
        EbookProgressStore.unregisterChangeListener(context, progressListener)
        AppSettingsStore.unregisterChangeListener(context, settingsListener)
        FavoriteComicStore.unregisterChangeListener(context, favoriteListener)
        FavoritePathStore.unregisterChangeListener(context, favoriteListener)
        mainHandler.removeCallbacks(refreshProgress)
        mainHandler.removeCallbacks(refreshFavorites)
        attachedListView = null
        archiveCoverTasks.close()
        loadingArchiveCovers.clear()
        collectionCoverLoadTracker.clear()
        failedArchiveCovers.clear()
        collectionSourceRequestIds.clear()
        failedCollectionSources.clear()
        synchronized(collectionRefreshLock) {
            pendingFullListRefresh = false
            pendingCollectionRefreshKeys.clear()
        }
    }

    private fun executeCoverTask(
        taskKey: String,
        onRejected: () -> Unit = {},
        block: () -> Unit
    ) {
        archiveCoverTasks.execute(taskKey, onRejected) {
            if (!closed) block()
        }
    }

    private fun setDefaultIconLayout(
        imgIcon: ImageView,
        preserveBackground: Boolean = false,
        iconSizeDp: Int = DEFAULT_ICON_SIZE_DP
    ) {
        if (!preserveBackground) {
            imgIcon.background = null
        }
        imgIcon.setPadding(context.dpToPx(DEFAULT_ICON_PADDING_DP), context.dpToPx(DEFAULT_ICON_PADDING_DP), context.dpToPx(DEFAULT_ICON_PADDING_DP), context.dpToPx(DEFAULT_ICON_PADDING_DP))
        updateIconSize(
            imgIcon,
            context.dpToPx(iconSizeDp),
            context.dpToPx(iconSizeDp)
        )
    }

    private fun scheduleCollectionRefresh(anchor: View, cacheKey: String) {
        synchronized(collectionRefreshLock) {
            if (closed) {
                return
            }
            pendingCollectionRefreshKeys.add(cacheKey)
        }

        anchor.post {
            val listView = anchor.findAncestorAbsListView()
            if (listView == null) {
                synchronized(collectionRefreshLock) {
                    pendingCollectionRefreshKeys.remove(cacheKey)
                }
                return@post
            }
            schedulePendingCollectionRefresh(listView)
        }
    }

    private fun schedulePendingCollectionRefresh(listView: AbsListView) {
        synchronized(collectionRefreshLock) {
            if (closed || collectionRefreshScheduled) {
                return
            }
            collectionRefreshScheduled = true
        }
        listView.post { refreshPendingCollectionChangesWhenIdle(listView) }
    }

    private fun refreshPendingCollectionChangesWhenIdle(listView: AbsListView) {
        if (closed) {
            synchronized(collectionRefreshLock) {
                collectionRefreshScheduled = false
                pendingFullListRefresh = false
                pendingCollectionRefreshKeys.clear()
            }
            return
        }

        if (listView.hasActiveCollectionCoverInteraction() ||
            listScrollState.currentState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE
        ) {
            listView.postDelayed(
                { refreshPendingCollectionChangesWhenIdle(listView) },
                COLLECTION_REFRESH_RETRY_DELAY_MS
            )
            return
        }

        val refreshWholeList: Boolean
        val collectionKeys: Set<String>
        synchronized(collectionRefreshLock) {
            refreshWholeList = pendingFullListRefresh
            pendingFullListRefresh = false
            collectionKeys = pendingCollectionRefreshKeys.toSet()
            pendingCollectionRefreshKeys.clear()
            collectionRefreshScheduled = false
        }

        if (refreshWholeList) {
            notifyDataSetChanged()
            return
        }

        val list = listView as? ListView ?: return
        val firstVisiblePosition = list.firstVisiblePosition
        for (rowIndex in 0 until list.childCount) {
            val row = list.getChildAt(rowIndex)
            val iconContainer = row.findViewById<ViewGroup>(R.id.iconContainer) ?: continue
            val cacheKey = iconContainer.tag as? String ?: continue
            if (cacheKey !in collectionKeys || row.tag != R.layout.file_item_manga_collection) {
                continue
            }

            val position = firstVisiblePosition + rowIndex
            if (position in items.indices) {
                getView(position, row, list)
            }
        }
    }

    private fun bindCollectionCoverBitmap(imgIcon: ImageView, bitmap: Bitmap) {
        imgIcon.imageTintList = null
        imgIcon.setBackgroundColor(android.graphics.Color.BLACK)
        imgIcon.setPadding(0, 0, 0, 0)
        imgIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        imgIcon.setImageBitmap(bitmap)
    }

    private fun bindArchiveCoverBitmap(
        imgIcon: ImageView,
        bitmap: Bitmap
    ) {
        setArchiveCoverLayout(imgIcon)
        imgIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        imgIcon.setImageBitmap(bitmap)
    }

    private fun setArchiveCoverLayout(imgIcon: ImageView) {
        imgIcon.setBackgroundColor(android.graphics.Color.BLACK)
        imgIcon.setPadding(0, 0, 0, 0)
        updateIconSize(
            imgIcon,
            context.dpToPx(ARCHIVE_COVER_WIDTH_DP),
            context.dpToPx(ARCHIVE_COVER_HEIGHT_DP)
        )
    }

    private fun setArchivePlaceholderLayout(imgIcon: ImageView) {
        imgIcon.setBackgroundResource(R.drawable.bg_file_cover_placeholder)
        imgIcon.setPadding(0, 0, 0, 0)
        updateIconSize(
            imgIcon,
            context.dpToPx(ARCHIVE_COVER_WIDTH_DP),
            context.dpToPx(ARCHIVE_COVER_HEIGHT_DP)
        )
    }

    private fun resetCollectionCoverContainer(
        iconContainer: ViewGroup,
        infoContainer: ViewGroup,
        imgIcon: ImageView,
        collectionCoverList: RecyclerView
    ) {
        cancelCollectionSourceLoad(iconContainer.tag as? String)
        collectionScrollState.save(iconContainer.tag as? String, collectionCoverList)
        collectionCoverList.clearOnScrollListeners()
        collectionCoverList.tag = null
        infoContainer.setOnClickListener(null)
        infoContainer.setOnLongClickListener(null)
        infoContainer.isClickable = false
        infoContainer.isLongClickable = false
        imgIcon.tag = null
        imgIcon.visibility = View.VISIBLE
        collectionCoverList.adapter = null
        (collectionCoverList as? MangaCollectionCoverRecyclerView)?.apply {
            setOnBlankClickListener(null)
            setOnBlankLongClickListener(null)
            setOnRowPressStateChangedListener(null)
        }
        collectionCoverList.setOnClickListener(null)
        collectionCoverList.isClickable = false
        collectionCoverList.setOnLongClickListener(null)
        collectionCoverList.isLongClickable = false
        collectionCoverList.visibility = View.GONE
        iconContainer.tag = null
    }

    private fun setCollectionCoverContainer(
        imgIcon: ImageView,
        collectionCoverList: RecyclerView
    ) {
        imgIcon.visibility = View.GONE
        collectionCoverList.visibility = View.VISIBLE
    }

    private fun mangaCollectionCacheKey(directory: File): String {
        val key = "collection:${directory.absolutePath}:${directory.lastModified()}"
        val revision = collectionVisibilityRevision.get()
        return if (revision == 0L) key else "$key:$revision"
    }

    companion object {
        private const val ARCHIVE_COVER_CACHE_SIZE = 80
        private const val ARCHIVE_COVER_MAX_SIZE = 128
        private const val ARCHIVE_COVER_THREAD_COUNT = 2
        private const val COLLECTION_REFRESH_RETRY_DELAY_MS = 80L
        private const val ARCHIVE_COVER_WIDTH_DP = 50
        private const val ARCHIVE_COVER_HEIGHT_DP = 68
        private const val DEFAULT_ICON_SIZE_DP = 36
        private const val BOOKCASE_ICON_SIZE_DP = 34
        private const val DEFAULT_ICON_PADDING_DP = 4
    }
}

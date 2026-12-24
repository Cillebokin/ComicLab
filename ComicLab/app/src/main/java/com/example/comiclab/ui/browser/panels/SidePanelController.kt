package com.example.comiclab.ui.browser.panels

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.comiclab.R
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.settings.ComicLabProgressFileVersion
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.ebook.EbookReaderProgressMapper
import com.example.comiclab.ebook.ReaderFileDetector
import com.example.comiclab.ui.browser.applyReadingProgressBarTint
import com.example.comiclab.ui.browser.dpToPx
import com.example.comiclab.ui.common.InsetDividerItemDecoration
import com.example.comiclab.ui.common.createRounded
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar

internal fun captureOrdinaryBookTarget(
    context: Context,
    file: File
): PrivacyAccessGuard.OrdinaryBookRemovalTarget? {
    val resolved = PrivacyAccessGuard.resolveOrdinaryBook(context, file) ?: return null
    if (resolved.domain == PrivacyAccessGuard.OrdinaryBookDomain.NAS_CACHE &&
        NasCachedArchiveStore.isMissingCacheFile(context, file)
    ) {
        return PrivacyAccessGuard.OrdinaryBookRemovalTarget.MissingNasCache(
            file = file,
            canonicalTarget = resolved.canonicalTarget
        )
    }
    if (!file.isFile || !ReaderFileDetector.isSupported(file)) return null
    val version = ComicLabProgressFileVersion.read(file) ?: return null
    return PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
        file = file,
        canonicalTarget = resolved.canonicalTarget,
        fileVersion = version
    )
}

internal fun captureOrdinaryDirectoryTarget(
    context: Context,
    directory: File
): PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget? {
    val resolved = PrivacyAccessGuard.resolveOrdinaryLocalDirectory(context, directory) ?: return null
    if (!directory.isDirectory) return null
    return PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(
        directory = directory,
        canonicalTarget = resolved
    )
}

internal fun formatOrdinaryPanelDate(context: Context, value: Long): String {
    val itemCalendar = Calendar.getInstance().apply { timeInMillis = value }
    val today = Calendar.getInstance()
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    val sameDay: (Calendar, Calendar) -> Boolean = { left, right ->
        left.get(Calendar.YEAR) == right.get(Calendar.YEAR) &&
            left.get(Calendar.DAY_OF_YEAR) == right.get(Calendar.DAY_OF_YEAR)
    }
    val skeleton = when {
        sameDay(itemCalendar, today) -> return context.getString(R.string.today)
        sameDay(itemCalendar, yesterday) -> return context.getString(R.string.yesterday)
        itemCalendar.get(Calendar.YEAR) == today.get(Calendar.YEAR) -> "MMMd"
        else -> "yMMMd"
    }
    val locale = context.resources.configuration.locales.get(0)
    val pattern = DateFormat.getBestDateTimePattern(locale, skeleton)
    return SimpleDateFormat(pattern, locale).format(itemCalendar.time)
}

internal fun formatOrdinaryMissingNasSubtitle(context: Context, timestamp: Long): String {
    val source = context.getString(R.string.source_nas)
    val redownload = context.getString(R.string.home_nas_cache_redownload)
    return if (timestamp > 0L) {
        context.getString(
            R.string.home_nas_missing_subtitle_with_time,
            source,
            formatOrdinaryPanelDate(context, timestamp),
            redownload
        )
    } else {
        context.getString(R.string.home_nas_missing_subtitle, source, redownload)
    }
}

internal fun bindOrdinaryPanelProgressBar(
    context: Context,
    file: File,
    progressBar: ProgressBar,
    fallbackMangaTotalCount: Int,
    progressAvailable: Boolean
) {
    progressBar.visibility = View.GONE
    progressBar.max = 1
    progressBar.progress = 0
    progressBar.contentDescription = null
    applyReadingProgressBarTint(progressBar, completed = false)
    if (!progressAvailable) return

    if (ReaderFileDetector.isEbook(file)) {
        val slider = runCatching { EbookProgressStore.savedSliderProgress(context, file) }.getOrDefault(0)
        if (slider > 0) {
            val max = EbookReaderProgressMapper.SLIDER_MAX
            val clamped = slider.coerceAtMost(max)
            progressBar.max = max
            progressBar.progress = clamped
            applyReadingProgressBarTint(progressBar, completed = clamped >= max)
            progressBar.visibility = View.VISIBLE
        }
        return
    }

    if (NasCachedArchiveStore.isCacheFile(context, file)) {
        val hasExactSaved = runCatching {
            ReaderProgressStore.hasSavedReadingProgress(context, file)
        }.getOrDefault(false)
        if (!hasExactSaved) return
    }

    val total = runCatching { ReaderProgressStore.savedTotalPageCount(context, file) }.getOrNull()
        ?: fallbackMangaTotalCount
    if (total <= 0) return

    val read = runCatching { ReaderProgressStore.savedReadingPageCount(context, file, total) }.getOrDefault(0)
    if (read > 0) {
        val clamped = read.coerceAtMost(total)
        progressBar.max = total
        progressBar.progress = clamped
        applyReadingProgressBarTint(progressBar, completed = clamped >= total)
        progressBar.visibility = View.VISIBLE
    }
}

internal fun bindOrdinaryEbookIcon(context: Context, imgCover: ImageView, file: File) {
    imgCover.tag = null
    imgCover.setBackgroundResource(R.drawable.bg_file_cover_placeholder)
    imgCover.contentDescription = context.getString(R.string.ebook_cover)
    imgCover.scaleType = ImageView.ScaleType.CENTER_INSIDE
    imgCover.imageTintList = AppCompatResources.getColorStateList(context, R.color.comiclab_icon)
    imgCover.setImageResource(
        if (ReaderFileDetector.isTxt(file)) R.drawable.file_txt_streamline_core
        else R.drawable.ic_lucide_file
    )
}

/**
 * Owns the three right-side panels (reading history, favourite paths, favourite comics)
 * and the scrim behind them.
 */
internal class SidePanelController(
    private val activity: AppCompatActivity,
    private val scrimProvider: () -> View,
    private val onOpenMangaPreview: (File) -> Unit,
    private val onJumpToDirectory: (String) -> Unit,
    private val onNavigateToDirectory: (String) -> Unit,
    private val onListChanged: () -> Unit
) {
    private val readingHistoryScrim: View
        get() = scrimProvider()

    private var readingHistoryPopupWindow: PopupWindow? = null
    private var readingHistoryAdapter: ReadingHistoryAdapter? = null
    private var favoriteComicsPopupWindow: PopupWindow? = null
    private var favoriteComicAdapter: FavoriteComicAdapter? = null
    private var favoritePathsPopupWindow: PopupWindow? = null
    private var favoritePathAdapter: FavoritePathAdapter? = null
    private var protectedPanel: ProtectedPanel? = null
    private var isReadingHistoryScrimFadingOut = false
    private var clearConfirmation: AlertDialog? = null
    private var activeSession: PanelSession? = null

    private class PanelSession(
        val ordinaryOnly: Boolean,
        val epoch: Long,
        val isSourceValid: () -> Boolean,
        val onDataChanged: (() -> Unit)?,
        val onCloseResources: () -> Unit
    ) {
        var closed = false
        var notifiedMutationSinceOpen = false
        var forceNotifyOnClose = false
        var suppressCloseRefresh = false
        var clearDialog: AlertDialog? = null
    }

    internal fun showReadingHistoryPanel(
        ordinaryOnly: Boolean = false,
        ordinaryItems: List<ReadingHistoryStore.Item>? = null,
        isSourceValid: (() -> Boolean)? = null,
        onOrdinaryItemClick: ((ReadingHistoryStore.Item) -> Unit)? = null,
        onOrdinaryJumpToPath: ((ReadingHistoryStore.Item) -> Unit)? = null,
        onOrdinaryDataChanged: (() -> Unit)? = null,
        isOrdinaryProgressAvailable: ((File) -> Boolean)? = null
    ) {
        if (ordinaryOnly && (
                ordinaryItems == null || isSourceValid == null || onOrdinaryItemClick == null ||
                    onOrdinaryJumpToPath == null || onOrdinaryDataChanged == null ||
                    isOrdinaryProgressAvailable == null || !isSourceValid()
                )
        ) {
            return
        }

        val rootView = activity.findViewById<View>(R.id.main)
        val screenWidth = rootView.width.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels
        val panelWidth = (screenWidth * 3 / 4)
            .coerceAtLeast(activity.dpToPx(MIN_READING_HISTORY_PANEL_WIDTH_DP))
        val content = activity.layoutInflater.inflate(R.layout.panel_reading_history, null)
        val listReadingHistory = content.findViewById<RecyclerView>(R.id.listReadingHistory)
        val tvReadingHistoryEmpty = content.findViewById<TextView>(R.id.tvReadingHistoryEmpty)
        val btnClearReadingHistory = content.findViewById<ImageButton>(R.id.btnClearReadingHistory)
        val epoch = PrivacySessionManager.sessionEpoch
        val ordinaryTargets = mutableMapOf<String, PrivacyAccessGuard.OrdinaryBookRemovalTarget>()
        val historyItems = if (ordinaryOnly) {
            requireNotNull(ordinaryItems).mapNotNull { item ->
                captureOrdinaryBookTarget(activity, item.file)?.let { target ->
                    ordinaryTargets[item.file.absolutePath] = target
                    item
                }
            }.toMutableList()
        } else {
            ReadingHistoryStore.items(activity)
                .filter { PrivacyAccessGuard.canAccessFile(activity, it.file) }.toMutableList()
        }

        lateinit var historyAdapter: ReadingHistoryAdapter
        lateinit var session: PanelSession
        val sourceValidator = isSourceValid ?: { true }
        session = PanelSession(
            ordinaryOnly = ordinaryOnly,
            epoch = epoch,
            isSourceValid = sourceValidator,
            onDataChanged = onOrdinaryDataChanged,
            onCloseResources = {
                historyAdapter.close()
                if (readingHistoryAdapter === historyAdapter) {
                    readingHistoryAdapter = null
                    readingHistoryPopupWindow = null
                }
            }
        )

        historyAdapter = ReadingHistoryAdapter(
            context = activity,
            items = historyItems,
            onItemClick = { item ->
                if (ordinaryOnly) {
                    val target = ordinaryTargets[item.file.absolutePath]
                    val preValid = activeSession === session &&
                        !session.closed &&
                        epoch == PrivacySessionManager.sessionEpoch &&
                        sourceValidator() &&
                        target != null &&
                        PrivacyAccessGuard.verifyOrdinaryBookForRemoval(activity, target)
                    if (preValid) {
                        session.suppressCloseRefresh = true
                        dismissSidePanels()
                        if (epoch == PrivacySessionManager.sessionEpoch &&
                            sourceValidator() &&
                            PrivacyAccessGuard.verifyOrdinaryBookForRemoval(activity, target)
                        ) {
                            requireNotNull(onOrdinaryItemClick).invoke(item)
                        } else {
                            requireNotNull(onOrdinaryDataChanged).invoke()
                        }
                    } else {
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                } else if (isAuthorized(epoch, item.file)) {
                    dismissSidePanels()
                    onOpenMangaPreview(item.file)
                }
            },
            onJumpToPath = { item ->
                if (ordinaryOnly) {
                    val target = ordinaryTargets[item.file.absolutePath]
                    val preValid = activeSession === session &&
                        !session.closed &&
                        epoch == PrivacySessionManager.sessionEpoch &&
                        sourceValidator() &&
                        target != null &&
                        PrivacyAccessGuard.verifyOrdinaryBookForRemoval(activity, target)
                    if (preValid) {
                        session.suppressCloseRefresh = true
                        dismissSidePanels()
                        if (epoch == PrivacySessionManager.sessionEpoch &&
                            sourceValidator() &&
                            PrivacyAccessGuard.verifyOrdinaryBookForRemoval(activity, target)
                        ) {
                            requireNotNull(onOrdinaryJumpToPath).invoke(item)
                        } else {
                            requireNotNull(onOrdinaryDataChanged).invoke()
                        }
                    } else {
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                } else if (isAuthorized(epoch, item.file)) {
                    dismissSidePanels()
                    onJumpToDirectory(item.file.absolutePath)
                }
            },
            onItemsEmptyChanged = { isEmpty ->
                listReadingHistory.visibility = if (isEmpty) View.GONE else View.VISIBLE
                tvReadingHistoryEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
                if (ordinaryOnly && activeSession === session && !session.closed) {
                    session.notifiedMutationSinceOpen = true
                    session.forceNotifyOnClose = false
                    if (epoch == PrivacySessionManager.sessionEpoch && sourceValidator()) {
                        requireNotNull(onOrdinaryDataChanged).invoke()
                    }
                }
            },
            canUseItem = { item ->
                if (ordinaryOnly) {
                    activeSession === session &&
                        !session.closed &&
                        epoch == PrivacySessionManager.sessionEpoch &&
                        sourceValidator()
                } else {
                    isAuthorized(epoch, item.file)
                }
            },
            ordinaryOnly = ordinaryOnly,
            isOrdinaryProgressAvailable = isOrdinaryProgressAvailable ?: { true },
            ordinaryTargets = if (ordinaryOnly) ordinaryTargets else null,
            onOrdinaryInvalidated = if (ordinaryOnly) {
                {
                    if (activeSession === session && !session.closed) {
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                }
            } else null,
            onOrdinaryDeleteFailed = if (ordinaryOnly) {
                {
                    if (activeSession === session && !session.closed) {
                        Toast.makeText(activity, R.string.reading_history_read_failed, Toast.LENGTH_SHORT).show()
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                }
            } else null
        )

        listReadingHistory.layoutManager = LinearLayoutManager(activity)
        listReadingHistory.addItemDecoration(
            InsetDividerItemDecoration(
                context = activity,
                skipAdjacentViewTypes = setOf(READING_HISTORY_DATE_HEADER_VIEW_TYPE)
            )
        )
        listReadingHistory.adapter = historyAdapter
        listReadingHistory.visibility = if (historyItems.isEmpty()) View.GONE else View.VISIBLE
        tvReadingHistoryEmpty.visibility = if (historyItems.isEmpty()) View.VISIBLE else View.GONE
        btnClearReadingHistory.setOnClickListener {
            if (ordinaryOnly && (
                    activeSession !== session || session.closed ||
                        epoch != PrivacySessionManager.sessionEpoch || !sourceValidator()
                    )
            ) {
                return@setOnClickListener
            }
            AlertDialog.Builder(activity)
                .setTitle(R.string.clear_reading_history_title)
                .setMessage(R.string.clear_reading_history_message)
                .setPositiveButton(R.string.yes) { _, _ ->
                    if (ordinaryOnly) {
                        if (activeSession !== session || session.closed ||
                            epoch != PrivacySessionManager.sessionEpoch || !sourceValidator()
                        ) {
                            return@setPositiveButton
                        }
                        val snapshot = historyItems.toList()
                        val cleared = clearOrdinaryBooks(
                            items = snapshot,
                            targets = ordinaryTargets,
                            itemFile = { it.file },
                            itemTimestamp = { it.lastReadAt },
                            removeBatchFromStore = { requests ->
                                ReadingHistoryStore.removeOrdinaryItems(activity, requests)
                            },
                            verifyGoneFromStore = { removed ->
                                val removedPaths = removed.mapTo(mutableSetOf()) { it.file.absolutePath }
                                val remaining = ReadingHistoryStore.itemsOrNull(activity) {
                                    it.absolutePath in removedPaths
                                } ?: return@clearOrdinaryBooks false
                                removed.none { removedItem ->
                                    remaining.any {
                                        it.file.absolutePath == removedItem.file.absolutePath &&
                                            it.lastReadAt == removedItem.lastReadAt
                                    }
                                }
                            }
                        )
                        if (cleared) {
                            historyAdapter.clearItems()
                        } else {
                            Toast.makeText(activity, R.string.reading_history_read_failed, Toast.LENGTH_SHORT).show()
                            session.forceNotifyOnClose = true
                            dismissSession(session)
                        }
                    } else if (epoch == PrivacySessionManager.sessionEpoch) {
                        if (PrivacySessionManager.isUnlocked) ReadingHistoryStore.clear(activity)
                        else ReadingHistoryStore.removeFiles(
                            activity,
                            historyItems.filter { isAuthorized(epoch, it.file) }.mapTo(HashSet()) { it.file.absolutePath }
                        )
                        historyAdapter.clearItems()
                    }
                }
                .setNegativeButton(R.string.no, null)
                .showClearConfirmation(epoch, session)
        }

        dismissSidePanels()
        showReadingHistoryScrim()
        activeSession = session
        readingHistoryAdapter = historyAdapter
        readingHistoryPopupWindow = showPanel(rootView, content, panelWidth, session)
    }

    internal fun showFavoritePathsPanel(
        ordinaryOnly: Boolean = false,
        ordinaryItems: List<FavoritePathStore.Item>? = null,
        isSourceValid: (() -> Boolean)? = null,
        onOrdinaryItemClick: ((FavoritePathStore.Item) -> Unit)? = null,
        onOrdinaryDataChanged: (() -> Unit)? = null
    ) {
        if (ordinaryOnly && (
                ordinaryItems == null || isSourceValid == null || onOrdinaryItemClick == null ||
                    onOrdinaryDataChanged == null || !isSourceValid()
                )
        ) {
            return
        }

        val rootView = activity.findViewById<View>(R.id.main)
        val screenWidth = rootView.width.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels
        val panelWidth = (screenWidth * 3 / 4)
            .coerceAtLeast(activity.dpToPx(MIN_READING_HISTORY_PANEL_WIDTH_DP))
        val content = activity.layoutInflater.inflate(R.layout.panel_favorite_paths, null)
        val listFavoritePaths = content.findViewById<RecyclerView>(R.id.listFavoritePaths)
        val tvFavoritePathsEmpty = content.findViewById<TextView>(R.id.tvFavoritePathsEmpty)
        val btnClearFavoritePaths = content.findViewById<ImageButton>(R.id.btnClearFavoritePaths)
        val epoch = PrivacySessionManager.sessionEpoch
        val ordinaryTargets = mutableMapOf<String, PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget>()
        val favoriteItems = if (ordinaryOnly) {
            requireNotNull(ordinaryItems).mapNotNull { item ->
                captureOrdinaryDirectoryTarget(activity, item.directory)?.let { target ->
                    ordinaryTargets[item.directory.absolutePath] = target
                    item
                }
            }.toMutableList()
        } else {
            FavoritePathStore.items(activity)
                .filter { PrivacyAccessGuard.canAccessPath(activity, it.directory.path) }.toMutableList()
        }

        lateinit var adapter: FavoritePathAdapter
        lateinit var session: PanelSession
        val sourceValidator = isSourceValid ?: { true }
        session = PanelSession(
            ordinaryOnly = ordinaryOnly,
            epoch = epoch,
            isSourceValid = sourceValidator,
            onDataChanged = onOrdinaryDataChanged,
            onCloseResources = {
                adapter.close()
                if (favoritePathAdapter === adapter) {
                    favoritePathAdapter = null
                    favoritePathsPopupWindow = null
                }
            }
        )

        adapter = FavoritePathAdapter(
            context = activity,
            items = favoriteItems,
            onItemClick = { item ->
                if (ordinaryOnly) {
                    val target = ordinaryTargets[item.directory.absolutePath]
                    val preValid = activeSession === session &&
                        !session.closed &&
                        epoch == PrivacySessionManager.sessionEpoch &&
                        sourceValidator() &&
                        target != null &&
                        PrivacyAccessGuard.verifyOrdinaryDirectoryForRemoval(activity, target)
                    if (preValid) {
                        session.suppressCloseRefresh = true
                        dismissSidePanels()
                        if (epoch == PrivacySessionManager.sessionEpoch &&
                            sourceValidator() &&
                            PrivacyAccessGuard.verifyOrdinaryDirectoryForRemoval(activity, target)
                        ) {
                            requireNotNull(onOrdinaryItemClick).invoke(item)
                        } else {
                            requireNotNull(onOrdinaryDataChanged).invoke()
                        }
                    } else {
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                } else if (epoch == PrivacySessionManager.sessionEpoch && PrivacyAccessGuard.canAccessPath(activity, item.directory.path)) {
                    dismissSidePanels()
                    onNavigateToDirectory(item.directory.absolutePath)
                }
            },
            onItemsEmptyChanged = { isEmpty ->
                listFavoritePaths.visibility = if (isEmpty) View.GONE else View.VISIBLE
                tvFavoritePathsEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
                if (ordinaryOnly && activeSession === session && !session.closed) {
                    session.notifiedMutationSinceOpen = true
                    session.forceNotifyOnClose = false
                    if (epoch == PrivacySessionManager.sessionEpoch && sourceValidator()) {
                        requireNotNull(onOrdinaryDataChanged).invoke()
                    }
                }
            },
            canUseItem = { item ->
                if (ordinaryOnly) {
                    activeSession === session &&
                        !session.closed &&
                        epoch == PrivacySessionManager.sessionEpoch &&
                        sourceValidator()
                } else {
                    epoch == PrivacySessionManager.sessionEpoch && PrivacyAccessGuard.canAccessPath(activity, item.directory.path)
                }
            },
            ordinaryOnly = ordinaryOnly,
            ordinaryTargets = if (ordinaryOnly) ordinaryTargets else null,
            onOrdinaryInvalidated = if (ordinaryOnly) {
                {
                    if (activeSession === session && !session.closed) {
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                }
            } else null,
            onOrdinaryDeleteFailed = if (ordinaryOnly) {
                {
                    if (activeSession === session && !session.closed) {
                        Toast.makeText(activity, R.string.favorite_paths_read_failed, Toast.LENGTH_SHORT).show()
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                }
            } else null
        )

        listFavoritePaths.layoutManager = LinearLayoutManager(activity)
        listFavoritePaths.addItemDecoration(InsetDividerItemDecoration(activity))
        listFavoritePaths.adapter = adapter
        listFavoritePaths.visibility = if (favoriteItems.isEmpty()) View.GONE else View.VISIBLE
        tvFavoritePathsEmpty.visibility = if (favoriteItems.isEmpty()) View.VISIBLE else View.GONE
        btnClearFavoritePaths.setOnClickListener {
            if (ordinaryOnly && (
                    activeSession !== session || session.closed ||
                        epoch != PrivacySessionManager.sessionEpoch || !sourceValidator()
                    )
            ) {
                return@setOnClickListener
            }
            AlertDialog.Builder(activity)
                .setTitle(R.string.clear_favorite_paths_title)
                .setMessage(R.string.clear_favorite_paths_message)
                .setPositiveButton(R.string.yes) { _, _ ->
                    if (ordinaryOnly) {
                        if (activeSession !== session || session.closed ||
                            epoch != PrivacySessionManager.sessionEpoch || !sourceValidator()
                        ) {
                            return@setPositiveButton
                        }
                        val snapshot = favoriteItems.toList()
                        var allRemoved = true
                        val requests = mutableListOf<Pair<PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget, Long>>()
                        for (item in snapshot) {
                            val key = item.directory.absolutePath
                            val target = ordinaryTargets[key]
                            if (target == null || !PrivacyAccessGuard.verifyOrdinaryDirectoryForRemoval(activity, target)) {
                                allRemoved = false
                                continue
                            }
                            requests.add(target to item.addedAt)
                        }
                        val removedKeys = FavoritePathStore.removeOrdinaryItems(activity, requests)
                        for (item in snapshot) {
                            val key = item.directory.absolutePath
                            if ((key to item.addedAt) in removedKeys) {
                                ordinaryTargets.remove(key)
                            } else {
                                allRemoved = false
                            }
                        }
                        val snapshotPaths = snapshot.mapTo(mutableSetOf()) { it.directory.absolutePath }
                        val verifiedRemaining = FavoritePathStore.itemsOrNull(activity) {
                            it.absolutePath in snapshotPaths
                        }
                        if (verifiedRemaining == null || snapshot.any { removedItem ->
                                verifiedRemaining.any {
                                    it.directory.absolutePath == removedItem.directory.absolutePath &&
                                        it.addedAt == removedItem.addedAt
                                }
                            }
                        ) {
                            allRemoved = false
                        }
                        if (allRemoved) {
                            adapter.clearItems()
                        } else {
                            Toast.makeText(activity, R.string.favorite_paths_read_failed, Toast.LENGTH_SHORT).show()
                            session.forceNotifyOnClose = true
                            dismissSession(session)
                        }
                    } else if (epoch == PrivacySessionManager.sessionEpoch) {
                        if (PrivacySessionManager.isUnlocked) FavoritePathStore.clear(activity)
                        else FavoritePathStore.removeDirectories(
                            activity,
                            favoriteItems
                                .filter { PrivacyAccessGuard.canAccessPath(activity, it.directory.path) }
                                .mapTo(HashSet()) { it.directory.absolutePath }
                        )
                        adapter.clearItems()
                        onListChanged()
                    }
                }
                .setNegativeButton(R.string.no, null)
                .showClearConfirmation(epoch, session)
        }

        dismissSidePanels()
        showReadingHistoryScrim()
        activeSession = session
        favoritePathAdapter = adapter
        favoritePathsPopupWindow = showPanel(rootView, content, panelWidth, session)
    }

    internal fun showFavoriteComicsPanel(
        ordinaryOnly: Boolean = false,
        ordinaryItems: List<FavoriteComicStore.Item>? = null,
        isSourceValid: (() -> Boolean)? = null,
        onOrdinaryItemClick: ((FavoriteComicStore.Item) -> Unit)? = null,
        onOrdinaryJumpToPath: ((FavoriteComicStore.Item) -> Unit)? = null,
        onOrdinaryDataChanged: (() -> Unit)? = null,
        isOrdinaryProgressAvailable: ((File) -> Boolean)? = null
    ) {
        if (ordinaryOnly && (
                ordinaryItems == null || isSourceValid == null || onOrdinaryItemClick == null ||
                    onOrdinaryJumpToPath == null || onOrdinaryDataChanged == null ||
                    isOrdinaryProgressAvailable == null || !isSourceValid()
                )
        ) {
            return
        }

        val rootView = activity.findViewById<View>(R.id.main)
        val screenWidth = rootView.width.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels
        val panelWidth = (screenWidth * 3 / 4)
            .coerceAtLeast(activity.dpToPx(MIN_READING_HISTORY_PANEL_WIDTH_DP))
        val content = activity.layoutInflater.inflate(R.layout.panel_favorite_comics, null)
        val listFavoriteComics = content.findViewById<RecyclerView>(R.id.listFavoriteComics)
        val tvFavoriteComicsEmpty = content.findViewById<TextView>(R.id.tvFavoriteComicsEmpty)
        val btnClearFavoriteComics = content.findViewById<ImageButton>(R.id.btnClearFavoriteComics)
        val epoch = PrivacySessionManager.sessionEpoch
        val ordinaryTargets = mutableMapOf<String, PrivacyAccessGuard.OrdinaryBookRemovalTarget>()
        val favoriteItems = if (ordinaryOnly) {
            requireNotNull(ordinaryItems).mapNotNull { item ->
                captureOrdinaryBookTarget(activity, item.file)?.let { target ->
                    ordinaryTargets[item.file.absolutePath] = target
                    item
                }
            }.toMutableList()
        } else {
            FavoriteComicStore.items(activity)
                .filter { PrivacyAccessGuard.canAccessFile(activity, it.file) }.toMutableList()
        }

        lateinit var adapter: FavoriteComicAdapter
        lateinit var session: PanelSession
        val sourceValidator = isSourceValid ?: { true }
        session = PanelSession(
            ordinaryOnly = ordinaryOnly,
            epoch = epoch,
            isSourceValid = sourceValidator,
            onDataChanged = onOrdinaryDataChanged,
            onCloseResources = {
                adapter.close()
                if (favoriteComicAdapter === adapter) {
                    favoriteComicAdapter = null
                    favoriteComicsPopupWindow = null
                }
            }
        )

        adapter = FavoriteComicAdapter(
            context = activity,
            items = favoriteItems,
            onItemClick = { item ->
                if (ordinaryOnly) {
                    val target = ordinaryTargets[item.file.absolutePath]
                    val preValid = activeSession === session &&
                        !session.closed &&
                        epoch == PrivacySessionManager.sessionEpoch &&
                        sourceValidator() &&
                        target != null &&
                        PrivacyAccessGuard.verifyOrdinaryBookForRemoval(activity, target)
                    if (preValid) {
                        session.suppressCloseRefresh = true
                        dismissSidePanels()
                        if (epoch == PrivacySessionManager.sessionEpoch &&
                            sourceValidator() &&
                            PrivacyAccessGuard.verifyOrdinaryBookForRemoval(activity, target)
                        ) {
                            requireNotNull(onOrdinaryItemClick).invoke(item)
                        } else {
                            requireNotNull(onOrdinaryDataChanged).invoke()
                        }
                    } else {
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                } else if (isAuthorized(epoch, item.file)) {
                    dismissSidePanels()
                    onOpenMangaPreview(item.file)
                }
            },
            onJumpToPath = { item ->
                if (ordinaryOnly) {
                    val target = ordinaryTargets[item.file.absolutePath]
                    val preValid = activeSession === session &&
                        !session.closed &&
                        epoch == PrivacySessionManager.sessionEpoch &&
                        sourceValidator() &&
                        target != null &&
                        PrivacyAccessGuard.verifyOrdinaryBookForRemoval(activity, target)
                    if (preValid) {
                        session.suppressCloseRefresh = true
                        dismissSidePanels()
                        if (epoch == PrivacySessionManager.sessionEpoch &&
                            sourceValidator() &&
                            PrivacyAccessGuard.verifyOrdinaryBookForRemoval(activity, target)
                        ) {
                            requireNotNull(onOrdinaryJumpToPath).invoke(item)
                        } else {
                            requireNotNull(onOrdinaryDataChanged).invoke()
                        }
                    } else {
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                } else if (isAuthorized(epoch, item.file)) {
                    dismissSidePanels()
                    onJumpToDirectory(item.file.absolutePath)
                }
            },
            onItemsEmptyChanged = { isEmpty ->
                listFavoriteComics.visibility = if (isEmpty) View.GONE else View.VISIBLE
                tvFavoriteComicsEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
                if (ordinaryOnly && activeSession === session && !session.closed) {
                    session.notifiedMutationSinceOpen = true
                    session.forceNotifyOnClose = false
                    if (epoch == PrivacySessionManager.sessionEpoch && sourceValidator()) {
                        requireNotNull(onOrdinaryDataChanged).invoke()
                    }
                }
            },
            canUseItem = { item ->
                if (ordinaryOnly) {
                    activeSession === session &&
                        !session.closed &&
                        epoch == PrivacySessionManager.sessionEpoch &&
                        sourceValidator()
                } else {
                    isAuthorized(epoch, item.file)
                }
            },
            ordinaryOnly = ordinaryOnly,
            isOrdinaryProgressAvailable = isOrdinaryProgressAvailable ?: { true },
            ordinaryTargets = if (ordinaryOnly) ordinaryTargets else null,
            onOrdinaryInvalidated = if (ordinaryOnly) {
                {
                    if (activeSession === session && !session.closed) {
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                }
            } else null,
            onOrdinaryDeleteFailed = if (ordinaryOnly) {
                {
                    if (activeSession === session && !session.closed) {
                        Toast.makeText(activity, R.string.favorite_comics_read_failed, Toast.LENGTH_SHORT).show()
                        session.forceNotifyOnClose = true
                        dismissSession(session)
                    }
                }
            } else null
        )

        listFavoriteComics.layoutManager = LinearLayoutManager(activity)
        listFavoriteComics.addItemDecoration(InsetDividerItemDecoration(activity))
        listFavoriteComics.adapter = adapter
        listFavoriteComics.visibility = if (favoriteItems.isEmpty()) View.GONE else View.VISIBLE
        tvFavoriteComicsEmpty.visibility = if (favoriteItems.isEmpty()) View.VISIBLE else View.GONE
        btnClearFavoriteComics.setOnClickListener {
            if (ordinaryOnly && (
                    activeSession !== session || session.closed ||
                        epoch != PrivacySessionManager.sessionEpoch || !sourceValidator()
                    )
            ) {
                return@setOnClickListener
            }
            AlertDialog.Builder(activity)
                .setTitle(R.string.clear_favorite_comics_title)
                .setMessage(R.string.clear_favorite_comics_message)
                .setPositiveButton(R.string.yes) { _, _ ->
                    if (ordinaryOnly) {
                        if (activeSession !== session || session.closed ||
                            epoch != PrivacySessionManager.sessionEpoch || !sourceValidator()
                        ) {
                            return@setPositiveButton
                        }
                        val snapshot = favoriteItems.toList()
                        val cleared = clearOrdinaryBooks(
                            items = snapshot,
                            targets = ordinaryTargets,
                            itemFile = { it.file },
                            itemTimestamp = { it.addedAt },
                            removeBatchFromStore = { requests ->
                                FavoriteComicStore.removeOrdinaryItems(activity, requests)
                            },
                            verifyGoneFromStore = { removed ->
                                val removedPaths = removed.mapTo(mutableSetOf()) { it.file.absolutePath }
                                val remaining = FavoriteComicStore.itemsOrNull(activity) {
                                    it.absolutePath in removedPaths
                                } ?: return@clearOrdinaryBooks false
                                removed.none { removedItem ->
                                    remaining.any {
                                        it.file.absolutePath == removedItem.file.absolutePath &&
                                            it.addedAt == removedItem.addedAt
                                    }
                                }
                            }
                        )
                        if (cleared) {
                            adapter.clearItems()
                        } else {
                            Toast.makeText(activity, R.string.favorite_comics_read_failed, Toast.LENGTH_SHORT).show()
                            session.forceNotifyOnClose = true
                            dismissSession(session)
                        }
                    } else if (epoch == PrivacySessionManager.sessionEpoch) {
                        if (PrivacySessionManager.isUnlocked) FavoriteComicStore.clear(activity)
                        else FavoriteComicStore.removeFiles(
                            activity,
                            favoriteItems.filter { isAuthorized(epoch, it.file) }.mapTo(HashSet()) { it.file.absolutePath }
                        )
                        adapter.clearItems()
                        onListChanged()
                    }
                }
                .setNegativeButton(R.string.no, null)
                .showClearConfirmation(epoch, session)
        }

        dismissSidePanels()
        showReadingHistoryScrim()
        activeSession = session
        favoriteComicAdapter = adapter
        favoriteComicsPopupWindow = showPanel(rootView, content, panelWidth, session)
    }

    private inline fun <T> clearOrdinaryBooks(
        items: List<T>,
        targets: MutableMap<String, PrivacyAccessGuard.OrdinaryBookRemovalTarget>,
        itemFile: (T) -> File,
        itemTimestamp: (T) -> Long,
        removeBatchFromStore: (List<Pair<PrivacyAccessGuard.OrdinaryBookRemovalTarget, Long>>) -> Set<Pair<String, Long>>,
        verifyGoneFromStore: (List<T>) -> Boolean
    ): Boolean {
        var allRemoved = true
        val requests = mutableListOf<Pair<PrivacyAccessGuard.OrdinaryBookRemovalTarget, Long>>()
        for (item in items) {
            val key = itemFile(item).absolutePath
            val target = targets[key]
            if (target == null || !PrivacyAccessGuard.verifyOrdinaryBookForRemoval(activity, target)) {
                allRemoved = false
                continue
            }
            requests.add(target to itemTimestamp(item))
        }
        val removedKeys = removeBatchFromStore(requests)
        for (item in items) {
            val key = itemFile(item).absolutePath
            if ((key to itemTimestamp(item)) in removedKeys) {
                targets.remove(key)
            } else {
                allRemoved = false
            }
        }
        if (!verifyGoneFromStore(items)) {
            allRemoved = false
        }
        return allRemoved
    }

    private class ProtectedPanel(
        val dialog: Dialog,
        val session: PanelSession
    )

    private fun showPanel(root: View, content: View, width: Int, session: PanelSession): PopupWindow? {
        val panelElevation = activity.dpToPx(READING_HISTORY_PANEL_ELEVATION_DP).toFloat()
        if (!PrivacySessionManager.isUnlocked) {
            return PopupWindow(content, width, ViewGroup.LayoutParams.MATCH_PARENT, true).apply {
                isOutsideTouchable = true
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                animationStyle = R.style.Animation_ComicLab_ReadingHistoryPanel
                elevation = panelElevation
                setOnDismissListener { finishSessionDismissal(session) }
                showAtLocation(root, Gravity.END or Gravity.TOP, 0, 0)
            }
        }

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(content)
            setCanceledOnTouchOutside(true)
        }
        checkNotNull(dialog.window).apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setWindowAnimations(R.style.Animation_ComicLab_ReadingHistoryPanel)
            setGravity(Gravity.END or Gravity.TOP)
            setLayout(width, ViewGroup.LayoutParams.MATCH_PARENT)
            decorView.elevation = panelElevation
        }
        val panel = ProtectedPanel(dialog, session)
        protectedPanel = panel
        dialog.setOnDismissListener { finishProtectedPanelDismissal(panel) }
        dialog.show()
        return null
    }

    private fun finishProtectedPanelDismissal(panel: ProtectedPanel) {
        if (protectedPanel !== panel) return
        protectedPanel = null
        finishSessionDismissal(panel.session)
    }

    private fun finishSessionDismissal(session: PanelSession) {
        if (session.closed) return
        session.closed = true
        session.clearDialog?.let { dialog ->
            session.clearDialog = null
            if (clearConfirmation === dialog) {
                clearConfirmation = null
            }
            dialog.dismiss()
        }
        session.onCloseResources()
        if (activeSession === session) {
            activeSession = null
            hideReadingHistoryScrim()
        }
        if (session.ordinaryOnly) {
            val shouldNotify = !session.suppressCloseRefresh &&
                (session.forceNotifyOnClose || !session.notifiedMutationSinceOpen)
            if (shouldNotify &&
                session.epoch == PrivacySessionManager.sessionEpoch &&
                session.isSourceValid()
            ) {
                session.onDataChanged?.invoke()
            }
        } else {
            onListChanged()
        }
    }

    private fun dismissSession(session: PanelSession) {
        if (activeSession === session) {
            dismissSidePanels()
        } else {
            finishSessionDismissal(session)
        }
    }

    private fun AlertDialog.Builder.showClearConfirmation(epoch: Long, session: PanelSession) {
        if (epoch != PrivacySessionManager.sessionEpoch || activeSession !== session || session.closed) return
        clearConfirmation?.dismiss()
        clearConfirmation = createRounded().also { dialog ->
            if (PrivacySessionManager.isUnlocked) {
                checkNotNull(dialog.window).addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            session.clearDialog = dialog
            dialog.setOnDismissListener {
                if (clearConfirmation === dialog) {
                    clearConfirmation = null
                }
                if (session.clearDialog === dialog) {
                    session.clearDialog = null
                }
            }
            dialog.show()
        }
    }

    internal fun hasActivePanel(): Boolean =
        activeSession != null ||
            protectedPanel?.dialog?.isShowing == true ||
            readingHistoryPopupWindow?.isShowing == true ||
            favoritePathsPopupWindow?.isShowing == true ||
            favoriteComicsPopupWindow?.isShowing == true

    internal fun dismissSidePanels() {
        val currentSession = activeSession
        clearConfirmation?.dismiss()
        clearConfirmation = null
        protectedPanel?.let { panel ->
            panel.dialog.dismiss()
            finishProtectedPanelDismissal(panel)
        }
        dismissReadingHistoryPanel()
        dismissFavoriteComicsPanel()
        dismissFavoritePathsPanel()
        currentSession?.let(::finishSessionDismissal)
    }

    internal fun dismissSidePanelsImmediately() {
        clearConfirmation?.window?.decorView?.visibility = View.INVISIBLE
        protectedPanel?.dialog?.window?.apply {
            decorView.visibility = View.INVISIBLE
            setWindowAnimations(0)
        }
        listOf(readingHistoryPopupWindow, favoritePathsPopupWindow, favoriteComicsPopupWindow).forEach { popup ->
            popup?.contentView?.visibility = View.INVISIBLE
            popup?.animationStyle = 0
        }
        dismissSidePanels()
    }

    private fun isAuthorized(epoch: Long, file: File): Boolean =
        epoch == PrivacySessionManager.sessionEpoch && PrivacyAccessGuard.canAccessFile(activity, file)

    private fun dismissReadingHistoryPanel() {
        readingHistoryPopupWindow?.dismiss()
        readingHistoryPopupWindow = null
        readingHistoryAdapter?.close()
        readingHistoryAdapter = null
        hideReadingHistoryScrim()
    }

    private fun dismissFavoritePathsPanel() {
        favoritePathsPopupWindow?.dismiss()
        favoritePathsPopupWindow = null
        favoritePathAdapter?.close()
        favoritePathAdapter = null
        hideReadingHistoryScrim()
    }

    private fun dismissFavoriteComicsPanel() {
        favoriteComicsPopupWindow?.dismiss()
        favoriteComicsPopupWindow = null
        favoriteComicAdapter?.close()
        favoriteComicAdapter = null
        hideReadingHistoryScrim()
    }

    private fun showReadingHistoryScrim() {
        readingHistoryScrim.animate().cancel()
        isReadingHistoryScrimFadingOut = false
        if (readingHistoryScrim.visibility != View.VISIBLE) {
            readingHistoryScrim.alpha = 0f
            readingHistoryScrim.visibility = View.VISIBLE
        }
        readingHistoryScrim.animate()
            .alpha(1f)
            .setDuration(READING_HISTORY_PANEL_ENTER_ANIMATION_MS)
            .start()
    }

    private fun hideReadingHistoryScrim() {
        if (readingHistoryScrim.visibility != View.VISIBLE || isReadingHistoryScrimFadingOut) {
            return
        }
        isReadingHistoryScrimFadingOut = true
        readingHistoryScrim.animate().cancel()
        readingHistoryScrim.animate()
            .alpha(0f)
            .setDuration(READING_HISTORY_PANEL_EXIT_ANIMATION_MS)
            .withEndAction {
                readingHistoryScrim.visibility = View.GONE
                isReadingHistoryScrimFadingOut = false
            }
            .start()
    }

    companion object {
        private const val MIN_READING_HISTORY_PANEL_WIDTH_DP = 180
        private const val READING_HISTORY_PANEL_ELEVATION_DP = 8
        private const val READING_HISTORY_PANEL_ENTER_ANIMATION_MS = 180L
        private const val READING_HISTORY_PANEL_EXIT_ANIMATION_MS = 150L
        private const val READING_HISTORY_DATE_HEADER_VIEW_TYPE = 0
    }
}

package com.example.comiclab

import com.example.comiclab.core.concurrent.BoundedKeyedTaskQueue
import com.example.comiclab.ui.common.SystemBars
import com.example.comiclab.ui.common.RoundedPopupMenu
import com.example.comiclab.ui.common.createRounded
import com.example.comiclab.ui.privacy.ReaderSourcePrivacy

import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.core.store.FavoriteComicStore
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.comiclab.ui.browser.applyReadingProgressBarTint
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal fun archivePreviewDecodeWindow(
    firstVisibleIndex: Int,
    lastVisibleIndex: Int,
    totalCount: Int,
    columnCount: Int,
    overscanRows: Int = 1
): IntRange? {
    if (totalCount <= 0 || columnCount <= 0 || overscanRows < 0 ||
        firstVisibleIndex < 0 || firstVisibleIndex >= totalCount || lastVisibleIndex < firstVisibleIndex
    ) {
        return null
    }

    val lastIndex = lastVisibleIndex.coerceAtMost(totalCount - 1)
    val firstRow = firstVisibleIndex / columnCount
    val lastRow = lastIndex / columnCount
    val firstIndex = (firstRow - overscanRows).coerceAtLeast(0) * columnCount
    val endExclusive = ((lastRow + overscanRows + 1) * columnCount).coerceAtMost(totalCount)
    return firstIndex until endExclusive
}

class MangaPreviewActivity : AppCompatActivity() {

    private lateinit var imgCover: ImageView
    private lateinit var tvComicName: TextView
    private lateinit var tvComicFileSize: TextView
    private lateinit var btnFullRead: ImageButton
    private lateinit var btnFavoriteComic: ImageButton
    private lateinit var btnExitPreview: ImageButton
    private lateinit var progressReading: ProgressBar
    private lateinit var tvReadingProgress: TextView
    private lateinit var gridPreview: FrameLayout
    private lateinit var scrollPreview: ScrollView
    private lateinit var btnTogglePreview: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvFavoriteError: TextView

    private var archiveFile: File? = null
    private var pagePopup: android.widget.PopupWindow? = null
    private val sourcePrivacy = ReaderSourcePrivacy(this) {
        pagePopup?.dismiss()
        previewTasks.close()
    }
    private val readingProgressListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (isPreviewActive()) updateReadingProgress()
    }
    private var imageEntries: List<String> = emptyList()
    private var previewPageCount = 0
    private val previewCells = mutableMapOf<Int, ImageView>()
    private val previewImageMargin by lazy { resources.getDimensionPixelSize(R.dimen.preview_image_margin) }
    private val previewImageHeight by lazy { resources.getDimensionPixelSize(R.dimen.preview_image_height) }
    private val previewRowHeight get() = previewImageHeight + 2 * previewImageMargin
    private var showingAll = false
    private val archiveOperationLock = Any()
    @Volatile
    private var archiveGeneration = 0
    @Volatile
    private var coverGeneration = 0
    @Volatile
    private var gridGeneration = 0
    @Volatile
    private var destroyed = false
    private var deletePreviewInProgress = false
    private val decodedPreviewIndices = mutableSetOf<Int>()
    private var gridPreviewDecodeRunning = false
    private var gridPreviewDecodeWindowDirty = false
    private val latestPreviewTaskKeys = ConcurrentHashMap<String, String>()
    private val previewTaskSequence = AtomicLong(0L)
    private val previewTasks = BoundedKeyedTaskQueue(
        threadCount = PREVIEW_THREAD_COUNT,
        queueCapacity = PREVIEW_TASK_QUEUE_CAPACITY
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_manga_preview)
        SystemBars.fitContentBelowSystemBars(
            this,
            findViewById<View>(R.id.main),
            findViewById<View>(R.id.statusBarBackground),
            statusBarColorResId = R.color.comiclab_file_picker_background,
            lightStatusBars = true
        )

        imgCover = findViewById(R.id.imgCover)
        tvComicName = findViewById(R.id.tvComicName)
        tvComicFileSize = findViewById(R.id.tvComicFileSize)
        btnFullRead = findViewById(R.id.btnFullRead)
        btnFavoriteComic = findViewById(R.id.btnFavoriteComic)
        btnExitPreview = findViewById(R.id.btnExitPreview)
        progressReading = findViewById(R.id.progressReading)
        tvReadingProgress = findViewById(R.id.tvReadingProgress)
        gridPreview = findViewById(R.id.gridPreview)
        scrollPreview = findViewById(R.id.main)
        btnTogglePreview = findViewById(R.id.btnTogglePreview)
        tvStatus = findViewById(R.id.tvStatus)
        tvFavoriteError = findViewById(R.id.tvFavoriteError)
        updatePageActions()
        scrollPreview.setOnScrollChangeListener { _, _, _, _, _ ->
            requestVisiblePreviewDecode()
        }
        gridPreview.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
                gridPreview.post { requestVisiblePreviewDecode() }
            }
        }

        val path = intent.getStringExtra(EXTRA_ARCHIVE_PATH)
        val file = path?.let(::File)
        if (file != null && !sourcePrivacy.bind(file)) return
        if (file == null || (!file.isFile && !ComicArchive.hasPendingArchiveReplacement(file))) {
            showError(getString(R.string.message_invalid_file))
            return
        }

        archiveFile = file
        tvComicName.text = file.nameWithoutExtension
        tvComicFileSize.text = CommonFunc.formatFileSize(file.length())

        btnFavoriteComic.setOnClickListener {
            if (!sourcePrivacy.checkAccess()) return@setOnClickListener
            if (!file.isFile || deletePreviewInProgress) {
                updateFavoriteButton()
                return@setOnClickListener
            }
            val favorite = FavoriteComicStore.favoriteState(this, file)
            if (favorite == null) {
                updateFavoriteButton()
                return@setOnClickListener
            }
            val message = if (favorite) {
                FavoriteComicStore.remove(this, file)
                R.string.favorite_comic_removed
            } else {
                when (FavoriteComicStore.record(this, file)) {
                    FavoriteComicStore.RecordResult.ADDED,
                    FavoriteComicStore.RecordResult.ALREADY_EXISTS -> R.string.favorite_comic_added
                    FavoriteComicStore.RecordResult.LIMIT_REACHED -> R.string.favorite_comic_limit_reached
                    FavoriteComicStore.RecordResult.INVALID -> R.string.unsupported_archive_format
                    FavoriteComicStore.RecordResult.STORAGE_ERROR -> R.string.stored_collection_unreadable
                }
            }
            updateFavoriteButton()
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }

        btnFullRead.setOnClickListener {
            handleReadClick(file)
        }

        btnExitPreview.setOnClickListener {
            returnToFileBrowser()
        }

        btnTogglePreview.setOnClickListener {
            if (!canUsePreviewPages()) return@setOnClickListener
            showingAll = !showingAll
            renderPreviewGrid()
        }

        loadArchive(file)
    }

    override fun onStart() {
        super.onStart()
        if (!sourcePrivacy.checkAccess()) return
        ReaderProgressStore.registerChangeListener(this, readingProgressListener)
    }

    override fun onStop() {
        ReaderProgressStore.unregisterChangeListener(this, readingProgressListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (!sourcePrivacy.checkAccess()) return
        updateReadingProgress()
        updateFavoriteButton()
    }

    private fun updateFavoriteButton() {
        val file = archiveFile
        val available = file != null && file.isFile && !deletePreviewInProgress
        val favorite = file?.takeIf { available }?.let { FavoriteComicStore.favoriteState(this, it) }
        val readError = available && favorite == null
        btnFavoriteComic.isEnabled = available && !readError
        btnFavoriteComic.alpha = if (btnFavoriteComic.isEnabled) 1f else 0.38f
        btnFavoriteComic.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (favorite == true) R.color.comiclab_accent else R.color.comiclab_icon)
        )
        btnFavoriteComic.setContentDescription(
            getString(if (readError) R.string.preview_favorite_unreadable else if (favorite == true) R.string.cancel_favorite else R.string.favorite_comic_action)
        )
        tvFavoriteError.visibility = if (readError) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        destroyed = true
        sourcePrivacy.close()
        pagePopup?.dismiss()
        pagePopup = null
        archiveGeneration++
        coverGeneration++
        gridGeneration++
        previewTasks.close()
        latestPreviewTaskKeys.clear()
        clearPreviewGrid()
        super.onDestroy()
    }

    private fun loadArchive(file: File) {
        val generation = ++archiveGeneration
        invalidatePreviewDecodes()
        imageEntries = emptyList()
        imgCover.setImageDrawable(null)
        imgCover.visibility = View.INVISIBLE
        clearPreviewGrid()
        updateReadingProgress()
        updatePageActions()
        tvStatus.text = getString(R.string.loading_preview)
        tvStatus.visibility = View.VISIBLE
        btnTogglePreview.visibility = View.GONE

        executePreviewTask(ARCHIVE_TASK_KEY, replaceQueued = true) { isActive ->
            val result = runCatching {
                synchronized(archiveOperationLock) {
                    ComicArchive.imageEntries(file)
                }
            }
            if (!isActive()) {
                return@executePreviewTask
            }

            runOnUiThread {
                if (!isPreviewActive() || generation != archiveGeneration) {
                    return@runOnUiThread
                }

                updateFavoriteButton()

                val entries = result.getOrElse {
                    showError(getString(R.string.unsupported_archive_format))
                    return@runOnUiThread
                }

                if (entries.isEmpty()) {
                    showError(getString(R.string.no_preview_images))
                    return@runOnUiThread
                }

                imageEntries = entries
                tvComicFileSize.text = CommonFunc.formatFileSize(file.length())
                tvStatus.visibility = View.INVISIBLE
                imgCover.visibility = View.VISIBLE
                updateReadingProgress()
                updatePageActions()
                loadCover(entries.first())
                renderPreviewGrid()
            }
        }
    }

    private fun canUsePreviewPages(): Boolean = imageEntries.isNotEmpty() && !deletePreviewInProgress && isPreviewActive()

    private fun updatePageActions() {
        btnFullRead.visibility = if (imageEntries.isEmpty()) View.GONE else View.VISIBLE
        btnFullRead.isEnabled = canUsePreviewPages()
        btnTogglePreview.isEnabled = btnFullRead.isEnabled
    }

    private fun updateReadingProgress() {
        val file = archiveFile
        val totalCount = imageEntries.size
        if (file == null || totalCount <= 0) {
            progressReading.max = 0
            progressReading.progress = 0
            applyReadingProgressBarTint(progressReading, completed = false)
            tvReadingProgress.text = getString(R.string.preview_reading_progress, 0, 0)
            return
        }

        val readCount = MangaReaderActivity.savedReadingPageCount(this, file, totalCount)
        progressReading.max = totalCount
        progressReading.progress = readCount
        applyReadingProgressBarTint(progressReading, completed = readCount >= totalCount)
        tvReadingProgress.text = getString(R.string.preview_reading_progress, readCount, totalCount)
    }

    private fun loadCover(entryName: String) {
        val file = archiveFile ?: return
        val generation = ++coverGeneration

        executePreviewTask(COVER_TASK_KEY, replaceQueued = true) { isActive ->
            val bitmap = runCatching {
                synchronized(archiveOperationLock) {
                    ComicArchive.decodeImage(file, entryName, COVER_IMAGE_MAX_SIZE, cacheDir)
                }
            }.getOrNull()
            if (!isActive()) {
                bitmap?.recycle()
                return@executePreviewTask
            }

            runOnUiThread {
                if (isPreviewActive() && generation == coverGeneration && bitmap != null) {
                    imgCover.setImageBitmap(bitmap)
                } else {
                    bitmap?.recycle()
                }
            }
        }
    }

    private fun invalidatePreviewDecodes() {
        coverGeneration++
        cancelLatestPreviewTask(COVER_TASK_KEY)
        invalidateGridDecode()
    }

    private fun invalidateGridDecode() {
        gridGeneration++
        cancelLatestPreviewTask(GRID_TASK_KEY)
        gridPreviewDecodeRunning = false
        gridPreviewDecodeWindowDirty = false
    }

    private fun clearPreviewGrid() {
        updatePreviewCells(IntRange.EMPTY)
        setPreviewPageCount(0)
    }

    private fun setPreviewPageCount(count: Int) {
        previewPageCount = count
        // Keep the full scroll range while mounting only the thumbnails near the viewport.
        val rows = if (count == 0) 0 else (count - 1) / PREVIEW_COLUMNS + 1
        val height = rows * previewRowHeight
        if (gridPreview.layoutParams.height != height) {
            gridPreview.layoutParams = gridPreview.layoutParams.apply { this.height = height }
        }
    }

    private fun renderPreviewGrid() {
        if (archiveFile == null || !canUsePreviewPages()) return
        invalidateGridDecode()
        val generation = gridGeneration
        setPreviewPageCount(if (showingAll) imageEntries.size else minOf(imageEntries.size, DEFAULT_PREVIEW_COUNT))

        tvStatus.text = getString(R.string.loading_preview)
        tvStatus.visibility = View.VISIBLE

        btnTogglePreview.text = if (showingAll) {
            getString(R.string.collapse_preview)
        } else {
            getString(R.string.preview_all)
        }
        btnTogglePreview.visibility = if (imageEntries.size > DEFAULT_PREVIEW_COUNT) {
            View.VISIBLE
        } else {
            View.GONE
        }

        gridPreview.post { requestVisiblePreviewDecode(generation) }
    }

    private fun requestVisiblePreviewDecode(generation: Int = gridGeneration) {
        if (!isPreviewActive() || generation != gridGeneration || !canUsePreviewPages()) return
        val file = archiveFile ?: return
        val visibleIndices = visiblePreviewIndices()
        val window = archivePreviewDecodeWindow(
            firstVisibleIndex = visibleIndices.first,
            lastVisibleIndex = visibleIndices.last,
            totalCount = previewPageCount,
            columnCount = PREVIEW_COLUMNS
        ) ?: IntRange.EMPTY
        updatePreviewCells(window)
        val orderedWindow = visibleIndices + window.filterNot { it in visibleIndices }
        val indicesToDecode = orderedWindow.filterNot(decodedPreviewIndices::contains)
        if (indicesToDecode.isEmpty()) {
            hidePreviewLoading(generation)
            return
        }
        tvStatus.visibility = View.VISIBLE
        if (gridPreviewDecodeRunning) {
            gridPreviewDecodeWindowDirty = true
            return
        }

        gridPreviewDecodeRunning = true
        gridPreviewDecodeWindowDirty = false
        val entriesToDecode = indicesToDecode.mapNotNull(imageEntries::getOrNull)
        if (entriesToDecode.isEmpty()) {
            gridPreviewDecodeRunning = false
            hidePreviewLoading(generation)
            return
        }
        val indicesByEntry = indicesToDecode.zip(entriesToDecode)
            .groupBy(keySelector = { it.second }, valueTransform = { it.first })

        executePreviewTask(
            taskKey = GRID_TASK_KEY,
            replaceQueued = true,
            onRejected = {
                if (generation == gridGeneration) {
                    gridPreviewDecodeRunning = false
                    hidePreviewLoading(generation)
                }
            }
        ) { isActive ->
            try {
                synchronized(archiveOperationLock) {
                    ComicArchive.decodeImages(file, entriesToDecode, PREVIEW_IMAGE_MAX_SIZE, cacheDir) { entryName, bitmap ->
                        if (!isActive() || !isPreviewActive() || generation != gridGeneration) {
                            bitmap?.recycle()
                            return@decodeImages false
                        }

                        val indices = indicesByEntry[entryName].orEmpty()
                        runOnUiThread {
                            if (!isPreviewActive() || generation != gridGeneration) {
                                bitmap?.recycle()
                                return@runOnUiThread
                            }
                            var displayed = false
                            for (index in indices) {
                                val view = previewCells[index] ?: continue
                                decodedPreviewIndices += index
                                if (bitmap != null) {
                                    view.setImageBitmap(bitmap)
                                    displayed = true
                                }
                            }
                            if (!displayed) bitmap?.recycle()
                            if (displayed && indices.any { it in visiblePreviewIndices() }) {
                                tvStatus.visibility = View.INVISIBLE
                            }
                        }
                        true
                    }
                }
            } finally {
                runOnUiThread {
                    if (isPreviewActive() && generation == gridGeneration) {
                        gridPreviewDecodeRunning = false
                        if (gridPreviewDecodeWindowDirty) {
                            gridPreviewDecodeWindowDirty = false
                            requestVisiblePreviewDecode(generation)
                        } else {
                            tvStatus.visibility = View.INVISIBLE
                        }
                    }
                }
            }
        }
    }

    private fun visiblePreviewIndices(): IntRange {
        val visibleRect = Rect()
        if (gridPreview.width <= 0 || !gridPreview.getLocalVisibleRect(visibleRect) || visibleRect.isEmpty) {
            return IntRange.EMPTY
        }
        val start = visibleRect.top.coerceAtLeast(0) / previewRowHeight * PREVIEW_COLUMNS
        val end = ((visibleRect.bottom - 1) / previewRowHeight + 1) * PREVIEW_COLUMNS
        return start until minOf(previewPageCount, end)
    }

    private fun hidePreviewLoading(generation: Int) {
        runOnUiThread {
            if (isPreviewActive() && generation == gridGeneration && canUsePreviewPages()) {
                tvStatus.visibility = View.INVISIBLE
            }
        }
    }

    private fun updatePreviewCells(window: IntRange) {
        val reusableCells = ArrayDeque<ImageView>()
        val attached = previewCells.iterator()
        while (attached.hasNext()) {
            val (index, view) = attached.next()
            if (index in window) continue
            gridPreview.removeView(view)
            view.setImageDrawable(null)
            decodedPreviewIndices.remove(index)
            reusableCells.addLast(view)
            attached.remove()
        }

        for (index in window) {
            val view = previewCells[index]
            val column = index % PREVIEW_COLUMNS
            val start = column * gridPreview.width / PREVIEW_COLUMNS + previewImageMargin
            val end = (column + 1) * gridPreview.width / PREVIEW_COLUMNS - previewImageMargin
            val width = (end - start).coerceAtLeast(1)
            val layout = view?.layoutParams as? FrameLayout.LayoutParams
            if (layout?.width == width && layout.marginStart == start) continue

            val params = FrameLayout.LayoutParams(width, previewImageHeight, Gravity.TOP or Gravity.START)
            params.marginStart = start
            params.topMargin = index / PREVIEW_COLUMNS * previewRowHeight + previewImageMargin
            if (view == null) {
                val cell = reusableCells.removeFirstOrNull() ?: createPreviewCell()
                cell.tag = index
                previewCells[index] = cell
                gridPreview.addView(cell, params)
            } else {
                view.layoutParams = params
            }
        }
    }

    private fun createPreviewCell() = ImageView(this).apply {
        setBackgroundColor(android.graphics.Color.BLACK)
        scaleType = ImageView.ScaleType.FIT_CENTER
        adjustViewBounds = false
        isFocusable = true
        setOnClickListener {
            val index = tag as? Int ?: return@setOnClickListener
            showPreviewImageMenu(this, index)
        }
    }

    private fun showPreviewImageMenu(anchor: View, imageIndex: Int) {
        if (!canUsePreviewPages()) return
        val file = archiveFile ?: return
        val entryName = imageEntries.getOrNull(imageIndex) ?: return

        pagePopup?.dismiss()
        pagePopup = RoundedPopupMenu.show(
            context = this,
            anchor = anchor,
            widthDp = 148,
            items = listOf(
                RoundedPopupMenu.Item(getString(R.string.jump)) {
                    if (imageEntries.getOrNull(imageIndex) == entryName) {
                        openMangaReader(file, startFromBeginning = false, startPageIndex = imageIndex)
                    }
                },
                RoundedPopupMenu.Item(getString(R.string.delete)) {
                    if (!canUsePreviewPages() || imageEntries.getOrNull(imageIndex) != entryName) return@Item
                    if (ComicArchive.isPdf(file)) {
                        Toast.makeText(
                            this@MangaPreviewActivity,
                            R.string.delete_pdf_page_unsupported,
                            Toast.LENGTH_SHORT
                        ).show()
                    } else if (!ComicArchive.canDeleteEntry(file)) {
                        Toast.makeText(
                            this@MangaPreviewActivity,
                            R.string.delete_archive_image_unsupported,
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        confirmDeletePreviewImage(file, entryName)
                    }
                }
            )
        )
    }

    private fun confirmDeletePreviewImage(file: File, entryName: String) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.delete_archive_image_title)
            .setMessage(getString(R.string.delete_archive_image_message))
            .setPositiveButton(R.string.yes) { _, _ ->
                deletePreviewImage(file, entryName)
            }
            .setNegativeButton(R.string.no, null)
            .createRounded()
        sourcePrivacy.showDialog(dialog)
    }

    private fun deletePreviewImage(file: File, entryName: String) {
        if (!canUsePreviewPages() || entryName !in imageEntries) return
        if (ComicArchive.isPdf(file)) {
            Toast.makeText(this, R.string.delete_pdf_page_unsupported, Toast.LENGTH_SHORT).show()
            return
        }

        if (!ComicArchive.canDeleteEntry(file)) {
            Toast.makeText(this, R.string.delete_archive_image_unsupported, Toast.LENGTH_SHORT).show()
            return
        }

        deletePreviewInProgress = true
        updateFavoriteButton()
        updatePageActions()
        archiveGeneration++
        invalidatePreviewDecodes()
        tvStatus.text = getString(R.string.deleting_archive_image)
        tvStatus.visibility = View.VISIBLE

        executePreviewTask(
            taskKey = DELETE_TASK_KEY,
            onRejected = { runOnUiThread { finishPreviewDeletion(file, deleted = false) } }
        ) { _ ->
            val deleted = runCatching {
                synchronized(archiveOperationLock) {
                    ComicArchive.deleteImagePage(applicationContext, file, entryName)
                }
            }.getOrDefault(false)

            runOnUiThread { finishPreviewDeletion(file, deleted) }
        }
    }

    private fun finishPreviewDeletion(file: File, deleted: Boolean) {
        if (!isPreviewActive()) return
        deletePreviewInProgress = false
        updateFavoriteButton()

        if (deleted) {
            tvComicFileSize.text = CommonFunc.formatFileSize(file.length())
            loadArchive(file)
        } else {
            updatePageActions()
            tvStatus.text = getString(R.string.loading_preview)
            tvStatus.visibility = View.INVISIBLE
            if (imgCover.drawable == null) imageEntries.firstOrNull()?.let(::loadCover)
            requestVisiblePreviewDecode()
        }
        val message = if (deleted) R.string.delete_archive_image_success else R.string.delete_archive_image_failed
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun showError(message: String) {
        tvStatus.text = message
        tvStatus.visibility = View.VISIBLE
        btnTogglePreview.visibility = View.GONE
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun returnToFileBrowser() {
        if (!isTaskRoot) {
            finish()
            return
        }

        val intent = Intent(this, MainActivity::class.java)
        startActivity(intent)
        finish()
    }

    private fun handleReadClick(file: File) {
        if (!canUsePreviewPages()) return
        if (MangaReaderActivity.hasSavedReadingProgress(this, file)) {
            showReadingProgressDialog(file)
        } else {
            openMangaReader(file, startFromBeginning = false)
        }
    }

    private fun showReadingProgressDialog(file: File) {
        val content = layoutInflater.inflate(R.layout.dialog_reader_progress, null)
        val dialog = AlertDialog.Builder(this)
            .setView(content)
            .create()

        content.findViewById<View>(R.id.btnContinueReading).setOnClickListener {
            dialog.dismiss()
            openMangaReader(file, startFromBeginning = false)
        }
        content.findViewById<View>(R.id.btnReadFromBeginning).setOnClickListener {
            dialog.dismiss()
            openMangaReader(file, startFromBeginning = true)
        }

        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
        }
        sourcePrivacy.showDialog(dialog)
    }

    private fun openMangaReader(
        file: File,
        startFromBeginning: Boolean,
        startPageIndex: Int = NO_EXPLICIT_START_PAGE
    ) {
        if (!canUsePreviewPages()) return
        val targetActivity = if (ComicArchive.isPdf(file)) {
            MangaReaderActivity::class.java
        } else {
            MangaReaderPrepareActivity::class.java
        }
        val intent = Intent(this, targetActivity).apply {
            putExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH, file.absolutePath)
            putExtra(MangaReaderActivity.EXTRA_START_FROM_BEGINNING, startFromBeginning)
            putExtra(MangaReaderActivity.EXTRA_START_PAGE_INDEX, startPageIndex)
        }
        if (!ReaderSourcePrivacy.authorizeLaunch(this, intent, file)) return
        startActivity(intent)
    }

    private fun executePreviewTask(
        taskKey: String,
        replaceQueued: Boolean = false,
        onRejected: () -> Unit = {},
        block: (isActive: () -> Boolean) -> Unit
    ) {
        if (!isPreviewActive()) {
            return
        }

        val executionKey = if (replaceQueued) {
            "$taskKey:${previewTaskSequence.incrementAndGet()}"
        } else {
            taskKey
        }
        if (replaceQueued) {
            latestPreviewTaskKeys.put(taskKey, executionKey)?.let(previewTasks::cancel)
        }

        val accepted = previewTasks.executeCancellable(executionKey, onRejected) { isActive ->
            try {
                val canContinue = { isActive() && sourcePrivacy.canRead() }
                if (!destroyed && canContinue()) {
                    block(canContinue)
                }
            } finally {
                if (replaceQueued) {
                    latestPreviewTaskKeys.remove(taskKey, executionKey)
                }
            }
        }
        if (!accepted && replaceQueued) {
            latestPreviewTaskKeys.remove(taskKey, executionKey)
        }
    }

    private fun cancelLatestPreviewTask(taskKey: String) {
        latestPreviewTaskKeys.remove(taskKey)?.let(previewTasks::cancel)
    }

    private fun isPreviewActive(): Boolean {
        return !destroyed && !isFinishing && !isDestroyed && sourcePrivacy.canRead()
    }

    companion object {
        const val EXTRA_ARCHIVE_PATH = "archive_path"

        private const val DEFAULT_PREVIEW_COUNT = 20
        private const val PREVIEW_COLUMNS = 3
        private const val COVER_IMAGE_MAX_SIZE = 720
        private const val PREVIEW_IMAGE_MAX_SIZE = 360
        private const val PREVIEW_THREAD_COUNT = 1
        private const val PREVIEW_TASK_QUEUE_CAPACITY = 4
        private const val ARCHIVE_TASK_KEY = "archive"
        private const val COVER_TASK_KEY = "cover"
        private const val GRID_TASK_KEY = "grid"
        private const val DELETE_TASK_KEY = "delete"
        private const val NO_EXPLICIT_START_PAGE = -1
    }
}

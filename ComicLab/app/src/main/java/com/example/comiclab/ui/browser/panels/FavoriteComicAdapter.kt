package com.example.comiclab.ui.browser.panels

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.recyclerview.widget.RecyclerView
import com.example.comiclab.ComicArchive
import com.example.comiclab.R
import com.example.comiclab.core.concurrent.BoundedKeyedTaskQueue
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.ebook.ReaderFileDetector
import com.example.comiclab.ui.browser.bindReadingProgressBar
import com.example.comiclab.ui.common.RoundedPopupMenu
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import java.io.File
import java.util.Collections

class FavoriteComicAdapter internal constructor(
    private val context: Context,
    private val items: MutableList<FavoriteComicStore.Item>,
    private val onItemClick: (FavoriteComicStore.Item) -> Unit,
    private val onJumpToPath: (FavoriteComicStore.Item) -> Unit,
    private val onItemsEmptyChanged: (Boolean) -> Unit,
    private val canUseItem: (FavoriteComicStore.Item) -> Boolean = { true },
    private val ordinaryOnly: Boolean = false,
    private val isOrdinaryProgressAvailable: (File) -> Boolean = { true },
    private val ordinaryTargets: MutableMap<String, PrivacyAccessGuard.OrdinaryBookRemovalTarget>? = null,
    private val onOrdinaryInvalidated: (() -> Unit)? = null,
    private val onOrdinaryDeleteFailed: (() -> Unit)? = null
) : RecyclerView.Adapter<FavoriteComicAdapter.ComicViewHolder>() {
    private var optionsPopup: PopupWindow? = null

    private val resolvedOrdinaryTargets: MutableMap<String, PrivacyAccessGuard.OrdinaryBookRemovalTarget> =
        if (!ordinaryOnly) {
            mutableMapOf()
        } else {
            ordinaryTargets ?: items.mapNotNull { item ->
                captureOrdinaryBookTarget(context, item.file)?.let { item.file.absolutePath to it }
            }.toMap(mutableMapOf())
        }

    private val coverCache = object : LruCache<String, Bitmap>(FAVORITE_COMIC_COVER_CACHE_SIZE) {}
    private val pageCounts = object : LruCache<String, Int>(FAVORITE_COMIC_COVER_CACHE_SIZE) {}
    private val mainHandler = Handler(Looper.getMainLooper())
    private val refreshProgress = Runnable { if (!closed) notifyDataSetChanged() }
    private val progressListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        mainHandler.removeCallbacks(refreshProgress)
        mainHandler.post(refreshProgress)
    }
    private val loadingCovers = Collections.synchronizedSet(mutableSetOf<String>())
    private val failedCovers = Collections.synchronizedSet(mutableSetOf<String>())
    private val coverTasks = BoundedKeyedTaskQueue(FAVORITE_COMIC_COVER_THREAD_COUNT)

    @Volatile
    private var closed = false

    @Volatile
    private var invalidationNotified = false

    init {
        setHasStableIds(true)
        ReaderProgressStore.registerChangeListener(context, progressListener)
        EbookProgressStore.registerChangeListener(context, progressListener)
    }

    override fun getItemId(position: Int): Long {
        return items.getOrNull(position)?.file?.absolutePath?.hashCode()?.toLong()
            ?: RecyclerView.NO_ID
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ComicViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_favorite_comic, parent, false)
        return ComicViewHolder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onViewRecycled(holder: ComicViewHolder) {
        val cacheKey = holder.imgCover.tag as? String
        if (cacheKey != null && coverTasks.cancelQueued(cacheKey)) {
            loadingCovers.remove(cacheKey)
        }
        if (ordinaryOnly) {
            holder.imgCover.tag = null
            holder.imgCover.setImageDrawable(null)
            holder.imgCover.imageTintList = null
            holder.progress.visibility = View.GONE
            holder.progress.max = 1
            holder.progress.progress = 0
            holder.progress.contentDescription = null
            holder.content.contentDescription = null
            holder.itemView.contentDescription = null
        }
        super.onViewRecycled(holder)
    }

    private fun validatedOrdinaryTarget(
        item: FavoriteComicStore.Item
    ): PrivacyAccessGuard.OrdinaryBookRemovalTarget? {
        if (closed || !canUseItem(item)) return null
        val target = resolvedOrdinaryTargets[item.file.absolutePath] ?: return null
        return target.takeIf { PrivacyAccessGuard.verifyOrdinaryBookForRemoval(context, it) }
    }

    private fun notifyInvalidatedOnce() {
        if (!ordinaryOnly || invalidationNotified || closed) return
        invalidationNotified = true
        mainHandler.post {
            if (!closed) {
                onOrdinaryInvalidated?.invoke()
            }
        }
    }

    private fun cancelHolderCoverTask(holder: ComicViewHolder) {
        val previousKey = holder.imgCover.tag as? String ?: return
        if (coverTasks.cancelQueued(previousKey)) {
            loadingCovers.remove(previousKey)
        }
        holder.imgCover.tag = null
    }

    private fun clearInvalidRow(holder: ComicViewHolder) {
        cancelHolderCoverTask(holder)
        holder.imgCover.setBackgroundResource(R.color.comiclab_thumbnail_backdrop)
        holder.imgCover.setImageDrawable(null)
        holder.imgCover.imageTintList = null
        holder.imgCover.contentDescription = null
        holder.tvName.text = ""
        holder.tvName.contentDescription = null
        holder.tvPath.text = ""
        holder.tvPath.contentDescription = null
        holder.progress.tag = null
        holder.progress.visibility = View.GONE
        holder.progress.max = 1
        holder.progress.progress = 0
        holder.progress.contentDescription = null
        holder.content.setOnClickListener(null)
        holder.content.isClickable = false
        holder.content.contentDescription = null
        holder.btnOptions.setOnClickListener(null)
        holder.btnOptions.isClickable = false
        holder.btnOptions.visibility = View.GONE
        holder.btnOptions.contentDescription = null
        holder.itemView.contentDescription = null
        notifyInvalidatedOnce()
    }

    override fun onBindViewHolder(holder: ComicViewHolder, position: Int) {
        val item = items[position]
        val file = item.file
        if (ordinaryOnly) {
            val target = validatedOrdinaryTarget(item)
            if (target == null) {
                clearInvalidRow(holder)
                return
            }
            cancelHolderCoverTask(holder)
            holder.content.isClickable = true
            holder.btnOptions.visibility = View.VISIBLE
            holder.btnOptions.isClickable = true
            holder.btnOptions.contentDescription = context.getString(R.string.favorite_comic_item_options)
            holder.imgCover.contentDescription = context.getString(R.string.comic_cover)
            holder.tvName.contentDescription = null
            holder.tvPath.contentDescription = null
            holder.itemView.contentDescription = null
            when (target) {
                is PrivacyAccessGuard.OrdinaryBookRemovalTarget.MissingNasCache -> {
                    holder.tvName.text = file.name
                    val subtitle = formatOrdinaryMissingNasSubtitle(context, item.addedAt)
                    holder.tvPath.text = subtitle
                    holder.content.contentDescription = context.getString(
                        R.string.home_a11y_book_summary,
                        file.name,
                        subtitle
                    )
                    holder.progress.tag = null
                    holder.progress.visibility = View.GONE
                    holder.progress.max = 1
                    holder.progress.progress = 0
                    holder.progress.contentDescription = null
                    holder.imgCover.tag = null
                    holder.imgCover.setBackgroundResource(R.drawable.bg_file_cover_placeholder)
                    holder.imgCover.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    holder.imgCover.imageTintList = AppCompatResources.getColorStateList(
                        context,
                        R.color.comiclab_icon
                    )
                    holder.imgCover.setImageResource(R.drawable.png_press_package_icon)
                }

                is PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile -> {
                    holder.tvName.text = file.name
                    holder.tvPath.text = if (NasCachedArchiveStore.isCacheFile(context, file)) {
                        context.getString(R.string.source_nas)
                    } else {
                        file.parentFile?.absolutePath.orEmpty()
                    }
                    holder.content.contentDescription = null
                    val cacheKey = "${file.absolutePath}:${target.fileVersion.modifiedAt}:${target.fileVersion.fileSize}"
                    bindOrdinaryPanelProgressBar(
                        context = context,
                        file = file,
                        progressBar = holder.progress,
                        fallbackMangaTotalCount = pageCounts.get(cacheKey) ?: 0,
                        progressAvailable = isOrdinaryProgressAvailable(file)
                    )
                    if (ReaderFileDetector.isEbook(file)) {
                        bindOrdinaryEbookIcon(context, holder.imgCover, file)
                    } else {
                        bindOrdinaryCover(item, holder.imgCover, target, cacheKey)
                    }
                }
            }
            holder.content.setOnClickListener {
                val current = items.getOrNull(holder.bindingAdapterPosition) ?: return@setOnClickListener
                if (validatedOrdinaryTarget(current) != null) {
                    onItemClick(current)
                } else {
                    clearInvalidRow(holder)
                }
            }
            holder.btnOptions.setOnClickListener { anchor ->
                showItemOptionsMenu(anchor, holder.bindingAdapterPosition)
            }
            return
        }

        holder.tvName.text = file.name
        holder.tvPath.text = if (file.isFile) file.parentFile?.absolutePath.orEmpty()
            else context.getString(R.string.nas_cache_entry_missing)
        val cacheKey = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
        bindReadingProgressBar(context, file, holder.progress, pageCounts.get(cacheKey) ?: 0)
        holder.content.setOnClickListener {
            items.getOrNull(holder.bindingAdapterPosition)?.let(onItemClick)
        }
        holder.btnOptions.setOnClickListener { anchor ->
            showItemOptionsMenu(anchor, holder.bindingAdapterPosition)
        }
        bindCover(item, holder.imgCover)
    }

    fun clearItems() {
        items.clear()
        resolvedOrdinaryTargets.clear()
        notifyDataSetChanged()
        onItemsEmptyChanged(true)
    }

    fun close() {
        closed = true
        optionsPopup?.dismiss()
        optionsPopup = null
        ReaderProgressStore.unregisterChangeListener(context, progressListener)
        EbookProgressStore.unregisterChangeListener(context, progressListener)
        mainHandler.removeCallbacks(refreshProgress)
        coverTasks.close()
        loadingCovers.clear()
        failedCovers.clear()
    }

    private fun showItemOptionsMenu(anchor: View, position: Int) {
        val item = items.getOrNull(position) ?: return
        if (closed || !canUseItem(item)) return
        if (ordinaryOnly && validatedOrdinaryTarget(item) == null) {
            notifyInvalidatedOnce()
            return
        }

        optionsPopup?.dismiss()
        optionsPopup = RoundedPopupMenu.show(
            context = context,
            anchor = anchor,
            widthDp = 148,
            items = listOf(
                RoundedPopupMenu.Item(context.getString(R.string.jump_to_path)) {
                    if (ordinaryOnly && validatedOrdinaryTarget(item) == null) {
                        notifyInvalidatedOnce()
                    } else {
                        onJumpToPath(item)
                    }
                },
                RoundedPopupMenu.Item(context.getString(R.string.delete_comic)) {
                    removeItem(item)
                }
            )
        )
    }

    private fun removeItem(item: FavoriteComicStore.Item) {
        if (closed || !canUseItem(item)) return
        if (ordinaryOnly) {
            val target = validatedOrdinaryTarget(item)
            if (target == null) {
                onOrdinaryDeleteFailed?.invoke()
                return
            }
            val itemIndex = items.indexOfFirst {
                it.file.absolutePath == item.file.absolutePath && it.addedAt == item.addedAt
            }
            if (itemIndex < 0) return
            if (!FavoriteComicStore.removeOrdinaryItem(context, target, item.addedAt)) {
                onOrdinaryDeleteFailed?.invoke()
                return
            }
            items.removeAt(itemIndex)
            resolvedOrdinaryTargets.remove(item.file.absolutePath)
            notifyItemRemoved(itemIndex)
            onItemsEmptyChanged(items.isEmpty())
            return
        }

        val itemIndex = items.indexOfFirst {
            it.file.absolutePath == item.file.absolutePath
        }
        if (itemIndex < 0) {
            return
        }

        FavoriteComicStore.remove(context, item.file)
        items.removeAt(itemIndex)
        notifyItemRemoved(itemIndex)
        onItemsEmptyChanged(items.isEmpty())
    }

    private fun bindOrdinaryCover(
        item: FavoriteComicStore.Item,
        imgCover: ImageView,
        expectedTarget: PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile,
        cacheKey: String
    ) {
        val file = item.file
        imgCover.setBackgroundResource(R.color.comiclab_thumbnail_backdrop)
        imgCover.scaleType = ImageView.ScaleType.CENTER_INSIDE
        imgCover.imageTintList = AppCompatResources.getColorStateList(
            context,
            R.color.comiclab_icon
        )
        imgCover.setImageResource(R.drawable.png_press_package_icon)
        imgCover.tag = cacheKey
        val cachedCover = coverCache.get(cacheKey)
        if (cachedCover != null) {
            if (validatedOrdinaryTarget(item) != expectedTarget) {
                imgCover.tag = null
                imgCover.setImageDrawable(null)
                imgCover.imageTintList = null
                imgCover.contentDescription = null
                notifyInvalidatedOnce()
                return
            }
            imgCover.imageTintList = null
            imgCover.scaleType = ImageView.ScaleType.CENTER_CROP
            imgCover.setImageBitmap(cachedCover)
            if (pageCounts.get(cacheKey) != null) return
        }

        if ((cacheKey in failedCovers && pageCounts.get(cacheKey) != null) || !loadingCovers.add(cacheKey)) {
            return
        }

        coverTasks.executeCancellable(
            key = cacheKey,
            onRejected = { loadingCovers.remove(cacheKey) }
        ) { isActive ->
            val entries = runCatching { ComicArchive.imageEntries(file) }.getOrDefault(emptyList())
            val firstImageEntry = entries.firstOrNull()
            if (!isActive()) {
                loadingCovers.remove(cacheKey)
                return@executeCancellable
            }
            val cover = firstImageEntry?.let { entryName ->
                runCatching {
                    ComicArchive.decodeImage(file, entryName, FAVORITE_COMIC_COVER_MAX_SIZE, context.cacheDir)
                }.getOrNull()
            }

            loadingCovers.remove(cacheKey)
            if (closed || !isActive()) {
                return@executeCancellable
            }

            pageCounts.put(cacheKey, entries.size)
            if (cover == null) failedCovers.add(cacheKey) else coverCache.put(cacheKey, cover)
            mainHandler.post {
                if (closed || items.none { it.file.absolutePath == file.absolutePath }) return@post
                if (validatedOrdinaryTarget(item) != expectedTarget) {
                    notifyInvalidatedOnce()
                    return@post
                }
                val index = items.indexOfFirst { it.file.absolutePath == file.absolutePath }
                if (index >= 0) notifyItemChanged(index)
            }

            if (cover == null) {
                return@executeCancellable
            }

            imgCover.post {
                if (closed || imgCover.tag != cacheKey || items.none { it.file.absolutePath == file.absolutePath }) return@post
                if (validatedOrdinaryTarget(item) != expectedTarget) {
                    imgCover.tag = null
                    imgCover.setImageDrawable(null)
                    imgCover.imageTintList = null
                    imgCover.contentDescription = null
                    notifyInvalidatedOnce()
                    return@post
                }
                imgCover.imageTintList = null
                imgCover.scaleType = ImageView.ScaleType.CENTER_CROP
                imgCover.setImageBitmap(cover)
            }
        }
    }

    private fun bindCover(item: FavoriteComicStore.Item, imgCover: ImageView) {
        val file = item.file
        imgCover.setBackgroundResource(R.color.comiclab_thumbnail_backdrop)
        imgCover.scaleType = ImageView.ScaleType.CENTER_INSIDE
        imgCover.imageTintList = AppCompatResources.getColorStateList(
            context,
            R.color.comiclab_icon
        )
        imgCover.setImageResource(R.drawable.png_press_package_icon)
        if (!file.isFile) {
            imgCover.tag = null
            return
        }

        val cacheKey = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
        imgCover.tag = cacheKey
        val cachedCover = coverCache.get(cacheKey)
        if (cachedCover != null) {
            imgCover.imageTintList = null
            imgCover.scaleType = ImageView.ScaleType.CENTER_CROP
            imgCover.setImageBitmap(cachedCover)
            if (pageCounts.get(cacheKey) != null) return
        }

        if ((cacheKey in failedCovers && pageCounts.get(cacheKey) != null) || !loadingCovers.add(cacheKey)) {
            return
        }

        coverTasks.executeCancellable(
            key = cacheKey,
            onRejected = { loadingCovers.remove(cacheKey) }
        ) { isActive ->
            val entries = runCatching { ComicArchive.imageEntries(file) }.getOrDefault(emptyList())
            val firstImageEntry = entries.firstOrNull()
            if (!isActive()) {
                loadingCovers.remove(cacheKey)
                return@executeCancellable
            }
            val cover = firstImageEntry?.let { entryName ->
                runCatching {
                    ComicArchive.decodeImage(file, entryName, FAVORITE_COMIC_COVER_MAX_SIZE, context.cacheDir)
                }.getOrNull()
            }

            loadingCovers.remove(cacheKey)
            if (closed || !isActive()) {
                return@executeCancellable
            }

            pageCounts.put(cacheKey, entries.size)
            if (cover == null) failedCovers.add(cacheKey) else coverCache.put(cacheKey, cover)
            mainHandler.post {
                if (!closed) {
                    val index = items.indexOfFirst { it.file.absolutePath == file.absolutePath }
                    if (index >= 0) notifyItemChanged(index)
                }
            }

            if (cover == null) {
                return@executeCancellable
            }

            imgCover.post {
                if (!closed && imgCover.tag == cacheKey) {
                    imgCover.imageTintList = null
                    imgCover.scaleType = ImageView.ScaleType.CENTER_CROP
                    imgCover.setImageBitmap(cover)
                }
            }
        }
    }

    class ComicViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val content: View = itemView.findViewById(R.id.layoutFavoriteComicContent)
        val imgCover: ImageView = itemView.findViewById(R.id.imgFavoriteComicCover)
        val tvName: TextView = itemView.findViewById(R.id.tvFavoriteComicName)
        val tvPath: TextView = itemView.findViewById(R.id.tvFavoriteComicPath)
        val progress: ProgressBar = itemView.findViewById(R.id.progressPanelReading)
        val btnOptions: ImageButton = itemView.findViewById(R.id.btnFavoriteComicItemOptions)
    }

    companion object {
        private const val FAVORITE_COMIC_COVER_CACHE_SIZE = 40
        private const val FAVORITE_COMIC_COVER_MAX_SIZE = 128
        private const val FAVORITE_COMIC_COVER_THREAD_COUNT = 2
    }
}

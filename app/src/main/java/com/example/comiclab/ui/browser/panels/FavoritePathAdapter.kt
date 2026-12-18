package com.example.comiclab.ui.browser.panels

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.recyclerview.widget.RecyclerView
import com.example.comiclab.R
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.ui.common.RoundedPopupMenu
import com.example.comiclab.ui.privacy.PrivacyAccessGuard

class FavoritePathAdapter internal constructor(
    private val context: Context,
    private val items: MutableList<FavoritePathStore.Item>,
    private val onItemClick: (FavoritePathStore.Item) -> Unit,
    private val onItemsEmptyChanged: (Boolean) -> Unit,
    private val canUseItem: (FavoritePathStore.Item) -> Boolean = { true },
    private val ordinaryOnly: Boolean = false,
    private val ordinaryTargets: MutableMap<String, PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget>? = null,
    private val onOrdinaryInvalidated: (() -> Unit)? = null,
    private val onOrdinaryDeleteFailed: (() -> Unit)? = null
) : RecyclerView.Adapter<FavoritePathAdapter.PathViewHolder>() {
    private var optionsPopup: PopupWindow? = null

    @Volatile
    private var closed = false

    @Volatile
    private var invalidationNotified = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val resolvedOrdinaryTargets: MutableMap<String, PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget> =
        if (!ordinaryOnly) {
            mutableMapOf()
        } else {
            ordinaryTargets ?: items.mapNotNull { item ->
                captureOrdinaryDirectoryTarget(context, item.directory)?.let {
                    item.directory.absolutePath to it
                }
            }.toMap(mutableMapOf())
        }

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        return items.getOrNull(position)?.directory?.absolutePath?.hashCode()?.toLong()
            ?: RecyclerView.NO_ID
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PathViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_favorite_path, parent, false)
        return PathViewHolder(view)
    }

    override fun getItemCount(): Int = items.size

    private fun validatedOrdinaryTarget(
        item: FavoritePathStore.Item
    ): PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget? {
        if (closed || !canUseItem(item)) return null
        val target = resolvedOrdinaryTargets[item.directory.absolutePath] ?: return null
        return target.takeIf { PrivacyAccessGuard.verifyOrdinaryDirectoryForRemoval(context, it) }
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

    private fun clearInvalidRow(holder: PathViewHolder) {
        holder.imgIcon.setImageDrawable(null)
        holder.imgIcon.imageTintList = null
        holder.imgIcon.contentDescription = null
        holder.tvName.text = ""
        holder.tvName.contentDescription = null
        holder.tvPath.text = ""
        holder.tvPath.contentDescription = null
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

    override fun onBindViewHolder(holder: PathViewHolder, position: Int) {
        val item = items[position]
        val directory = item.directory
        if (ordinaryOnly) {
            if (validatedOrdinaryTarget(item) == null) {
                clearInvalidRow(holder)
                return
            }
            holder.imgIcon.imageTintList = AppCompatResources.getColorStateList(context, R.color.comiclab_icon)
            holder.imgIcon.setImageResource(R.drawable.png_directory_icon)
            holder.imgIcon.contentDescription = context.getString(R.string.favorite_paths)
            holder.content.isClickable = true
            holder.content.contentDescription = null
            holder.btnOptions.visibility = View.VISIBLE
            holder.btnOptions.isClickable = true
            holder.btnOptions.contentDescription = context.getString(R.string.favorite_path_item_options)
            holder.tvName.contentDescription = null
            holder.tvPath.contentDescription = null
            holder.itemView.contentDescription = null
            holder.tvName.text = directory.name.ifBlank { directory.absolutePath }
            holder.tvPath.text = directory.absolutePath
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

        holder.tvName.text = directory.name.ifBlank { directory.absolutePath }
        holder.tvPath.text = directory.absolutePath
        holder.content.setOnClickListener {
            items.getOrNull(holder.bindingAdapterPosition)?.let(onItemClick)
        }
        holder.btnOptions.setOnClickListener { anchor ->
            showItemOptionsMenu(anchor, holder.bindingAdapterPosition)
        }
    }

    fun clearItems() {
        items.clear()
        resolvedOrdinaryTargets.clear()
        notifyDataSetChanged()
        onItemsEmptyChanged(true)
    }

    fun close() {
        closed = true
        mainHandler.removeCallbacksAndMessages(null)
        optionsPopup?.dismiss()
        optionsPopup = null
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
                RoundedPopupMenu.Item(context.getString(R.string.delete_path)) {
                    removeItem(item)
                }
            )
        )
    }

    private fun removeItem(item: FavoritePathStore.Item) {
        if (closed || !canUseItem(item)) return
        if (ordinaryOnly) {
            val target = validatedOrdinaryTarget(item)
            if (target == null) {
                onOrdinaryDeleteFailed?.invoke()
                return
            }
            val itemIndex = items.indexOfFirst {
                it.directory.absolutePath == item.directory.absolutePath && it.addedAt == item.addedAt
            }
            if (itemIndex < 0) return
            if (!FavoritePathStore.removeOrdinaryItem(context, target, item.addedAt)) {
                onOrdinaryDeleteFailed?.invoke()
                return
            }
            items.removeAt(itemIndex)
            resolvedOrdinaryTargets.remove(item.directory.absolutePath)
            notifyItemRemoved(itemIndex)
            onItemsEmptyChanged(items.isEmpty())
            return
        }

        val itemIndex = items.indexOfFirst {
            it.directory.absolutePath == item.directory.absolutePath
        }
        if (itemIndex < 0) {
            return
        }

        FavoritePathStore.remove(context, item.directory)
        items.removeAt(itemIndex)
        notifyItemRemoved(itemIndex)
        onItemsEmptyChanged(items.isEmpty())
    }

    class PathViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val content: View = itemView.findViewById(R.id.layoutFavoritePathContent)
        val imgIcon: ImageView = itemView.findViewById(R.id.imgFavoritePathIcon)
        val tvName: TextView = itemView.findViewById(R.id.tvFavoritePathName)
        val tvPath: TextView = itemView.findViewById(R.id.tvFavoritePathValue)
        val btnOptions: ImageButton = itemView.findViewById(R.id.btnFavoritePathItemOptions)
    }
}

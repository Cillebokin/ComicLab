package com.example.comiclab.ui.browser.panels

import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.PopupWindow
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.comiclab.R
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.ui.browser.dpToPx
import com.example.comiclab.ui.common.InsetDividerItemDecoration
import com.example.comiclab.ui.common.createRounded
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.File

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

    internal fun showReadingHistoryPanel() {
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
        val historyItems = ReadingHistoryStore.items(activity)
            .filter { PrivacyAccessGuard.canAccessFile(activity, it.file) }.toMutableList()
        val historyAdapter = ReadingHistoryAdapter(
            context = activity,
            items = historyItems,
            onItemClick = { item ->
                if (isAuthorized(epoch, item.file)) {
                    dismissSidePanels()
                    onOpenMangaPreview(item.file)
                }
            },
            onJumpToPath = { item ->
                if (isAuthorized(epoch, item.file)) {
                    dismissSidePanels()
                    onJumpToDirectory(item.file.absolutePath)
                }
            },
            onItemsEmptyChanged = { isEmpty ->
                listReadingHistory.visibility = if (isEmpty) View.GONE else View.VISIBLE
                tvReadingHistoryEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
            },
            canUseItem = { isAuthorized(epoch, it.file) }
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
            AlertDialog.Builder(activity)
                .setTitle(R.string.clear_reading_history_title)
                .setMessage(R.string.clear_reading_history_message)
                .setPositiveButton(R.string.yes) { _, _ ->
                    if (epoch == PrivacySessionManager.sessionEpoch) {
                        if (PrivacySessionManager.isUnlocked) ReadingHistoryStore.clear(activity)
                        else historyItems.filter { isAuthorized(epoch, it.file) }.forEach { ReadingHistoryStore.remove(activity, it.file) }
                        historyAdapter.clearItems()
                    }
                }
                .setNegativeButton(R.string.no, null)
                .showClearConfirmation(epoch)
        }

        dismissSidePanels()
        showReadingHistoryScrim()
        readingHistoryAdapter = historyAdapter
        readingHistoryPopupWindow = showPanel(rootView, content, panelWidth) {
            historyAdapter.close()
            if (readingHistoryAdapter === historyAdapter) {
                readingHistoryAdapter = null
                readingHistoryPopupWindow = null
                hideReadingHistoryScrim()
            }
        }
    }

    internal fun showFavoritePathsPanel() {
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
        val favoriteItems = FavoritePathStore.items(activity)
            .filter { PrivacyAccessGuard.canAccessPath(activity, it.directory.path) }.toMutableList()
        val adapter = FavoritePathAdapter(
            context = activity,
            items = favoriteItems,
            onItemClick = { item ->
                if (epoch == PrivacySessionManager.sessionEpoch && PrivacyAccessGuard.canAccessPath(activity, item.directory.path)) {
                    dismissSidePanels()
                    onNavigateToDirectory(item.directory.absolutePath)
                }
            },
            onItemsEmptyChanged = { isEmpty ->
                listFavoritePaths.visibility = if (isEmpty) View.GONE else View.VISIBLE
                tvFavoritePathsEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
            },
            canUseItem = { epoch == PrivacySessionManager.sessionEpoch && PrivacyAccessGuard.canAccessPath(activity, it.directory.path) }
        )

        listFavoritePaths.layoutManager = LinearLayoutManager(activity)
        listFavoritePaths.addItemDecoration(InsetDividerItemDecoration(activity))
        listFavoritePaths.adapter = adapter
        listFavoritePaths.visibility = if (favoriteItems.isEmpty()) View.GONE else View.VISIBLE
        tvFavoritePathsEmpty.visibility = if (favoriteItems.isEmpty()) View.VISIBLE else View.GONE
        btnClearFavoritePaths.setOnClickListener {
            AlertDialog.Builder(activity)
                .setTitle(R.string.clear_favorite_paths_title)
                .setMessage(R.string.clear_favorite_paths_message)
                .setPositiveButton(R.string.yes) { _, _ ->
                    if (epoch == PrivacySessionManager.sessionEpoch) {
                        if (PrivacySessionManager.isUnlocked) FavoritePathStore.clear(activity)
                        else favoriteItems.filter { PrivacyAccessGuard.canAccessPath(activity, it.directory.path) }
                            .forEach { FavoritePathStore.remove(activity, it.directory) }
                        adapter.clearItems()
                        onListChanged()
                    }
                }
                .setNegativeButton(R.string.no, null)
                .showClearConfirmation(epoch)
        }

        dismissSidePanels()
        showReadingHistoryScrim()
        favoritePathAdapter = adapter
        favoritePathsPopupWindow = showPanel(rootView, content, panelWidth) {
            adapter.close()
            if (favoritePathAdapter === adapter) {
                favoritePathAdapter = null
                favoritePathsPopupWindow = null
                hideReadingHistoryScrim()
                onListChanged()
            }
        }
    }

    internal fun showFavoriteComicsPanel() {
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
        val favoriteItems = FavoriteComicStore.items(activity)
            .filter { PrivacyAccessGuard.canAccessFile(activity, it.file) }.toMutableList()
        val adapter = FavoriteComicAdapter(
            context = activity,
            items = favoriteItems,
            onItemClick = { item ->
                if (isAuthorized(epoch, item.file)) {
                    dismissSidePanels()
                    onOpenMangaPreview(item.file)
                }
            },
            onJumpToPath = { item ->
                if (isAuthorized(epoch, item.file)) {
                    dismissSidePanels()
                    onJumpToDirectory(item.file.absolutePath)
                }
            },
            onItemsEmptyChanged = { isEmpty ->
                listFavoriteComics.visibility = if (isEmpty) View.GONE else View.VISIBLE
                tvFavoriteComicsEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
            },
            canUseItem = { isAuthorized(epoch, it.file) }
        )

        listFavoriteComics.layoutManager = LinearLayoutManager(activity)
        listFavoriteComics.addItemDecoration(InsetDividerItemDecoration(activity))
        listFavoriteComics.adapter = adapter
        listFavoriteComics.visibility = if (favoriteItems.isEmpty()) View.GONE else View.VISIBLE
        tvFavoriteComicsEmpty.visibility = if (favoriteItems.isEmpty()) View.VISIBLE else View.GONE
        btnClearFavoriteComics.setOnClickListener {
            AlertDialog.Builder(activity)
                .setTitle(R.string.clear_favorite_comics_title)
                .setMessage(R.string.clear_favorite_comics_message)
                .setPositiveButton(R.string.yes) { _, _ ->
                    if (epoch == PrivacySessionManager.sessionEpoch) {
                        if (PrivacySessionManager.isUnlocked) FavoriteComicStore.clear(activity)
                        else favoriteItems.filter { isAuthorized(epoch, it.file) }.forEach { FavoriteComicStore.remove(activity, it.file) }
                        adapter.clearItems()
                        onListChanged()
                    }
                }
                .setNegativeButton(R.string.no, null)
                .showClearConfirmation(epoch)
        }

        dismissSidePanels()
        showReadingHistoryScrim()
        favoriteComicAdapter = adapter
        favoriteComicsPopupWindow = showPanel(rootView, content, panelWidth) {
            adapter.close()
            if (favoriteComicAdapter === adapter) {
                favoriteComicAdapter = null
                favoriteComicsPopupWindow = null
                hideReadingHistoryScrim()
                onListChanged()
            }
        }
    }

    private class ProtectedPanel(val dialog: Dialog, val onDismiss: () -> Unit)

    private fun showPanel(root: View, content: View, width: Int, onDismiss: () -> Unit): PopupWindow? {
        val panelElevation = activity.dpToPx(READING_HISTORY_PANEL_ELEVATION_DP).toFloat()
        if (!PrivacySessionManager.isUnlocked) {
            return PopupWindow(content, width, ViewGroup.LayoutParams.MATCH_PARENT, true).apply {
                isOutsideTouchable = true
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                animationStyle = R.style.Animation_ComicLab_ReadingHistoryPanel
                elevation = panelElevation
                setOnDismissListener { onDismiss() }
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
        val panel = ProtectedPanel(dialog, onDismiss)
        protectedPanel = panel
        dialog.setOnDismissListener { finishProtectedPanelDismissal(panel) }
        dialog.show()
        return null
    }

    private fun finishProtectedPanelDismissal(panel: ProtectedPanel) {
        if (protectedPanel !== panel) return
        protectedPanel = null
        panel.onDismiss()
    }

    private fun AlertDialog.Builder.showClearConfirmation(epoch: Long) {
        if (epoch != PrivacySessionManager.sessionEpoch) return
        clearConfirmation = createRounded().also { dialog ->
            if (PrivacySessionManager.isUnlocked) {
                checkNotNull(dialog.window).addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            dialog.show()
        }
    }

    internal fun dismissSidePanels() {
        clearConfirmation?.dismiss()
        clearConfirmation = null
        protectedPanel?.let { panel ->
            panel.dialog.dismiss()
            finishProtectedPanelDismissal(panel)
        }
        dismissReadingHistoryPanel()
        dismissFavoriteComicsPanel()
        dismissFavoritePathsPanel()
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

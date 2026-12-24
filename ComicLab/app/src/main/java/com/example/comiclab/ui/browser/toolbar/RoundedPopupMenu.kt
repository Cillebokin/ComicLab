package com.example.comiclab.ui.browser.toolbar

import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.comiclab.R
import com.example.comiclab.ui.browser.dpToPx

internal data class RoundedPopupMenuItem(
    val label: String,
    val isSelected: Boolean = false,
    val onClick: () -> Unit
)

// Moved out of MainActivity without behaviour change; shared by the sort and classify menus.
internal fun AppCompatActivity.showRoundedPopupMenu(
    anchor: View,
    items: List<RoundedPopupMenuItem>,
    widthDp: Int
): PopupWindow? {
    if (items.isEmpty()) {
        return null
    }

    val listContent = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    var popupWindow: PopupWindow? = null
    items.forEach { item ->
        val row = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            minHeight = dpToPx(ROUNDED_MENU_ITEM_HEIGHT_DP)
            background = getDrawable(R.drawable.bg_file_picker_popup_item)
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            maxLines = 1
            setPadding(
                dpToPx(ROUNDED_MENU_ITEM_PADDING_HORIZONTAL_DP),
                0,
                dpToPx(ROUNDED_MENU_ITEM_PADDING_HORIZONTAL_DP),
                0
            )
            text = item.label
            textSize = 14f
            setTextColor(
                getColor(
                    if (item.isSelected) {
                        R.color.comiclab_accent
                    } else {
                        R.color.comiclab_text_primary
                    }
                )
            )
            if (item.isSelected) {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            setOnClickListener {
                popupWindow?.dismiss()
                item.onClick()
            }
        }
        listContent.addView(row)
    }

    val scrollContainer = ScrollView(this).apply {
        isVerticalScrollBarEnabled = true
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        setBackgroundResource(R.drawable.bg_file_picker_popup_panel)
        setPadding(
            dpToPx(ROUNDED_MENU_PADDING_HORIZONTAL_DP),
            dpToPx(ROUNDED_MENU_PADDING_VERTICAL_DP),
            dpToPx(ROUNDED_MENU_PADDING_HORIZONTAL_DP),
            dpToPx(ROUNDED_MENU_PADDING_VERTICAL_DP)
        )
        addView(listContent)
    }

    val popupWidthPx = dpToPx(widthDp)
    val verticalOffsetPx = dpToPx(ROUNDED_MENU_VERTICAL_OFFSET_DP)
    val edgeMarginPx = dpToPx(ROUNDED_MENU_EDGE_MARGIN_DP)
    val minScrollableHeightPx = dpToPx(ROUNDED_MENU_MIN_SCROLLABLE_HEIGHT_DP)
    scrollContainer.measure(
        View.MeasureSpec.makeMeasureSpec(popupWidthPx, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
    )
    val desiredHeightPx = scrollContainer.measuredHeight

    val visibleFrame = Rect()
    anchor.getWindowVisibleDisplayFrame(visibleFrame)
    val anchorLocation = IntArray(2)
    anchor.getLocationOnScreen(anchorLocation)
    val anchorTop = anchorLocation[1]
    val anchorBottom = anchorTop + anchor.height

    val (popupHeightPx, yOffsetPx) = if (visibleFrame.height() > 0) {
        val spaceBelow = visibleFrame.bottom - (anchorBottom + verticalOffsetPx) - edgeMarginPx
        val spaceAbove = (anchorTop - verticalOffsetPx) - visibleFrame.top - edgeMarginPx
        when {
            spaceBelow >= desiredHeightPx -> ViewGroup.LayoutParams.WRAP_CONTENT to verticalOffsetPx
            spaceAbove >= desiredHeightPx ->
                ViewGroup.LayoutParams.WRAP_CONTENT to -(anchor.height + verticalOffsetPx + desiredHeightPx)
            spaceBelow >= spaceAbove && spaceBelow >= minScrollableHeightPx ->
                spaceBelow to verticalOffsetPx
            spaceAbove > spaceBelow && spaceAbove >= minScrollableHeightPx ->
                spaceAbove to -(anchor.height + verticalOffsetPx + spaceAbove)
            else -> {
                val maxWindowHeight = (visibleFrame.height() - edgeMarginPx * 2)
                    .coerceAtLeast(dpToPx(ROUNDED_MENU_ITEM_HEIGHT_DP))
                    .coerceAtMost(desiredHeightPx)
                val popupTop = (visibleFrame.bottom - edgeMarginPx - maxWindowHeight)
                    .coerceAtLeast(visibleFrame.top + edgeMarginPx)
                maxWindowHeight to (popupTop - anchorBottom)
            }
        }
    } else {
        ViewGroup.LayoutParams.WRAP_CONTENT to verticalOffsetPx
    }

    popupWindow = PopupWindow(
        scrollContainer,
        popupWidthPx,
        popupHeightPx,
        true
    ).apply {
        isOutsideTouchable = true
        setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
        elevation = dpToPx(ROUNDED_MENU_ELEVATION_DP).toFloat()
        showAsDropDown(
            anchor,
            anchor.width - popupWidthPx,
            yOffsetPx
        )
    }
    return popupWindow
}

private const val ROUNDED_MENU_PADDING_HORIZONTAL_DP = 6
private const val ROUNDED_MENU_PADDING_VERTICAL_DP = 6
private const val ROUNDED_MENU_ITEM_HEIGHT_DP = 44
private const val ROUNDED_MENU_ITEM_PADDING_HORIZONTAL_DP = 14
private const val ROUNDED_MENU_VERTICAL_OFFSET_DP = 8
private const val ROUNDED_MENU_EDGE_MARGIN_DP = 8
private const val ROUNDED_MENU_MIN_SCROLLABLE_HEIGHT_DP = 132
private const val ROUNDED_MENU_ELEVATION_DP = 8

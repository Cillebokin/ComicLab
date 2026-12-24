package com.example.comiclab.ui.browser.toolbar

import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.comiclab.R
import com.example.comiclab.ui.browser.DirectorySortOrder
import com.example.comiclab.ui.browser.DirectorySortPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class SortAndSearchControllerRobolectricTest {

    @Test
    fun savedOrderDefaultsToNaturalAscAndRestoresAllModes() {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("sort_policy_test_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        assertEquals(DirectorySortOrder.NATURAL_ASC, DirectorySortPolicy.savedOrder(prefs))

        prefs.edit().putString(DirectorySortPolicy.KEY_SORT_MODE, "UNKNOWN_MODE").commit()
        assertEquals(DirectorySortOrder.NATURAL_ASC, DirectorySortPolicy.savedOrder(prefs))

        DirectorySortOrder.entries.forEach { order ->
            prefs.edit().putString(DirectorySortPolicy.KEY_SORT_MODE, order.name).commit()
            assertEquals(order, DirectorySortPolicy.savedOrder(prefs))
        }
    }

    @Test
    fun sortDialogHighlightsDefaultNaturalAscAndPersistsSelection() {
        val activityController = Robolectric.buildActivity(AppCompatActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_ComicLab)
        activityController.setup()
        try {
            val anchor = View(activity)
            activity.setContentView(FrameLayout(activity).apply { addView(anchor) })
            anchor.layout(0, 0, 48, 48)

            val prefs = activity.getSharedPreferences("sort_controller_test_prefs", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()

            var reloadCount = 0
            val controller = SortAndSearchController(
                activity = activity,
                prefsProvider = { prefs },
                sortAnchorProvider = { anchor },
                currentPathProvider = { "/storage/emulated/0" },
                openManageAllFilesAccessSettings = {},
                reloadCurrentDirectory = { reloadCount++ }
            )

            assertEquals(DirectorySortOrder.NATURAL_ASC, controller.currentDirectorySortOrder())

            controller.showSortDialog()
            shadowOf(Looper.getMainLooper()).idle()

            val firstPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, firstPopup.height)
            val firstRows = menuRows(firstPopup.contentView)
            val expectedLabels = listOf(
                activity.getString(R.string.sort_by_name_asc),
                activity.getString(R.string.sort_by_name_desc),
                activity.getString(R.string.sort_by_natural_asc),
                activity.getString(R.string.sort_by_natural_desc),
                activity.getString(R.string.sort_by_modified_desc),
                activity.getString(R.string.sort_by_modified_asc),
                activity.getString(R.string.sort_by_size_desc),
                activity.getString(R.string.sort_by_size_asc)
            )
            assertEquals(expectedLabels, firstRows.map { it.text.toString() })

            val accentColor = activity.getColor(R.color.comiclab_accent)
            val primaryColor = activity.getColor(R.color.comiclab_text_primary)
            assertNotEquals(primaryColor, accentColor)
            val naturalAscRow = firstRows[2]
            val naturalDescRow = firstRows[3]
            assertEquals(accentColor, naturalAscRow.currentTextColor)
            firstRows.filterIndexed { index, _ -> index != 2 }.forEach { row ->
                assertEquals(primaryColor, row.currentTextColor)
            }

            naturalDescRow.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("NATURAL_DESC", prefs.getString(DirectorySortPolicy.KEY_SORT_MODE, null))
            assertEquals(DirectorySortOrder.NATURAL_DESC, controller.currentDirectorySortOrder())
            assertEquals(1, reloadCount)

            controller.showSortDialog()
            shadowOf(Looper.getMainLooper()).idle()

            val secondPopup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            val secondRows = menuRows(secondPopup.contentView)
            assertEquals(accentColor, secondRows[3].currentTextColor)
            secondRows.filterIndexed { index, _ -> index != 3 }.forEach { row ->
                assertEquals(primaryColor, row.currentTextColor)
            }

            secondRows[2].performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("NATURAL_ASC", prefs.getString(DirectorySortPolicy.KEY_SORT_MODE, null))
            assertEquals(DirectorySortOrder.NATURAL_ASC, controller.currentDirectorySortOrder())
            assertEquals(2, reloadCount)
        } finally {
            activityController.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    @Config(qualifiers = "w720dp-h320dp")
    fun sortDialogCapsHeightAndScrollsInsideCompactLandscapeWindow() {
        val activityController = Robolectric.buildActivity(AppCompatActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_ComicLab)
        activityController.setup()
        try {
            val anchor = View(activity)
            activity.setContentView(FrameLayout(activity).apply { addView(anchor) })
            anchor.layout(0, 0, 48, 48)

            val prefs = activity.getSharedPreferences("sort_controller_landscape_prefs", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()

            var reloadCount = 0
            val controller = SortAndSearchController(
                activity = activity,
                prefsProvider = { prefs },
                sortAnchorProvider = { anchor },
                currentPathProvider = { "/storage/emulated/0" },
                openManageAllFilesAccessSettings = {},
                reloadCurrentDirectory = { reloadCount++ }
            )

            controller.showSortDialog()
            shadowOf(Looper.getMainLooper()).idle()

            val popup = checkNotNull(shadowOf(RuntimeEnvironment.getApplication()).latestPopupWindow)
            val scrollView = popup.contentView as ScrollView
            val rows = menuRows(scrollView)
            assertEquals(8, rows.size)

            val visibleFrame = Rect()
            anchor.getWindowVisibleDisplayFrame(visibleFrame)
            assertTrue("Compact landscape popup height should be bounded, was ${popup.height}", popup.height > 0)
            assertTrue(
                "Popup height ${popup.height} should stay within visible window height ${visibleFrame.height()}",
                popup.height < visibleFrame.height()
            )
            val contentLinear = scrollView.getChildAt(0) as LinearLayout
            scrollView.measure(
                View.MeasureSpec.makeMeasureSpec(popup.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(popup.height, View.MeasureSpec.EXACTLY)
            )
            scrollView.layout(0, 0, popup.width, popup.height)
            assertTrue(
                "Inner menu height ${contentLinear.height} should exceed viewport ${scrollView.height} to scroll",
                contentLinear.height > scrollView.height - scrollView.paddingTop - scrollView.paddingBottom
            )

            // 最后一个选项在滚动容器内仍然可点击并正确持久化。
            rows.last().performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("SIZE_ASC", prefs.getString(DirectorySortPolicy.KEY_SORT_MODE, null))
            assertEquals(1, reloadCount)
        } finally {
            activityController.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun menuRows(contentView: View): List<TextView> {
        val container = if (contentView is ScrollView) {
            contentView.getChildAt(0) as LinearLayout
        } else {
            contentView as LinearLayout
        }
        return (0 until container.childCount).map { index -> container.getChildAt(index) as TextView }
    }
}

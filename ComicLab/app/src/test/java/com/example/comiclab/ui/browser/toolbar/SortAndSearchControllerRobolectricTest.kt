package com.example.comiclab.ui.browser.toolbar

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.comiclab.R
import com.example.comiclab.ui.browser.DirectorySortOrder
import com.example.comiclab.ui.browser.DirectorySortPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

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
            val firstRows = menuRows(firstPopup.contentView as LinearLayout)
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
            val secondRows = menuRows(secondPopup.contentView as LinearLayout)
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

    private fun menuRows(container: LinearLayout): List<TextView> =
        (0 until container.childCount).map { index -> container.getChildAt(index) as TextView }
}

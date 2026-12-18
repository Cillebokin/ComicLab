package com.example.comiclab.ui.browser.panels

import com.example.comiclab.core.store.FavoritePathStore
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [com.example.comiclab.ShadowManageExternalStorage::class])
class FavoritePathAdapterRobolectricTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun clearFavorites() {
        FavoritePathStore.clear(context)
    }

    @After
    fun clearFavoritesAfterTest() {
        FavoritePathStore.clear(context)
        com.example.comiclab.core.store.PrivacyStore.privacyDirectories(context)
            .forEach { com.example.comiclab.core.store.PrivacyStore.removePrivacyDirectory(context, File(it)) }
        com.example.comiclab.ui.privacy.PrivacySessionManager.lock()
        com.example.comiclab.ShadowManageExternalStorage.allowed = true
    }

    @Test
    fun bindsDirectoryNameAndPathAndClickReportsSelectedItemWithoutChangingStore() {
        val firstDirectory = temporaryFolder.newFolder("first-shelf")
        val selectedDirectory = temporaryFolder.newFolder("selected-shelf")
        FavoritePathStore.record(context, firstDirectory)
        FavoritePathStore.record(context, selectedDirectory)
        val storedItemsBeforeClick = FavoritePathStore.items(context)
        val clickedItems = mutableListOf<FavoritePathStore.Item>()
        var emptyChanged: Boolean? = null
        val adapter = FavoritePathAdapter(
            context = context,
            items = storedItemsBeforeClick.toMutableList(),
            onItemClick = clickedItems::add,
            onItemsEmptyChanged = { emptyChanged = it }
        )

        assertEquals(2, adapter.itemCount)
        withVisibleRecyclerViewHolder(adapter, 1) { holder ->
            assertEquals(selectedDirectory.name, holder.tvName.text.toString())
            assertEquals(selectedDirectory.absolutePath, holder.tvPath.text.toString())
            assertTrue(holder.content.performClick())
        }

        assertEquals(listOf(storedItemsBeforeClick[1]), clickedItems)
        assertEquals(storedItemsBeforeClick, FavoritePathStore.items(context))

        val emptyAdapter = FavoritePathAdapter(context, mutableListOf(), {}, { emptyChanged = it })
        assertEquals(0, emptyAdapter.itemCount)
        emptyAdapter.clearItems()
        assertEquals(true, emptyChanged)
    }

    @Test
    fun ordinaryModeClearsInvalidRowsDeletesNonLastAndRefusesPrivateEvenWhenUnlocked() {
        val storageRoot = temporaryFolder.newFolder("storage_fav_paths")
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val dirA = File(storageRoot, "shelfA").apply { check(mkdir()) }
        val dirB = File(storageRoot, "shelfB").apply { check(mkdir()) }
        val privDir = File(storageRoot, "hiddenShelf").apply { check(mkdir()) }
        assertTrue(com.example.comiclab.core.store.PrivacyStore.addPrivacyDirectory(context, privDir))

        FavoritePathStore.record(context, dirA)
        FavoritePathStore.record(context, dirB)
        FavoritePathStore.record(context, privDir)
        val snapshot = FavoritePathStore.items(context).filter { it.directory != privDir }.toMutableList()
        val emptyStates = mutableListOf<Boolean>()
        var invalidated = 0
        var deleteFailed = 0
        val adapter = FavoritePathAdapter(
            context = context,
            items = snapshot,
            onItemClick = {},
            onItemsEmptyChanged = { emptyStates.add(it) },
            ordinaryOnly = true,
            onOrdinaryInvalidated = { invalidated++ },
            onOrdinaryDeleteFailed = { deleteFailed++ }
        )
        val themedHost = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val themedActivity = themedHost.get()
        try {
            val parent = androidx.recyclerview.widget.RecyclerView(themedActivity).apply {
                layoutManager = androidx.recyclerview.widget.LinearLayoutManager(themedActivity)
            }
            val holder = adapter.createViewHolder(parent, 0)
            adapter.onBindViewHolder(holder, 0)
            assertEquals("shelfA", holder.tvName.text.toString())
            assertEquals(dirA.absolutePath, holder.tvPath.text.toString())

            // Single delete non-last ordinary item -> removes dirA, leaves dirB & privDir untouched, notifies false.
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                adapter,
                "removeItem",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(FavoritePathStore.Item::class.java, snapshot[0])
            )
            assertEquals(listOf(false), emptyStates)
            assertEquals(setOf(dirB.absolutePath, privDir.absolutePath), FavoritePathStore.items(context).map { it.directory.absolutePath }.toSet())

            // Mark dirB private AND unlock privacy session -> ordinary mode still wipes view, invalidates, and refuses delete.
            assertTrue(com.example.comiclab.core.store.PrivacyStore.addPrivacyDirectory(context, dirB))
            com.example.comiclab.ui.privacy.PrivacySessionManager.enterPrivacySpace(
                storageRoot.absolutePath,
                com.example.comiclab.ui.privacy.PrivacySessionManager.sessionEpoch
            )
            adapter.onBindViewHolder(holder, 0)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("", holder.tvName.text.toString())
            assertEquals("", holder.tvPath.text.toString())
            org.junit.Assert.assertNull(holder.imgIcon.drawable)
            org.junit.Assert.assertFalse(holder.content.isClickable)
            assertEquals(android.view.View.GONE, holder.btnOptions.visibility)
            assertEquals(1, invalidated)

            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                adapter,
                "removeItem",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(FavoritePathStore.Item::class.java, snapshot[0])
            )
            assertEquals(1, deleteFailed)
            assertTrue(FavoritePathStore.items(context).any { it.directory == dirB })
        } finally {
            adapter.close()
            themedHost.pause().stop().destroy()
        }
    }
}

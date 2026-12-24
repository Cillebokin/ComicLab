package com.example.comiclab.core.reader.progress

import com.example.comiclab.core.store.ReaderProgressStore

internal const val READER_PROGRESS_CHECKPOINT_DELAY_MS = 650L

internal fun shouldPersistReaderCheckpointImmediately(
    isIdle: Boolean,
    isDiscreteJump: Boolean,
    isLifecycleEvent: Boolean
): Boolean {
    return isIdle || isDiscreteJump || isLifecycleEvent
}

/** 优先按保存的条目名定位页面；条目索引变化时重置纵向偏移，无条目名或找不到时回退索引。 */
internal fun resolveSavedReaderPosition(
    saved: ReaderProgressStore.SavedReaderPosition,
    imageEntries: List<String>
): Pair<Int, Int> {
    if (imageEntries.isEmpty()) return 0 to 0
    val resolvedByEntry = saved.entryName
        ?.takeIf { it.isNotEmpty() }
        ?.let { name -> imageEntries.indexOf(name).takeIf { it >= 0 } }
    val clampedSavedPosition = saved.position.coerceIn(0, imageEntries.lastIndex)
    val position = resolvedByEntry ?: clampedSavedPosition
    val offset = if (resolvedByEntry != null && resolvedByEntry != saved.position) 0 else saved.offset
    return position to offset
}

/** 恢复双页跨页锚点：当通过条目名解析出新索引时，沿用原始保存记录的跨页标记。 */
internal fun resolveSavedDoublePageAnchor(
    restoredPosition: Int?,
    saved: ReaderProgressStore.SavedReaderPosition,
    imageEntries: List<String>,
    hasCoveredAtRestoredPosition: (Int) -> Boolean
): Int? {
    val position: Int
    val hasSpreadRecord: Boolean
    if (restoredPosition != null) {
        position = restoredPosition
        hasSpreadRecord = hasCoveredAtRestoredPosition(position)
    } else {
        position = resolveSavedReaderPosition(saved, imageEntries).first
        hasSpreadRecord = saved.coveredPosition != null
    }
    return position.takeIf { it in imageEntries.indices && hasSpreadRecord }
}

package com.onetv.data.repo

import com.onetv.model.MediaItemModel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keep one consistent ordered snapshot across pages. Page zero always revalidates the source. */
internal class LocalCatalogSnapshot {
    data class Key(val server: String, val library: String, val sort: String, val order: String, val filter: String)

    private val lock = Mutex()
    private var active: Key? = null
    private var items = emptyList<MediaItemModel>()

    suspend fun page(
        key: Key, offset: Int, limit: Int, load: suspend () -> List<MediaItemModel>
    ): Pair<List<MediaItemModel>, Int> = lock.withLock {
        if (offset == 0 || active != key) {
            val all = load()
            val filtered = when (key.filter) {
                "4K" -> all.filter { it.videoSpec.width >= 3800 || it.videoSpec.height >= 2000 }
                "UNPLAYED" -> all.filter { !it.isPlayed }
                "FAVORITE" -> all.filter { it.isFavorite }
                else -> all
            }
            currentCoroutineContext().ensureActive()
            val ordered = CatalogSortHelper.sortLocalItems(filtered, key.sort, key.order)
            currentCoroutineContext().ensureActive()
            items = ordered
            active = key
        }
        CatalogSortHelper.paginate(items, offset, limit)
    }

    suspend fun clear() = lock.withLock {
        items = emptyList()
        active = null
    }
}

package exh.eh

import android.content.Context
import eu.kanade.domain.manga.interactor.UpdateManga
import exh.metadata.metadata.EHentaiSearchMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import mihon.core.common.extensions.EMPTY
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.chapter.interactor.GetChapterByUrl
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.interactor.RemoveHistory
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.History
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.InsertFavoriteEntryAlternative
import tachiyomi.domain.manga.model.FavoriteEntryAlternative
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import uy.kohesive.injekt.injectLazy
import java.io.File

data class ChapterChain(val manga: Manga, val chapters: List<Chapter>, val history: List<History>)

class EHentaiUpdateHelper(context: Context) {
    val parentLookupTable =
        MemAutoFlushingLookupTable(
            File(context.filesDir, "exh-plt.maftable"),
            GalleryEntry.Serializer(),
        )
    private val getChapterByUrl: GetChapterByUrl by injectLazy()
    private val getChaptersByMangaId: GetChaptersByMangaId by injectLazy()
    private val getManga: GetManga by injectLazy()
    private val updateManga: UpdateManga by injectLazy()
    private val setMangaCategories: SetMangaCategories by injectLazy()
    private val getCategories: GetCategories by injectLazy()
    private val chapterRepository: ChapterRepository by injectLazy()
    private val upsertHistory: UpsertHistory by injectLazy()
    private val removeHistory: RemoveHistory by injectLazy()
    private val getHistoryByMangaId: GetHistory by injectLazy()
    private val insertFavoriteEntryAlternative: InsertFavoriteEntryAlternative by injectLazy()

    /**
     * @param chapters Cannot be an empty list!
     *
     * @return Triple<Accepted, Discarded, AddedChapters>
     */
    suspend fun findAcceptedRootAndDiscardOthers(
        sourceId: Long,
        chapters: List<Chapter>,
    ): Triple<ChapterChain, List<ChapterChain>, List<Chapter>> {
        // Find other chains
        val chains = coroutineScope {
            val mangaIds = chapters
                .map { chapter -> async(Dispatchers.IO) { getChapterByUrl.await(chapter.url) } }
                .awaitAll()
                .flatten()
                .map { it.mangaId }
                .distinct()

            mangaIds
                .map { mangaId ->
                    async(Dispatchers.IO) {
                        val manga = getManga.await(mangaId) ?: return@async null
                        ChapterChain(manga, getChaptersByMangaId.await(mangaId), emptyList())
                    }
                }
                .awaitAll()
                .filterNotNull()
                .filter { it.manga.source == sourceId }
        }

        // Accept oldest chain
        val accepted = chains.minBy { it.manga.id }

        val toDiscard = chains.filter { it.manga.favorite && it.manga.id != accepted.manga.id }

        return if (toDiscard.isNotEmpty()) {
            // History is only needed when duplicates exist
            val chainsWithHistory = coroutineScope {
                chains.map { chain ->
                    async(Dispatchers.IO) {
                        chain.copy(history = getHistoryByMangaId.await(chain.manga.id))
                    }
                }.awaitAll()
            }
            val chainsAsChapters = chainsWithHistory.flatMap { it.chapters }
            val chainsAsHistory = chainsWithHistory.flatMap { it.history }

            // Copy chain chapters to curChapters
            val (chapterUpdates, newChapters, _) = getChapterList(accepted, toDiscard, chainsAsChapters)

            val mangaUpdates = toDiscard.map { chain ->
                MangaUpdate(
                    id = chain.manga.id,
                    favorite = false,
                    dateAdded = 0,
                )
            }.toMutableList()
            if (!accepted.manga.favorite) {
                mangaUpdates += MangaUpdate(
                    id = accepted.manga.id,
                    favorite = true,
                    dateAdded = System.currentTimeMillis(),
                )
            }

            val newAccepted = ChapterChain(accepted.manga, newChapters, emptyList())
            val rootsToMutate = toDiscard + newAccepted

            // Apply changes to all manga
            updateManga.awaitAll(mangaUpdates)
            // Insert new chapters for accepted manga
            chapterRepository.updateAll(chapterUpdates)
            chapterRepository.addAll(newChapters)

            val (newHistory, deleteHistory) = getHistory(
                getChaptersByMangaId.await(accepted.manga.id),
                chainsAsChapters,
                chainsAsHistory,
            )

            // Delete the duplicate history first
            deleteHistory.forEach {
                removeHistory.awaitById(it)
            }

            // Insert new history
            upsertHistory.awaitAll(newHistory)

            // Update favorites entry database
            val favoriteEntryUpdate = getFavoriteEntryAlternative(accepted, toDiscard)
            if (favoriteEntryUpdate != null) {
                insertFavoriteEntryAlternative.await(favoriteEntryUpdate)
            }

            // Copy categories from all chains to accepted manga

            val newCategories = rootsToMutate.flatMap { chapterChain ->
                getCategories.await(chapterChain.manga.id).map { it.id }
            }.distinct()
            rootsToMutate.forEach {
                setMangaCategories.await(it.manga.id, newCategories)
            }

            Triple(newAccepted, toDiscard, newChapters)
        } else {
            Triple(accepted, emptyList(), emptyList())
        }
    }

    private fun getFavoriteEntryAlternative(
        accepted: ChapterChain,
        toDiscard: List<ChapterChain>,
    ): FavoriteEntryAlternative? {
        val favorite = toDiscard.find { it.manga.favorite } ?: return null

        val gid = EHentaiSearchMetadata.galleryId(accepted.manga.url)
        val token = EHentaiSearchMetadata.galleryToken(accepted.manga.url)

        return FavoriteEntryAlternative(
            otherGid = gid,
            otherToken = token,
            gid = EHentaiSearchMetadata.galleryId(favorite.manga.url),
            token = EHentaiSearchMetadata.galleryToken(favorite.manga.url),
        )
    }

    private fun getHistory(
        currentChapters: List<Chapter>,
        chainsAsChapters: List<Chapter>,
        chainsAsHistory: List<History>,
    ): Pair<List<HistoryUpdate>, List<Long>> {
        val urlByChapterId = chainsAsChapters.associate { it.id to it.url }
        val historyByChapterUrl = chainsAsHistory.groupBy { urlByChapterId[it.chapterId] }
        val newHistory = currentChapters.mapNotNull { chapter ->
            val newHistory = historyByChapterUrl[chapter.url]
                ?.maxByOrNull {
                    it.readAt?.time ?: 0
                }
                ?.takeIf { it.chapterId != chapter.id && it.readAt != null }
            if (newHistory != null) {
                HistoryUpdate(chapter.id, newHistory.readAt!!, newHistory.readDuration)
            } else {
                null
            }
        }
        val currentChapterIds = currentChapters.mapTo(mutableSetOf()) { it.id }
        val historyToDelete = chainsAsHistory.filterNot { it.chapterId in currentChapterIds }
            .map { it.id }
        return newHistory to historyToDelete
    }

    private fun getChapterList(
        accepted: ChapterChain,
        toDiscard: List<ChapterChain>,
        chainsAsChapters: List<Chapter>,
    ): Triple<List<ChapterUpdate>, List<Chapter>, Boolean> {
        val newLastPageRead = chainsAsChapters.maxOfOrNull { it.lastPageRead }

        val chaptersByUrl = accepted.chapters.associateByTo(mutableMapOf()) { it.url }
        var new = false
        toDiscard.forEach { chain ->
            chain.chapters.forEach { chapter ->
                val existing = chaptersByUrl[chapter.url]
                if (existing != null) {
                    val read = existing.read || chapter.read
                    var lastPageRead = existing.lastPageRead.coerceAtLeast(chapter.lastPageRead)
                    if (newLastPageRead != null && lastPageRead <= 0) {
                        lastPageRead = newLastPageRead
                    }
                    val bookmark = existing.bookmark || chapter.bookmark
                    chaptersByUrl[chapter.url] = existing.copy(
                        read = read,
                        lastPageRead = lastPageRead,
                        bookmark = bookmark,
                    )
                } else {
                    new = true
                    val added = Chapter(
                        id = -1,
                        mangaId = accepted.manga.id,
                        url = chapter.url,
                        name = chapter.name,
                        read = chapter.read,
                        bookmark = chapter.bookmark,
                        lastPageRead = if (newLastPageRead != null && chapter.lastPageRead <= 0) {
                            newLastPageRead
                        } else {
                            chapter.lastPageRead
                        },
                        dateFetch = chapter.dateFetch,
                        dateUpload = chapter.dateUpload,
                        chapterNumber = -1.0,
                        scanlator = null,
                        sourceOrder = -1,
                        lastModifiedAt = 0,
                        version = 0,
                        memo = JsonObject.EMPTY,
                    )
                    chaptersByUrl[chapter.url] = added
                }
            }
        }

        val chapters = chaptersByUrl.values.sortedBy { it.dateUpload }
        val updates = mutableListOf<ChapterUpdate>()
        val newChapters = mutableListOf<Chapter>()
        chapters.forEachIndexed { index, chapter ->
            val name = "v${index + 1}: " + chapter.name.substringAfter(" ")
            val chapterNumber = index + 1.0
            val sourceOrder = chapters.lastIndex - index.toLong()
            when (chapter.id) {
                -1L -> newChapters.add(
                    chapter.copy(
                        name = name,
                        chapterNumber = chapterNumber,
                        sourceOrder = sourceOrder,
                    ),
                )
                else -> updates.add(
                    ChapterUpdate(
                        id = chapter.id,
                        name = name.takeUnless { chapter.name == it },
                        chapterNumber = chapterNumber.takeUnless { chapter.chapterNumber == it },
                        sourceOrder = sourceOrder.takeUnless { chapter.sourceOrder == it },
                    ),
                )
            }
        }
        return Triple(updates, newChapters, new)
    }
}

data class GalleryEntry(val gId: String, val gToken: String) {
    class Serializer : MemAutoFlushingLookupTable.EntrySerializer<GalleryEntry> {
        /**
         * Serialize an entry as a String.
         */
        override fun write(entry: GalleryEntry) = with(entry) { "$gId:$gToken" }

        /**
         * Read an entry from a String.
         */
        override fun read(string: String): GalleryEntry {
            val colonIndex = string.indexOf(':')
            return GalleryEntry(
                string.substring(0, colonIndex),
                string.substring(colonIndex + 1, string.length),
            )
        }
    }
}

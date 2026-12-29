package eu.kanade.tachiyomi.extension.en.bbato

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class Bbato : KeiSource() {

    override fun OkHttpClient.Builder.configureClient() = apply {
        rateLimit(2)
    }

    // ============================== Popular ==============================

    override suspend fun getPopularManga(page: Int): MangasPage {
        val path = if (page == 1) "/filter?sort=views" else "/filter?sort=views&page=$page"
        val pageResult = client.get("$baseUrl$path").asJsoup().parseMangasPage()
        if (page != 1 || pageResult.mangas.isNotEmpty()) return pageResult

        val mangas = client.get("$baseUrl/home").asJsoup().select("#most-viewed .mt-rank-item").mapNotNull { element ->
            val href = element.absUrl("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cardTitle = element.selectFirst(".mt-rank-title")?.text() ?: return@mapNotNull null
            SManga.create().apply {
                setUrlWithoutDomain(href)
                title = cardTitle
                thumbnail_url = element.selectFirst("img")?.getImageUrl()
            }
        }
        return MangasPage(mangas, false)
    }

    // ============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val path = if (page == 1) "/updated" else "/updated/page/$page"
        return client.get("$baseUrl$path").asJsoup().parseMangasPage()
    }

    // ============================== Search ===============================

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/filter".toHttpUrl().newBuilder().apply {
            addQueryParameter("keyword", query)

            if (page > 1) {
                addQueryParameter("page", page.toString())
            }

            filters.firstInstanceOrNull<TypeFilter>()?.state?.filter { it.state }?.forEach { addQueryParameter("type[]", it.value) }
            filters.firstInstanceOrNull<GenreFilter>()?.state?.filter { it.state }?.forEach { addQueryParameter("genre[]", it.value) }
            filters.firstInstanceOrNull<StatusFilter>()?.state?.filter { it.state }?.forEach { addQueryParameter("status[]", it.value) }
            filters.firstInstanceOrNull<YearFilter>()?.state?.filter { it.state }?.forEach { addQueryParameter("year[]", it.value) }

            filters.firstInstanceOrNull<MinChapterFilter>()?.selectedValue?.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("minchap", it)
            }

            filters.firstInstanceOrNull<SortFilter>()?.selectedValue?.let {
                addQueryParameter("sort", it)
            }
        }.build()

        return client.get(url).asJsoup().parseMangasPage()
    }

    private fun Document.parseMangasPage(): MangasPage {
        val mangas = select(".mt-updates-grid .mt-card")
            .ifEmpty { select(".original.card-lg .unit") }
            .mapNotNull { element ->
                val poster = element.selectFirst("a.mt-card-cover, a.poster") ?: return@mapNotNull null
                val title = element.selectFirst(".mt-card-title, .info > a")?.text() ?: return@mapNotNull null
                SManga.create().apply {
                    setUrlWithoutDomain(poster.attr("abs:href"))
                    this.title = title
                    thumbnail_url = poster.selectFirst("img")?.getImageUrl()
                }
            }

        val hasNext = selectFirst(".pagination a[rel=next]") != null
        return MangasPage(mangas, hasNext)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val host = url.host.removePrefix("www.")
        if (host != baseUrl.toHttpUrl().host.removePrefix("www.") && host !in setOf("bato1.com", "bato1.co.uk", "bbato.com", "xbato.co.uk")) return null

        val mangaUrl = when {
            url.encodedPath.startsWith("/manga/") -> url.encodedPath.removeSuffix("/")
            url.encodedPath.startsWith("/read/") -> {
                val slug = url.encodedPath.removePrefix("/read/").substringBefore("/")
                "/manga/$slug"
            }
            else -> return null
        }
        return fetchMangaUpdate(
            SManga.create().apply { this.url = mangaUrl },
            emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        ).manga
    }

    // ============================== Details & Chapters ==============================

    private val dateTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val updatedManga = if (fetchDetails) {
            val document = client.get(getMangaUrl(manga)).asJsoup()
            SManga.create().apply {
                url = manga.url
                title = document.selectFirst("h1[itemprop=name]")?.text() ?: throw Exception("Missing title")
                author = document.select(".mt-author-line a")
                    .ifEmpty { document.select(".meta div:has(span:contains(Author)) a") }
                    .joinToString { it.text() }
                description = (
                    document.selectFirst("#synopsisModal p")
                        ?: document.selectFirst(".mt-comic-synopsis p")
                        ?: document.selectFirst(".description")
                    )?.text()
                genre = document.select(".mt-comic-badges a, .mt-hero-genres a")
                    .ifEmpty { document.select(".meta div:has(span:contains(Genres)) a") }
                    .map { it.text() }.distinct().joinToString()
                status = (document.selectFirst(".mt-status-tag") ?: document.selectFirst(".info > p"))?.text().toStatus()
                thumbnail_url = (document.selectFirst(".mt-comic-poster img") ?: document.selectFirst(".poster img"))?.getImageUrl()
                initialized = true
            }
        } else {
            manga
        }

        val updatedChapters = if (fetchChapters) {
            val slug = manga.url.removeSuffix("/").substringAfterLast("/")
            val chapterHeaders = headersBuilder().add("X-Requested-With", "XMLHttpRequest").build()
            val responseDto = client.get("$baseUrl/get-chapter-list?slug=$slug", chapterHeaders).parseAs<ChapterListResponse>()
            responseDto.toSChapterList(slug, dateTimeFormat)
        } else {
            chapters
        }

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun String?.toStatus(): Int = when (this?.trim()?.lowercase(Locale.ENGLISH)) {
        "ongoing", "releasing" -> SManga.ONGOING
        "completed" -> SManga.COMPLETED
        "on hiatus", "on_hiatus" -> SManga.ON_HIATUS
        "discontinued", "cancelled" -> SManga.CANCELLED
        else -> SManga.UNKNOWN
    }

    // =============================== Pages ===============================

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter)).asJsoup()

        return document.select(".pages .page:not(.notice-page) img").mapIndexedNotNull { index, img ->
            img.getImageUrl()?.let { Page(index, imageUrl = it) }
        }
    }

    // ============================== Filters ==============================

    override fun getFilterList(data: JsonElement?): FilterList = getFilters()

    // ============================= Utilities =============================

    private fun Element.getImageUrl(): String? = attr("abs:data-src").ifEmpty { attr("abs:src") }.takeIf { it.isNotEmpty() }
}

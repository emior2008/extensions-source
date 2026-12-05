package eu.kanade.tachiyomi.extension.en.comix

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup

/**
 * Public collections, ported from Comix Test (Collection110 / Collections113).
 *
 * Paste a public collection link into the search box, or into the "Collections" filter group, to
 * browse it with a sort and genre include/exclude. Collections are read from the public page
 * (the site has no API route used here), 28 titles per page.
 */
class CollectionFilters :
    Filter.Group<Filter<*>>(
        "Collections",
        buildList<Filter<*>> {
            add(Link())
            add(CollectionSort())
            Filters.getGenres().forEach { (name, id) -> add(Genre(name, id)) }
        },
    ) {
    class Link : Filter.Text("Collection link")
    class CollectionSort : Filter.Select<String>("Collection sort", CollectionSearch.SORT_LABELS, 0)
    class Genre(name: String, val id: String) : Filter.TriState(name)
}

class CollectionPlan(
    val base: HttpUrl,
    val id: String,
    val sort: String,
    val page: Int,
    val includes: List<String>,
    val excludes: List<String>,
) {
    fun url(page: Int, extraGenre: String?): HttpUrl {
        val genres = if (extraGenre != null && extraGenre !in includes) includes + extraGenre else includes
        return base.newBuilder()
            .addPathSegment("collections")
            .addPathSegment(id)
            .addQueryParameter("sort", sort)
            .addQueryParameter("page", page.toString())
            .apply { if (genres.isNotEmpty()) addQueryParameter("genres", genres.joinToString(",")) }
            .build()
    }

    fun cacheKey() = url(1, null).toString() + "\n" + excludes.joinToString(",")
}

object CollectionSearch {
    val SORT_LABELS = arrayOf("Curated (author's order)", "Most viewed", "Most followed", "Recently updated")
    private val SORT_VALUES = arrayOf("curated", "most_viewed", "most_followed", "recent_updated")

    private const val PAGE_SIZE = 28
    private const val LIMIT = 200
    private const val CACHE_TTL_MS = 3 * 60_000L
    private const val CACHE_SIZE = 3

    private val HOSTS = setOf("comix.to", "comix.ws")
    private val PATH = Regex("""/collections/([1-9][0-9]{0,14})/?""")
    private val SHARE_URL = Regex("""(?i)(?<![a-z0-9:/@._-])https://[^\s<>()]+""")
    private val TITLE_HREF = Regex("""^/title/([A-Za-z0-9]+)-[^/?#]+$""")
    private val ITEM_COUNT = Regex(""""itemCount"\s*:\s*(\d+)""")

    /** The collection id in a public Comix collection URL, or null. */
    fun id(text: String?): String? {
        val url = text?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) }?.toHttpUrlOrNull() ?: return null
        if (url.host.removePrefix("www.") !in HOSTS) return null
        return PATH.matchEntire(url.encodedPath)?.groupValues?.get(1)
    }

    /** A collection id from pasted text that may hold a share message around the link. */
    private fun sharedId(text: String): String? {
        if (text.length > 8192) return null
        id(text)?.let { return it }
        val ids = SHARE_URL.findAll(text).mapNotNull { id(it.value) }.toSet()
        return ids.singleOrNull()
    }

    fun plan(base: String, page: Int, query: String, filters: FilterList): CollectionPlan? {
        val group = filters.filterIsInstance<CollectionFilters>().firstOrNull()
        var id = sharedId(query)
        var sort = SORT_VALUES[0]
        val includes = mutableListOf<String>()
        val excludes = mutableListOf<String>()
        var link: String? = null
        for (item in group?.state.orEmpty()) {
            if (item is CollectionFilters.Link) {
                link = item.state
            } else if (item is CollectionFilters.CollectionSort) {
                SORT_VALUES.getOrNull(item.state)?.let { sort = it }
            } else if (item is CollectionFilters.Genre) {
                if (item.state == Filter.TriState.STATE_INCLUDE) includes += item.id
                if (item.state == Filter.TriState.STATE_EXCLUDE) excludes += item.id
            }
        }
        val pasted = link
        if (id == null && !pasted.isNullOrBlank()) {
            id = sharedId(pasted) ?: throw IllegalArgumentException("Paste a public HTTPS Comix collection link.")
        }
        if (id == null) return null
        val baseUrl = base.toHttpUrl()
        require(baseUrl.host in HOSTS && page >= 1) { "Invalid collection search." }
        return CollectionPlan(baseUrl, id, sort, page, includes, excludes)
    }

    private class State {
        val excluded = HashSet<String>()
        val seen = HashSet<String>()
        val survivors = ArrayList<SManga>()
        var exclusion = 0
        var matchPage = 1
        var basePage = 1
        var exhausted = false
        var saved = 0L

        fun copy() = State().also {
            it.excluded += excluded
            it.seen += seen
            it.survivors += survivors
            it.exclusion = exclusion
            it.matchPage = matchPage
            it.basePage = basePage
            it.exhausted = exhausted
        }
    }

    private val cache = object : LinkedHashMap<String, State>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>?) = size > CACHE_SIZE
    }

    /**
     * Loads one page of a collection. With excluded genres the site can't filter by "not", so
     * titles carrying an excluded genre are collected first, then the base list is walked and filtered.
     */
    suspend fun load(plan: CollectionPlan, fetch: suspend (HttpUrl) -> String): MangasPage {
        if (plan.excludes.isEmpty()) return parsePage(fetch(plan.url(plan.page, null)), plan, filtered = plan.includes.isNotEmpty())
        if (plan.page > LIMIT) throw limit()

        val key = plan.cacheKey()
        val start = (plan.page - 1) * PAGE_SIZE
        val end = start + PAGE_SIZE
        val state = synchronized(cache) {
            val hit = if (plan.page == 1) null else cache[key]
            if (hit != null && System.currentTimeMillis() - hit.saved < CACHE_TTL_MS) hit.copy() else State()
        }

        var requests = 0
        while (true) {
            val url: HttpUrl
            if (state.exclusion < plan.excludes.size) {
                if (state.matchPage > LIMIT) throw limit()
                url = plan.url(state.matchPage, plan.excludes[state.exclusion])
            } else {
                if (state.exhausted || state.survivors.size > end) break
                if (state.basePage > LIMIT) throw limit()
                url = plan.url(state.basePage, null)
            }
            if (++requests > LIMIT) throw limit()
            val result = parsePage(fetch(url), plan, filtered = true)

            if (state.exclusion < plan.excludes.size) {
                result.mangas.forEach { state.excluded += keyOf(it) }
                if (result.hasNextPage) {
                    state.matchPage++
                } else {
                    state.exclusion++
                    state.matchPage = 1
                }
            } else {
                for (manga in result.mangas) {
                    val id = keyOf(manga)
                    if (id !in state.excluded && state.seen.add(id)) state.survivors += manga
                }
                state.basePage++
                state.exhausted = !result.hasNextPage
            }
        }

        synchronized(cache) {
            state.saved = System.currentTimeMillis()
            cache[key] = state
        }
        val from = minOf(start, state.survivors.size)
        val to = minOf(end, state.survivors.size)
        return MangasPage(state.survivors.subList(from, to).toList(), state.survivors.size > end)
    }

    private fun limit() = IllegalStateException("This collection is too large for exclusion. Narrow the included genres first.")

    private fun keyOf(manga: SManga): String {
        val url = manga.url.ifEmpty { throw IllegalStateException("Comix returned a title without a URL.") }
        return TITLE_HREF.matchEntire("/title$url")?.groupValues?.get(1) ?: url
    }

    private fun parsePage(html: String, plan: CollectionPlan, filtered: Boolean): MangasPage {
        val doc = Jsoup.parse(html, plan.base.toString())
        val items = LinkedHashMap<String, SManga>()
        for (a in doc.select(".cdp__list .list-grid a[href^=\"/title/\"]")) {
            val href = a.attr("href")
            val hid = TITLE_HREF.matchEntire(href)?.groupValues?.get(1) ?: continue
            if (hid in items) continue
            val img = a.selectFirst("img") ?: a.parent()?.selectFirst("img")
            val label = a.selectFirst(".card__title") ?: a.selectFirst("[title]")
            val title = (label?.attr("title")?.ifBlank { null } ?: label?.text()?.ifBlank { null } ?: img?.attr("alt") ?: a.text()).trim()
            if (title.isEmpty()) continue
            items[hid] = SManga.create().apply {
                url = href.removePrefix("/title")
                this.title = title
                thumbnail_url = img?.let { it.absUrl("src").ifEmpty { it.absUrl("data-src") } }
                    ?.takeIf { it.startsWith("https://") }
            }
        }
        if (items.isEmpty() && plan.page == 1 && !filtered) {
            throw Exception("Couldn't read this collection. Open it in WebView to pass the site's check.")
        }
        val shown = doc.selectFirst(".cdp__list .list-count strong")?.text()?.filter(Char::isDigit)?.toIntOrNull()
        val count = shown ?: if (filtered) null else ITEM_COUNT.find(html)?.groupValues?.get(1)?.toIntOrNull()
        val hasNext = if (count != null) plan.page * PAGE_SIZE < count else items.size >= PAGE_SIZE
        return MangasPage(items.values.toList(), hasNext)
    }
}

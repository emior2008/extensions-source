package eu.kanade.tachiyomi.extension.en.comix

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Pasting a public Comix browse URL into the search box applies that page's filters,
 * merged with whatever is selected in the filter sheet. Ported from Comix Test's BrowseLinks114.
 *
 * The site's own URL parameter names are translated to the API's names. Unknown parameters are dropped.
 */
object BrowseLinks {
    class Link(val keyword: String, val params: Map<String, List<String>>)

    private val HOSTS = setOf("comix.to", "comix.ws")

    /** Names whose values are combined with the filter sheet's values instead of replacing them. */
    private val UNION = setOf("authors[]", "artists[]", "genres_in[]", "genres_ex[]", "demographics[]")

    private val LIST_PARAMS = mapOf(
        "authors" to "authors[]",
        "artists" to "artists[]",
        "genres_in" to "genres_in[]",
        "genres_ex" to "genres_ex[]",
        "tags_in" to "genres_in[]",
        "tags_ex" to "genres_ex[]",
        "formats" to "genres_in[]",
        "demos" to "demographics[]",
        "demographics" to "demographics[]",
        "types" to "types[]",
        "statuses" to "statuses[]",
        "content_rating" to "content_rating[]",
    )

    private val SCALAR_PARAMS = setOf("year_from", "year_to", "min_chap", "max_chap", "genres_mode")
    private val ORDER_KEY = Regex("""order\[(\w+)]""")

    fun parse(text: String): Link? {
        if (text.length > 8192) return null
        val url = text.trim().takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
            ?.toHttpUrlOrNull() ?: return null
        if (url.host.removePrefix("www.") !in HOSTS) return null
        if (url.pathSegments.firstOrNull() != "browse") return null

        val params = LinkedHashMap<String, MutableList<String>>()
        var keyword = ""
        for (i in 0 until url.querySize) {
            val rawName = url.queryParameterName(i)
            val value = url.queryParameterValue(i).orEmpty()
            val name = rawName.removeSuffix("[]")
            val parts = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            when {
                name == "page" -> Unit
                name == "q" || name == "keyword" -> keyword = value.trim()
                name in LIST_PARAMS -> params.getOrPut(LIST_PARAMS.getValue(name)) { mutableListOf() }.addAll(parts)
                name in SCALAR_PARAMS -> if (value.isNotEmpty()) params[name] = mutableListOf(value)
                ORDER_KEY.matches(rawName) && value in setOf("asc", "desc") -> params[rawName] = mutableListOf(value)
                name == "sort" && value.isNotEmpty() -> {
                    val field = value.removePrefix("-")
                    if (field.matches(Regex("""\w+"""))) {
                        params["order[$field]"] = mutableListOf(if (value.startsWith("-")) "desc" else "asc")
                    }
                }
            }
        }
        params.replaceAll { _, list -> list.distinct().toMutableList() }
        return Link(keyword, params)
    }

    /** Combines the URL built from the filter sheet with the pasted link's filters. */
    fun merge(selected: HttpUrl, link: Link): HttpUrl {
        val out = LinkedHashMap<String, MutableList<String>>()
        for (i in 0 until selected.querySize) {
            out.getOrPut(selected.queryParameterName(i)) { mutableListOf() }.add(selected.queryParameterValue(i).orEmpty())
        }
        // The link's sort replaces the sheet's sort.
        if (link.params.keys.any { it.startsWith("order[") }) out.keys.removeAll { it.startsWith("order[") }

        for ((name, values) in link.params) {
            when (name) {
                in UNION -> out[name] = ((out[name].orEmpty()) + values).distinct().toMutableList()
                "min_chap", "max_chap" -> {
                    val prior = out[name]?.firstOrNull()?.toIntOrNull()
                    val value = values.firstOrNull()?.toIntOrNull()
                    val merged = when {
                        value == null -> prior
                        prior == null -> value
                        name == "min_chap" -> maxOf(prior, value)
                        else -> minOf(prior, value)
                    }
                    if (merged != null) out[name] = mutableListOf(merged.toString())
                }
                else -> out[name] = values.toMutableList()
            }
        }

        val builder = selected.newBuilder().query(null)
        for ((name, values) in out) values.forEach { builder.addQueryParameter(name, it) }
        return builder.build()
    }
}

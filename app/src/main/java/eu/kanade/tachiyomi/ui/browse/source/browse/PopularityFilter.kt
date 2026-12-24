package eu.kanade.tachiyomi.ui.browse.source.browse

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList

private val SORT_FILTER_NAME_KEYWORDS = listOf(
    "sort",
    "order",
    "orden",
    "ordenar",
    "clasificar",
)

private val SORT_VALUE_HINT_KEYWORDS = listOf(
    "popular",
    "alphabet",
    "alfab",
    "a-z",
    "views",
    "vistas",
    "latest",
    "reciente",
)

private val POPULARITY_KEYWORD_TIERS = listOf(
    listOf("most popular", "más popular", "mas popular", "popularidad", "popular"),
    listOf("most viewed", "más visto", "mas visto", "lecturas", "trending", "tendencia", "view", "vista", "reads", "hot"),
    listOf("puntuación", "puntuacion", "calificación", "calificacion", "rating", "score", "rank", "top", "follow", "favorit", "bookmark"),
)

internal fun isSortSelectFilter(filter: Filter.Select<*>): Boolean {
    val name = filter.name.lowercase()
    if (SORT_FILTER_NAME_KEYWORDS.any { it in name }) return true
    val stringValues = filter.values.filterIsInstance<String>().map { it.lowercase() }
    return stringValues.any { value -> SORT_VALUE_HINT_KEYWORDS.any { hint -> hint in value } }
}

private fun findPopularityIndex(values: List<String>): Int {
    val lowered = values.map { it.lowercase() }
    for (tier in POPULARITY_KEYWORD_TIERS) {
        for (keyword in tier) {
            val index = lowered.indexOfFirst { keyword in it }
            if (index != -1) return index
        }
    }
    return -1
}

/**
 * Configures any sort filter in [filters] to sort by highest popularity descending.
 * Returns `true` if a popularity sort option was found and applied.
 */
internal fun applyPopularitySort(
    filters: FilterList,
    skipFilter: Filter<*>? = null,
): Boolean {
    for (filter in filters) {
        if (filter === skipFilter) continue
        when (filter) {
            is Filter.Sort -> {
                val index = findPopularityIndex(filter.values.toList())
                if (index != -1) {
                    filter.state = Filter.Sort.Selection(index = index, ascending = false)
                    return true
                }
            }

            is Filter.Select<*> -> {
                if (!isSortSelectFilter(filter)) continue
                val index = findPopularityIndex(filter.values.filterIsInstance<String>())
                if (index != -1) {
                    filter.state = index
                    return true
                }
            }

            else -> {}
        }
    }
    return false
}

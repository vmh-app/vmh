package eu.kanade.tachiyomi.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingSource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.browse.source.browse.applyPopularitySort
import eu.kanade.tachiyomi.ui.browse.source.browse.isSortSelectFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import mihon.domain.extension.model.ContentWarning
import mihon.domain.manga.model.toDomainManga
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.domain.source.repository.SourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.updates.interactor.GetUpdates
import tachiyomi.domain.updates.model.UpdatesWithRelations
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class HomeViewModel(
    getUpdates: GetUpdates,
    getHistory: GetHistory,
    getLibraryManga: GetLibraryManga,
    private val getNextChapters: GetNextChapters,
    private val networkToLocalManga: NetworkToLocalManga,
    private val sourceRepository: SourceRepository,
    private val sourceManager: SourceManager,
    private val sourcePreferences: SourcePreferences,
) : ViewModel() {

    val updates: StateFlow<List<UpdatesWithRelations>> = getUpdates.subscribe(
        instant = Clock.System.now().minus(3, DateTimeUnit.MONTH, TimeZone.currentSystemDefault()),
        unread = null,
        started = null,
        bookmarked = null,
        hideExcludedScanlators = false,
        includedCategories = emptyList(),
        excludedCategories = emptyList(),
    )
        .map { list ->
            list.sortedByDescending { it.dateFetch }
                .distinctBy { it.mangaId }
                .take(20)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val history: StateFlow<List<HomeHistoryItem>> = combine(
        getHistory.subscribe(""),
        getLibraryManga.subscribe(),
    ) { historyList, libraryList ->
        val libraryById = libraryList.associateBy { it.manga.id }
        historyList.asSequence()
            .filter { it.mangaId in libraryById }
            .distinctBy { it.mangaId }
            .take(HISTORY_ITEM_LIMIT)
            .map { hist ->
                val libManga = libraryById.getValue(hist.mangaId)
                val progress = if (libManga.totalChapters > 0) {
                    (libManga.readCount.toFloat() / libManga.totalChapters.toFloat()).coerceIn(0f, 1f)
                } else {
                    null
                }

                HomeHistoryItem(
                    history = hist,
                    progress = progress,
                    sourceId = libManga.manga.source,
                    favorite = true,
                )
            }
            .toList()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _genreSamples = MutableStateFlow<List<HomeGenreSample>>(emptyList())
    val genreSamples: StateFlow<List<HomeGenreSample>> = _genreSamples.asStateFlow()
    private var samplesLoadedAt: Instant? = null
    private var samplesJob: Job? = null
    private var samplesAttempts = 0

    /**
     * Ejemplos por genero traidos de la propia fuente: tres portadas distintas por genero, sin
     * repetir una obra entre generos. Se piden despues del banner para no retrasar el Inicio.
     */
    fun refreshGenreSamples(force: Boolean = false) {
        launchGenreSamplesRefresh(force = force, isRetry = false)
    }

    private fun launchGenreSamplesRefresh(force: Boolean, isRetry: Boolean) {
        val loadedAt = samplesLoadedAt
        if (!force && loadedAt != null && Clock.System.now() - loadedAt < HERO_CACHE_TTL) return
        if (!isRetry) {
            if (samplesJob?.isActive == true) return
            samplesAttempts = 0
        }
        samplesJob?.cancel()
        samplesJob = viewModelScope.launch {
            val source = mostUsedOnlineSource() ?: return@launch
            val loaded = runCatching { loadGenreSamples(source) }.getOrDefault(emptyList())
            if (loaded.isNotEmpty()) {
                _genreSamples.value = loaded
                samplesLoadedAt = Clock.System.now()
                samplesAttempts = 0
                return@launch
            }
            if (samplesAttempts < SAMPLES_RETRY_DELAYS_MILLIS.size) {
                val retryDelay = SAMPLES_RETRY_DELAYS_MILLIS[samplesAttempts]
                samplesAttempts++
                delay(retryDelay)
                launchGenreSamplesRefresh(force = true, isRetry = true)
            }
        }
    }

    private val _hero = MutableStateFlow(HomeHeroState())
    val hero: StateFlow<HomeHeroState> = _hero.asStateFlow()
    private var heroLoadedAt: Instant? = null
    private var heroJob: Job? = null
    private var heroAttempts = 0

    init {
        // El banner y los generos dependen tanto de las fuentes con mangas guardados como de que
        // las extensiones hayan terminado de cargarse en SourceManager. Al observar ambos flujos,
        // el Inicio se carga en cuanto la fuente esta lista sin tener que cambiar de pestaña.
        viewModelScope.launch {
            combine(
                getLibraryManga.subscribe().map { library ->
                    library.asSequence()
                        .map { it.manga.source }
                        .distinct()
                        .sorted()
                        .toList()
                },
                sourceManager.sources.map { sources ->
                    sources.asSequence()
                        .filterIsInstance<HttpSource>()
                        .map { it.id }
                        .distinct()
                        .sorted()
                        .toSet()
                },
            ) { librarySources, onlineSourceIds ->
                librarySources.filter { it in onlineSourceIds }
            }
                .distinctUntilChanged()
                .collect { readySources ->
                    if (readySources.isEmpty()) return@collect
                    if (_hero.value.items.isEmpty()) {
                        refreshHero(force = true)
                    } else if (_genreSamples.value.isEmpty()) {
                        refreshGenreSamples(force = true)
                    }
                }
        }
    }

    fun refreshHero(force: Boolean = false) {
        launchHeroRefresh(force = force, isRetry = false)
    }

    private fun launchHeroRefresh(force: Boolean, isRetry: Boolean) {
        val loadedAt = heroLoadedAt
        if (!force && loadedAt != null && Clock.System.now() - loadedAt < HERO_CACHE_TTL) return
        if (!isRetry) {
            if (heroJob?.isActive == true) return
            heroAttempts = 0
        }
        heroJob?.cancel()
        heroJob = viewModelScope.launch {
            val source = withContext(Dispatchers.IO) { mostUsedOnlineSource() }
            if (source == null) {
                scheduleHeroRetry()
                return@launch
            }

            val sourceLabel = if (source.lang.isBlank()) {
                source.name
            } else {
                "${source.name} (${source.lang.uppercase()})"
            }
            val sourceGenres = withContext(Dispatchers.IO) {
                runCatching { genreNames(source) }.getOrDefault(emptyList())
            }

            // Emitir generos de inmediato (lectura local sin red) para que no queden bloqueados
            // si la peticion de populares tarda o falla al iniciar la app.
            if (_hero.value.sourceGenres.isEmpty() && sourceGenres.isNotEmpty()) {
                _hero.value = _hero.value.copy(
                    sourceId = source.id,
                    sourceLabel = sourceLabel,
                    sourceGenres = sourceGenres,
                )
            }

            val loaded = runCatching { loadHero(source, sourceLabel, sourceGenres) }.getOrNull()
            // Un Inicio sin banner no se memoriza: si la fuente tardo o fallo, se reintenta en
            // vez de quedarse vacio hasta reiniciar la app.
            if (loaded != null && loaded.items.isNotEmpty()) {
                _hero.value = loaded
                heroLoadedAt = Clock.System.now()
                heroAttempts = 0
                // Cargar muestras de genero despues del banner para no saturar la fuente.
                if (_genreSamples.value.isEmpty()) {
                    refreshGenreSamples(force = true)
                }
                return@launch
            }
            scheduleHeroRetry()
        }
    }

    private suspend fun scheduleHeroRetry() {
        if (heroAttempts < HERO_RETRY_DELAYS_MILLIS.size) {
            val retryDelay = HERO_RETRY_DELAYS_MILLIS[heroAttempts]
            heroAttempts++
            delay(retryDelay)
            launchHeroRefresh(force = true, isRetry = true)
        } else if (_genreSamples.value.isEmpty()) {
            // Aunque el banner falle, intentar cargar los generos igualmente.
            refreshGenreSamples(force = true)
        }
    }

    private suspend fun loadHero(
        source: Source,
        sourceLabel: String,
        sourceGenres: List<String>,
    ): HomeHeroState = withContext(Dispatchers.IO) {
        val showNsfw = ContentWarning.NSFW in sourcePreferences.enabledContentWarnings.get()

        val page = sourceRepository.getPopular(source.id).load(
            PagingSource.LoadParams.Refresh(key = null, loadSize = 30, placeholdersEnabled = false),
        ) as? PagingSource.LoadResult.Page

        val items = page?.data.orEmpty()
            .asSequence()
            .filter { showNsfw || !hasAdultGenre(it) }
            .filter { it.title.isNotBlank() }
            .take(HERO_ITEM_COUNT)
            .map { manga ->
                HomeHeroItem(
                    mangaId = manga.id,
                    title = manga.title,
                    coverData = manga.asMangaCover(),
                )
            }
            .toList()

        HomeHeroState(
            items = items,
            sourceId = source.id,
            sourceLabel = sourceLabel,
            sourceGenres = sourceGenres,
        )
    }

    private suspend fun loadGenreSamples(source: Source): List<HomeGenreSample> = withContext(Dispatchers.IO) {
        val genres = runCatching { genreNames(source) }.getOrDefault(emptyList())
        if (genres.isEmpty()) return@withContext emptyList()
        val showNsfw = ContentWarning.NSFW in sourcePreferences.enabledContentWarnings.get()

        val plannedGenres = genres.take(GENRE_SAMPLE_LIMIT).mapNotNull { genre ->
            val filterResult = buildGenreFilters(source, genre) ?: return@mapNotNull null
            genre to filterResult
        }
        if (plannedGenres.isEmpty()) return@withContext emptyList()

        // Si alguna fuente no tiene filtro de orden por popularidad (ej. solo A-Z / Z-A),
        // agrupamos sus mangas mas populares por genero (pidiendo detalles solo si faltan generos)
        // para que las tarjetas muestren obras populares reales en vez de simbolos/numeros A-Z.
        val needsPopularityFallback = plannedGenres.any { !it.second.sortedByPopularity }
        val popularPool = if (needsPopularityFallback) {
            fetchPopularPoolWithGenres(source, showNsfw)
        } else {
            emptyList()
        }
        val popularRankByUrl = popularPool.withIndex().associate { (idx, entry) -> entry.sManga.url to idx }

        val popularByGenre = buildMap<String, MutableList<HomeHeroItem>> {
            for ((genre, _) in plannedGenres) {
                put(genre.lowercase(), mutableListOf())
            }
            for (entry in popularPool) {
                val entryGenres = entry.genres.map { it.trim().lowercase() }.toSet()
                for ((genre, _) in plannedGenres) {
                    if (genre.lowercase() in entryGenres) {
                        getValue(genre.lowercase()).add(entry.item)
                    }
                }
            }
        }

        val seen = mutableSetOf<Long>()
        val semaphore = Semaphore(GENRE_SAMPLE_CONCURRENCY)
        val fallbackResults = coroutineScope {
            plannedGenres.map { (genre, filterResult) ->
                val fromPopular = if (!filterResult.sortedByPopularity) {
                    popularByGenre[genre.lowercase()].orEmpty()
                        .filter { seen.add(it.mangaId) }
                        .take(GENRE_SAMPLE_COUNT)
                } else {
                    emptyList()
                }
                async {
                    if (fromPopular.size >= GENRE_SAMPLE_COUNT) {
                        HomeGenreSample(genre = genre, items = fromPopular)
                    } else {
                        val needed = GENRE_SAMPLE_COUNT - fromPopular.size
                        val extra = semaphore.withPermit {
                            loadGenreSampleItems(
                                source = source,
                                filters = filterResult.filters,
                                sortedByPopularity = filterResult.sortedByPopularity,
                                popularRankByUrl = popularRankByUrl,
                                showNsfw = showNsfw,
                                limit = GENRE_SAMPLE_COUNT + needed,
                            )
                        }
                        HomeGenreSample(
                            genre = genre,
                            items = fromPopular + extra.filterNot { item -> fromPopular.any { it.mangaId == item.mangaId } },
                        )
                    }
                }
            }.awaitAll()
        }

        val finalSeen = mutableSetOf<Long>()
        fallbackResults.mapNotNull { sample ->
            val items = sample.items.filter { finalSeen.add(it.mangaId) }.take(GENRE_SAMPLE_COUNT)
            if (items.isEmpty()) null else sample.copy(items = items)
        }
    }

    private data class PopularPoolEntry(
        val sManga: SManga,
        val genres: List<String>,
        val item: HomeHeroItem,
    )

    private suspend fun fetchPopularPoolWithGenres(
        source: Source,
        showNsfw: Boolean,
    ): List<PopularPoolEntry> {
        val page = withTimeoutOrNull(POPULAR_PAGE_TIMEOUT_MILLIS) {
            runCatching { source.getPopularManga(1) }.getOrNull()
        } ?: return emptyList()

        val seenUrls = mutableSetOf<String>()
        val rawPool = page.mangas
            .filter { it.title.isNotBlank() && seenUrls.add(it.url) }
            .take(POPULAR_POOL_LIMIT)
        if (rawPool.isEmpty()) return emptyList()

        val domainMangas = rawPool.map { it.toDomainManga(source.id) }
        val resolved = runCatching { networkToLocalManga(domainMangas) }.getOrDefault(emptyList())
        if (resolved.isEmpty()) return emptyList()
        val resolvedByUrl = resolved.associateBy { it.url }

        val detailSemaphore = Semaphore(POPULAR_DETAIL_CONCURRENCY)
        val entries = coroutineScope {
            rawPool.mapNotNull { sManga ->
                val localManga = resolvedByUrl[sManga.url] ?: return@mapNotNull null
                async {
                    val existingGenres = localManga.genre?.takeIf { it.isNotEmpty() }
                        ?: sManga.getGenres()?.takeIf { it.isNotEmpty() }
                    val genres = existingGenres ?: detailSemaphore.withPermit {
                        withTimeoutOrNull(DETAIL_TIMEOUT_MILLIS) {
                            runCatching {
                                source.getMangaUpdate(
                                    manga = sManga,
                                    chapters = emptyList(),
                                    fetchDetails = true,
                                    fetchChapters = false,
                                ).manga.getGenres().orEmpty()
                            }.getOrNull()
                        }.orEmpty()
                    }
                    PopularPoolEntry(
                        sManga = sManga,
                        genres = genres,
                        item = HomeHeroItem(
                            mangaId = localManga.id,
                            title = localManga.title,
                            coverData = localManga.asMangaCover(),
                        ),
                    )
                }
            }.awaitAll()
        }

        return entries.filter { entry ->
            showNsfw || entry.genres.none { g -> ADULT_GENRES.any { it.equals(g.trim(), ignoreCase = true) } }
        }
    }

    private suspend fun loadGenreSampleItems(
        source: Source,
        filters: FilterList,
        sortedByPopularity: Boolean,
        popularRankByUrl: Map<String, Int>,
        showNsfw: Boolean,
        limit: Int,
    ): List<HomeHeroItem> {
        val page = withTimeoutOrNull(SEARCH_TIMEOUT_MILLIS) {
            runCatching { source.getSearchManga(1, "", filters) }.getOrNull()
        } ?: return emptyList()

        val filtered = page.mangas
            .filter { it.title.isNotBlank() }
            .filter { showNsfw || !hasAdultGenre(it) }

        val ordered = if (!sortedByPopularity && popularRankByUrl.isNotEmpty()) {
            filtered.sortedBy { popularRankByUrl[it.url] ?: Int.MAX_VALUE }
        } else {
            filtered
        }

        val mangas = ordered
            .take(limit)
            .map { it.toDomainManga(source.id) }
        if (mangas.isEmpty()) return emptyList()

        val resolved = runCatching { networkToLocalManga(mangas) }.getOrDefault(emptyList())
        return resolved.map { manga ->
            HomeHeroItem(
                mangaId = manga.id,
                title = manga.title,
                coverData = manga.asMangaCover(),
            )
        }
    }

    private data class GenreFilterResult(
        val filters: FilterList,
        val sortedByPopularity: Boolean,
    )

    /** Aplica el genero y orden por popularidad sobre una copia nueva de los filtros. */
    private fun buildGenreFilters(source: Source, genreName: String): GenreFilterResult? {
        val filters = source.getFilterList()
        var matchedFilter: Filter<*>? = null

        outer@ for (sourceFilter in filters) {
            if (sourceFilter is Filter.Group<*>) {
                for (filter in sourceFilter.state) {
                    val child = filter as? Filter<*> ?: continue
                    if (child.name.equals(genreName, ignoreCase = true)) {
                        when (child) {
                            is Filter.TriState -> child.state = 1
                            is Filter.CheckBox -> child.state = true
                            else -> {}
                        }
                        matchedFilter = sourceFilter
                        break@outer
                    }
                }
            } else if (sourceFilter is Filter.Select<*>) {
                if (isSortSelectFilter(sourceFilter)) continue
                val index = sourceFilter.values.filterIsInstance<String>()
                    .indexOfFirst { it.equals(genreName, ignoreCase = true) }
                if (index != -1) {
                    sourceFilter.state = index
                    matchedFilter = sourceFilter
                    break@outer
                }
            }
        }

        if (matchedFilter == null) return null
        val sortedByPopularity = applyPopularitySort(filters, skipFilter = matchedFilter)
        return GenreFilterResult(filters = filters, sortedByPopularity = sortedByPopularity)
    }

    private fun hasAdultGenre(manga: SManga): Boolean {
        return manga.getGenres().orEmpty().any { genre ->
            ADULT_GENRES.any { it.equals(genre.trim(), ignoreCase = true) }
        }
    }

    private suspend fun mostUsedOnlineSource(): Source? {
        return sourceRepository.getSourcesWithFavoriteCount()
            .first()
            .sortedByDescending { it.second }
            .mapNotNull { (source, count) -> if (count > 0) sourceManager.get(source.id) else null }
            .firstOrNull { it is HttpSource }
    }

    private fun genreNames(source: Source): List<String> {
        val names = mutableListOf<String>()
        source.getFilterList().forEach { filter ->
            when (filter) {
                is Filter.Group<*> -> filter.state.forEach { child ->
                    (child as? Filter<*>)?.name?.takeIf { it.isNotBlank() }?.let(names::add)
                }

                is Filter.Select<*> -> {
                    if (!isSortSelectFilter(filter)) {
                        filter.values.drop(1)
                            .filterIsInstance<String>()
                            .forEach { if (it.isNotBlank()) names.add(it) }
                    }
                }

                else -> {}
            }
        }
        return names.distinct().take(SOURCE_GENRE_COUNT)
    }

    private fun hasAdultGenre(manga: Manga): Boolean {
        return manga.genre.orEmpty().any { genre -> ADULT_GENRES.any { it.equals(genre.trim(), ignoreCase = true) } }
    }

    suspend fun getNextChapter(mangaId: Long, chapterId: Long): Chapter? {
        return getNextChapters.await(mangaId, chapterId, onlyUnread = false).firstOrNull()
    }

    companion object {
        const val HERO_ITEM_COUNT = 6
        const val SOURCE_GENRE_COUNT = 12
        const val GENRE_SAMPLE_LIMIT = 6
        const val GENRE_SAMPLE_COUNT = 3
        const val GENRE_SAMPLE_CONCURRENCY = 2
        const val POPULAR_POOL_LIMIT = 12
        const val POPULAR_DETAIL_CONCURRENCY = 3
        const val POPULAR_PAGE_TIMEOUT_MILLIS = 6000L
        const val DETAIL_TIMEOUT_MILLIS = 4000L
        const val SEARCH_TIMEOUT_MILLIS = 6000L
        const val HISTORY_ITEM_LIMIT = 5
        val HERO_RETRY_DELAYS_MILLIS = longArrayOf(1500L, 3000L, 5000L)
        val SAMPLES_RETRY_DELAYS_MILLIS = longArrayOf(2000L, 4000L)
        val HERO_CACHE_TTL = 30.minutes
    }
}

data class HomeHistoryItem(
    val history: HistoryWithRelations,
    val progress: Float?,
    val sourceId: Long,
    val favorite: Boolean,
)

data class HomeHeroItem(
    val mangaId: Long,
    val title: String,
    val coverData: MangaCover,
)

data class HomeHeroState(
    val items: List<HomeHeroItem> = emptyList(),
    val sourceId: Long? = null,
    val sourceLabel: String = "",
    val sourceGenres: List<String> = emptyList(),
)

/** Un genero de la fuente con sus portadas de ejemplo. */
data class HomeGenreSample(
    val genre: String,
    val items: List<HomeHeroItem>,
)

private val ADULT_GENRES = setOf("Adult", "Ecchi", "Smut", "Hentai", "Doujinshi", "18+")

package org.koitharu.kotatsu.parsers.site.anime.ar

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CookieJar
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.AnimeStream
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.network.OkHttpWebClient
import org.koitharu.kotatsu.parsers.network.UserAgents
import org.koitharu.kotatsu.parsers.network.WebClient
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.parseRaw
import org.koitharu.kotatsu.parsers.util.urlEncoded
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import java.net.URI
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Parser for the catalogue and episode servers used by the official Anime
 * Slayer Android application. The public website is only a download page.
 */
@MangaSourceParser("ANIME_SLAYER", "Anime Slayer", "ar", ContentType.ANIME)
internal class AnimeSlayer(context: MangaLoaderContext) : PagedMangaParser(
	context = context,
	source = MangaParserSource.ANIME_SLAYER,
	pageSize = PAGE_SIZE,
	searchPageSize = PAGE_SIZE,
) {
	/**
	 * Debug and release applications use different persistent cookie/cache stores. Anime
	 * Slayer's API and public video providers do not require a signed-in session, therefore
	 * reusing persisted state can only make identical parser code behave differently. Keep
	 * this source stateless while retaining the application's interceptors and proxy setup.
	 */
	private val statelessWebClient: WebClient by lazy {
		OkHttpWebClient(
			context.httpClient.newBuilder()
				.cookieJar(CookieJar.NO_COOKIES)
				.cache(null)
				.callTimeout(10, TimeUnit.SECONDS)
				.build(),
			source,
		)
	}

	override val userAgentKey = ConfigKey.UserAgent(UserAgents.FIREFOX_MOBILE)

	override val configKeyDomain = ConfigKey.Domain("anslayer.com")

	override val iconUrl =
		"https://raw.githubusercontent.com/hany18h/kotatsu-parsers/master/src/main/kotlin/org/koitharu/kotatsu/parsers/icons/AnimeSlayer.png"

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.RELEVANCE,
	)

	override val filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("User-Agent", UserAgents.FIREFOX_MOBILE)
		.build()

	override suspend fun getFilterOptions() = MangaListFilterOptions()

	override suspend fun getListPage(
		page: Int,
		order: SortOrder,
		filter: MangaListFilter,
	): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		val payload = JSONObject()
			.put("_limit", PAGE_SIZE)
			.put("_offset", (page - 1).coerceAtLeast(0) * PAGE_SIZE)
			.put("_order_by", when (order) {
				SortOrder.ALPHABETICAL -> "anime_name_asc"
				else -> "latest_first"
			})
			.put("list_type", when {
				query.isNotEmpty() -> "filter"
				order == SortOrder.ALPHABETICAL -> "anime_list"
				order == SortOrder.UPDATED -> "latest_updated_episode_new"
				else -> "filter"
			})
		if (query.isNotEmpty()) {
			payload.put("anime_name", query)
		}
		payload.put("just_info", "Yes")

		val response = statelessWebClient.httpGet(
			"$API_BASE/animes/get-published-animes?json=${payload.toString().urlEncoded()}",
			apiHeaders(),
		).parseJson()
		val data = response.optJSONObject("response")?.optJSONArray("data") ?: return emptyList()
		return buildList {
			for (index in 0 until data.length()) {
				data.optJSONObject(index)?.let(::parseAnime)?.let(::add)
			}
		}.distinctBy(Manga::id)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val animeId = manga.url.substringAfter(ANIME_PATH).substringBefore('/')
		if (animeId.isBlank()) return manga
		val details = loadDetails(animeId) ?: return manga
		episodeRows(details)?.let { recentEpisodes.remember(animeId, it) }
		val cover = details.optString("anime_cover_image_full_url")
			.takeIf(String::isNotBlank)
			?: details.optString("anime_cover_image_url").takeIf(String::isNotBlank)
			?: manga.coverUrl
		val tags = parseTags(details.optString("anime_genres"))
		val englishTitle = details.optString("anime_english_title").takeIf(String::isNotBlank)

		return manga.copy(
			title = details.optString("anime_name").takeIf(::isValidTitle) ?: manga.title,
			altTitles = setOfNotNull(englishTitle).ifEmpty { manga.altTitles },
			publicUrl = "https://anslayer.com/",
			coverUrl = cover,
			largeCoverUrl = cover,
			description = details.optString("anime_description").takeIf(String::isNotBlank)
				?: manga.description,
			tags = tags.ifEmpty { manga.tags },
			state = parseState(details.optString("anime_status")) ?: manga.state,
			rating = parseRating(details.optString("anime_rating")).takeUnless {
				it == RATING_UNKNOWN
			} ?: manga.rating,
			contentRating = parseContentRating(details.optString("anime_age_rating")),
			chapters = parseEpisodes(animeId, episodeRows(details)),
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = emptyList()

	override suspend fun getVideoStreams(chapter: MangaChapter): List<AnimeStream> {
		val parts = chapter.url.substringAfter(EPISODE_PATH).split('/', limit = 2)
		require(EPISODE_PATH in chapter.url && parts.size == 2 && parts.all(String::isNotBlank)) {
			"Unsupported Anime Slayer episode URL: ${chapter.url}"
		}
		val animeId = parts[0]
		val episodeId = parts[1]
		val episodes = recentEpisodes.get(animeId, episodeId) {
			loadDetails(animeId)?.let(::episodeRows)
		} ?: return emptyList()
		val servers = findEpisode(episodes, episodeId, chapter.number)?.optJSONArray("episode_urls")
		if (servers == null || servers.length() == 0) {
			recentEpisodes.forget(episodes)
			return emptyList()
		}

		val available = uniqueServers(servers)
		val advertised = available.mapNotNull(::serverLink).mapTo(hashSetOf(), ::mirrorKey)
		try {
			val streams = resolveAvailable(available, 18_000) { server ->
				resolveServer(server, advertised)
			}
			if (streams.isEmpty()) throw IOException("لا توجد روابط تشغيل متاحة لهذه الحلقة من أنمي سلاير حاليًا.")
			return streams
		} catch (error: Exception) {
			recentEpisodes.forget(episodes)
			throw error
		}
	}

	// Details already contain every episode and its mirrors. Reuse one short-lived
	// snapshot, not the media responses or a growing list of entire series.
	private val recentEpisodes = EpisodeSnapshot()

	internal class EpisodeSnapshot(private val clock: () -> Long = System::nanoTime) {
		private class Entry(val anime: String, val rows: JSONArray, val loadedAt: Long)
		private val current = AtomicReference<Entry?>()
		private val loading = Mutex()

		fun remember(anime: String, rows: JSONArray) {
			if (rows.length() > 0) current.set(Entry(anime, rows, clock()))
		}

		fun forget(rows: JSONArray) {
			val entry = current.get() ?: return
			if (entry.rows === rows) current.compareAndSet(entry, null)
		}

		suspend fun get(anime: String, episode: String, fetch: suspend () -> JSONArray?): JSONArray? = loading.withLock {
			val cached = current.get()
			if (cached != null && cached.anime == anime && clock() - cached.loadedAt < 60_000_000_000L &&
				(0 until cached.rows.length()).any { index ->
					val row = cached.rows.optJSONObject(index)
					row?.optString("episode_id") == episode && (row.optJSONArray("episode_urls")?.length() ?: 0) > 0
				}) return@withLock cached.rows
			fetch()?.also { remember(anime, it) }
		}
	}

	private suspend fun loadDetails(animeId: String): JSONObject? {
		val response = statelessWebClient.httpGet(
			"$API_BASE/anime/get-anime-details?anime_id=${animeId.urlEncoded()}" +
				"&fetch_episodes=Yes&more_info=No",
			apiHeaders(),
		).parseJson()
		return response.optJSONObject("response")
	}

	private fun apiHeaders(): Headers = Headers.Builder()
		.add("Accept", "application/*+json")
		.add("Cache-Control", "no-cache, no-store")
		.add("Pragma", "no-cache")
		.add("Client-Id", CLIENT_ID)
		.add("Client-Secret", CLIENT_SECRET)
		.add("User-Agent", requestUserAgent())
		.build()

	private fun parseAnime(item: JSONObject): Manga? {
		val animeId = item.optString("anime_id").takeIf(String::isNotBlank) ?: return null
		val title = item.optString("anime_name").takeIf(::isValidTitle) ?: return null
		val tags = parseTags(item.optString("anime_genres"))
		return Manga(
			id = generateUid(animeId),
			title = title,
			altTitles = emptySet(),
			url = "$ANIME_PATH$animeId",
			publicUrl = "https://anslayer.com/",
			rating = parseRating(item.optString("anime_rating")),
			contentRating = ContentRating.SAFE,
			coverUrl = item.optString("anime_cover_image_url").takeIf(String::isNotBlank),
			tags = tags,
			state = parseState(item.optString("anime_status")),
			authors = emptySet(),
			source = source,
		)
	}

	private fun parseTags(value: String): Set<MangaTag> = value
		.split(',')
		.mapNotNullTo(LinkedHashSet()) { raw ->
			val title = raw.trim().takeIf(String::isNotEmpty) ?: return@mapNotNullTo null
			MangaTag(title = title, key = title, source = source)
		}

	internal fun parseEpisodes(animeId: String, episodes: JSONArray?): List<MangaChapter> {
		if (episodes == null) return emptyList()
		return buildList {
			for (index in 0 until episodes.length()) {
				val item = episodes.optJSONObject(index) ?: continue
				val episodeId = item.optString("episode_id").takeIf(String::isNotBlank) ?: continue
				val number = episodeNumber(item)
					?: (index + 1).toFloat()
				val title = item.optString("episode_name").trim().ifEmpty {
					"الحلقة ${formatNumber(number)}"
				}
				add(
					MangaChapter(
						id = generateUid("$animeId/$episodeId"),
						title = title,
						number = number,
						volume = 0,
						url = "$EPISODE_PATH$animeId/$episodeId",
						scanlator = "Anime Slayer",
						uploadDate = 0L,
						branch = null,
						source = source,
					),
				)
			}
		}.distinctBy(MangaChapter::id).distinctBy { it.number to it.title }.sortedBy(MangaChapter::number)
	}

	private suspend fun resolveServer(server: JSONObject, advertised: Set<String>): List<AnimeStream> {
		val serverName = sequenceOf("episode_server_name", "server_name", "name")
			.map { key -> server.optString(key) }
			.firstOrNull(String::isNotBlank)
			.orEmpty()
			.trim()
			.ifEmpty { "Server" }
		val serverUrl = serverLink(server) ?: return emptyList()
		var directResponse: String? = null
		val candidates = when {
			isDirectMediaUrl(serverUrl) || serverUrl.contains("/get_video?", ignoreCase = true) -> listOf(serverUrl)
			isOkRuUrl(serverUrl) || serverUrl.contains("mediafire.com/", true) ||
				serverUrl.contains("streamtape.", true) -> listOf(serverUrl)
			serverUrl.contains("a-reslayer.com", ignoreCase = true) -> {
				loadAlternativeLinks(serverUrl)
			}
			else -> buildList {
				addAll(extractPageLinks(serverUrl, "https://anslayer.com/") { directResponse = it })
				// A failing mirror must never suppress a playable response from the CDN.
				if (isEmpty()) {
					alternativeUrlFromCdn(serverUrl)?.takeUnless { mirrorKey(it) in advertised }
						?.let { addAll(loadAlternativeLinks(it)) }
				}
			}.distinct()
		}

		return resolveAvailable(candidates, 12_000) { candidate ->
			// One blocked provider must not discard all remaining servers.
			// MediaFire, in particular, can be unavailable on one network while
			// StreamTape from the same response is still playable.
			when {
				candidate == directResponse -> listOf(createStream(serverName, candidate, serverUrl))
				candidate.contains("mediafire.com", ignoreCase = true) -> {
					listOfNotNull(resolveMediaFire(candidate, serverName))
				}
				candidate.contains("streamtape.", ignoreCase = true) -> {
					listOfNotNull(resolveStreamTape(candidate, serverName))
				}
				isOkRuUrl(candidate) -> resolveOkRu(candidate, serverName)
				isDirectMediaUrl(candidate) ||
					candidate.contains("/get_video?", ignoreCase = true) -> {
					listOf(createStream(serverName, candidate, serverUrl))
				}
				else -> {
					extractPageLinks(candidate, serverUrl).map { direct ->
						createStream(serverName, direct, candidate)
					}
				}
			}
		}
	}

	private suspend fun loadAlternativeLinks(serverUrl: String): List<String> {
		var firstFailure: Throwable? = null
		var receivedResponse = false
		for (requestUrl in alternativeEndpointCandidates(serverUrl)) {
			val raw = runCatchingCancellable {
				statelessWebClient.httpGet(
					requestUrl,
					pageHeaders("https://anslayer.com/"),
				).parseRaw()
			}.onFailure { error ->
				// Alternate URL encodings cannot repair a broken connection to the same host.
				if (error is java.io.InterruptedIOException || error is java.net.SocketException ||
					error is java.net.UnknownHostException || error is javax.net.ssl.SSLException ||
					error is org.koitharu.kotatsu.parsers.exception.TooManyRequestExceptions ||
					error is org.jsoup.HttpStatusException && error.statusCode >= 500) {
					throw IOException("تعذر الاتصال بسيرفر أنمي سلاير البديل. حاول لاحقًا.", error)
				}
				if (firstFailure == null) firstFailure = error
			}
				.getOrNull() ?: continue
			receivedResponse = true
			val links = parseAlternativeLinks(raw)
			if (links.isNotEmpty()) return links
		}
		if (!receivedResponse) firstFailure?.let { throw it }
		return emptyList()
	}

	private suspend fun resolveMediaFire(url: String, serverName: String): AnimeStream? {
		val document = statelessWebClient.httpGet(url, pageHeaders("https://anslayer.com/")).parseHtml()
		val direct = extractMediaFireDirectUrl(document) ?: return null
		return createStream("$serverName • MediaFire", direct, url)
	}

	private suspend fun resolveStreamTape(url: String, serverName: String): AnimeStream? {
		if (url.contains("/get_video?", ignoreCase = true)) {
			return createStream("$serverName • StreamTape", url, "https://streamtape.com/")
		}
		val raw = statelessWebClient.httpGet(url, pageHeaders("https://anslayer.com/")).parseRaw()
		val direct = extractStreamTapeScriptUrl(raw, url)
			?: extractStreamTapeDirectUrl(Jsoup.parse(raw, url), url)
			?: findStreamTapeUrl(raw)
			?: findDirectMediaUrls(raw).firstOrNull()
			?: return null
		return createStream("$serverName • StreamTape", direct, url)
	}

	private suspend fun extractPageLinks(url: String, referer: String, onMedia: (String) -> Unit = {}): List<String> {
		val response = runCatchingCancellable {
			statelessWebClient.httpGet(url, pageHeaders(referer))
		}.getOrNull() ?: return emptyList()
		val raw = response.use {
			// A mirror can redirect straight to an MP4 or playlist. Never
			// read an entire video into a string while looking for embeds.
			val resolved = it.request.url.toString()
			if (it.isSuccessful && isPlayableResponse(it.body.contentType()?.toString())) {
				onMedia(resolved)
				return listOf(resolved)
			}
			if (!it.isSuccessful || it.body.contentLength() > 2_000_000) return emptyList()
			it.peekBody(2_000_000).string()
		}
		return buildList {
			addAll(findDirectMediaUrls(raw))
			findStreamTapeUrl(raw)?.let(::add)
		}.distinct()
	}

	private suspend fun resolveOkRu(url: String, serverName: String): List<AnimeStream> {
		val embedUrl = okRuEmbedUrl(url) ?: url
		val document = statelessWebClient.httpGet(
			embedUrl,
			pageHeaders("https://anslayer.com/"),
		).parseHtml()
		return extractOkRuVideos(document).map { (direct, quality) ->
			createStream("$serverName • OK.ru", direct, embedUrl, quality)
		}
	}

	private fun createStream(
		name: String,
		url: String,
		referer: String,
		qualityHint: String? = null,
	): AnimeStream {
		val quality = qualityHint ?: detectQuality(url)
		return AnimeStream(
			name = listOfNotNull("Anime Slayer", name, quality).joinToString(" • "),
			url = absoluteUrl(url, referer),
			headers = mapOf(
				"Referer" to referer,
				"User-Agent" to requestUserAgent(),
				"Cache-Control" to "no-cache",
				"Pragma" to "no-cache",
			),
			quality = quality,
		)
	}

	private fun pageHeaders(referer: String): Headers = Headers.Builder()
		.add("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
		.add("Accept-Language", "ar,en-US;q=0.8,en;q=0.7")
		.add("Cache-Control", "no-cache, no-store")
		.add("Pragma", "no-cache")
		.add("Referer", referer)
		.add("User-Agent", requestUserAgent())
		.build()

	/**
	 * Do not derive this from Android WebView. Debug and Play-installed applications
	 * have separate WebView/config state, and some Anime Slayer providers reject the
	 * WebView-flavoured identity while accepting a regular mobile browser. A stable
	 * source-specific default keeps API resolution and playback headers identical in
	 * both variants. Ignore any stale per-source value saved by an older build.
	 */
	private fun requestUserAgent(): String = UserAgents.FIREFOX_MOBILE

	private fun parseState(value: String): MangaState? = when {
		value.contains("finished", true) || value.contains("مكتمل") -> MangaState.FINISHED
		value.contains("not yet", true) || value.contains("upcoming", true) -> MangaState.UPCOMING
		value.contains("airing", true) || value.contains("مستمر") -> MangaState.ONGOING
		else -> null
	}

	private fun parseContentRating(value: String): ContentRating = when {
		value.contains("18") || value.contains("R+", true) -> ContentRating.ADULT
		else -> ContentRating.SAFE
	}

	private fun parseRating(value: String): Float {
		val rating = value.toFloatOrNull() ?: return RATING_UNKNOWN
		return (rating / 10f).coerceIn(0f, 1f)
	}

	private fun detectQuality(url: String): String? {
		QUALITY_NUMBER.find(url)?.groupValues?.getOrNull(1)?.let { return "${it}p" }
		val file = url.substringBefore('?').lowercase(Locale.ROOT)
		return when {
			file.endsWith("_h.mp4") || file.contains("_hd.") -> "HD"
			file.endsWith("_l.mp4") || file.contains("_sd.") -> "SD"
			else -> null
		}
	}

	private fun formatNumber(number: Float): String =
		if (number % 1f == 0f) number.toInt().toString() else number.toString()

	internal companion object {
		/** Return completed providers even if another provider stalls. Preserve source order. */
		internal fun episodeRows(details: JSONObject): JSONArray? =
			details.optJSONObject("episodes")?.optJSONArray("data") ?: details.optJSONArray("episodes")

		private fun serverLink(server: JSONObject): String? = sequenceOf("episode_url", "url", "file", "link")
			.map { server.optString(it).trim() }.firstOrNull { isWebUrl(it) }

		private fun mirrorKey(url: String): String =
			if (url.startsWith("https://a-reslayer.com/")) url.replace("\\", "%5C").replace("%5c", "%5C") else url

		internal fun uniqueServers(servers: JSONArray): List<JSONObject> =
			(0 until servers.length()).mapNotNull(servers::optJSONObject)
				.filter { serverLink(it) != null }.distinctBy { mirrorKey(serverLink(it).orEmpty()) }

		internal suspend fun <T> resolveAvailable(
			items: List<T>,
			timeoutMillis: Long,
			resolve: suspend (T) -> List<AnimeStream>,
		): List<AnimeStream> {
			if (items.isEmpty()) return emptyList()
			val completed = ConcurrentHashMap<Int, List<AnimeStream>>()
			val failure = AtomicReference<Throwable?>()
			val permits = Semaphore(3)
			val finished = withTimeoutOrNull(timeoutMillis) {
				coroutineScope {
					items.forEachIndexed { index, item ->
						launch {
							permits.withPermit {
								runCatchingCancellable { resolve(item) }
									.onSuccess { completed[index] = it }
									.onFailure { failure.compareAndSet(null, it) }
							}
						}
					}
				}
				true
			}
			val result = completed.toSortedMap().values.flatten().distinctBy(AnimeStream::url)
			if (result.isEmpty()) {
				failure.get()?.let { throw it }
				if (finished == null) throw IOException("تعذر الاتصال بسيرفرات أنمي سلاير. أعد المحاولة.")
			}
			return result
		}

		const val PAGE_SIZE = 30
		const val API_BASE = "https://anslayer.com/anime/public"
		const val CLIENT_ID = "android-app2"
		const val CLIENT_SECRET = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"
		const val ANIME_PATH = "/anime/"
		const val EPISODE_PATH = "/episode/"
		const val EPISODE_NUMBER_EPSILON = 0.001f
		private val NAMED_EPISODE_NUMBER = Regex("""(?:الحلقة|حلقه|episode)\s*[:#-]?\s*([\p{Nd}]+(?:[.,][\p{Nd}]+)?)""", RegexOption.IGNORE_CASE)

		internal fun isValidTitle(value: String): Boolean = value.isNotBlank() &&
			value.trim().lowercase(Locale.ROOT) !in setOf("access denied", "acess denied", "forbidden", "just a moment...")

		internal fun episodeNumber(item: JSONObject): Float? =
			NAMED_EPISODE_NUMBER.find(item.optString("episode_name"))?.groupValues?.getOrNull(1)
				?.map { if (it.isDigit()) Character.getNumericValue(it).digitToChar() else if (it == ',') '.' else it }
				?.joinToString("")?.toFloatOrNull() ?: item.optString("episode_number").toFloatOrNull()

		val QUALITY_NUMBER = Regex("""(?:^|[_\-.])(\d{3,4})p?(?:[_\-.]|$)""", RegexOption.IGNORE_CASE)
		val DIRECT_MEDIA_URL = Regex(
			"""(?:(?:https?:)?//)[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""",
			RegexOption.IGNORE_CASE,
		)
		val STREAM_TAPE_URL = Regex(
			"""(?:(?:https?:)?//)[^\s"'<>\\]*streamtape[^\s"'<>\\]*/get_video\?[^\s"'<>\\]+""",
			RegexOption.IGNORE_CASE,
		)
		val ROBOT_LINK = Regex(
			"""(?:robotlink|norobotlink)[^=]{0,100}=\s*["']([^"']+)["']""",
			setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
		)
		val STREAM_TAPE_ASSIGNMENT = Regex(
			"""document\.getElementById\(\s*(["'])(captchalink|ideoooolink|norobotlink)\1\s*\)""" +
				"""\.innerHTML\s*=\s*([^;]+);""",
			setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
		)
		val JS_STRING_TERM = Regex(
			"""(["'])(.*?)\1\s*\)?((?:\s*\.(?:substring|substr|slice)\(\s*-?\d+(?:\s*,\s*-?\d+)?\s*\))*)""",
			RegexOption.DOT_MATCHES_ALL,
		)
		val JS_STRING_TRANSFORM = Regex(
			"""\.(substring|substr|slice)\(\s*(-?\d+)(?:\s*,\s*(-?\d+))?\s*\)""",
			RegexOption.IGNORE_CASE,
		)
		val ABSOLUTE_URL = Regex(
			"""(?:(?:https?:)?//)[^\s"'<>\\]+""",
			RegexOption.IGNORE_CASE,
		)
		val OK_RU_VIDEO_ID = Regex(
			"""/(?:video|videoembed)/(\d+)""",
			RegexOption.IGNORE_CASE,
		)

		fun findEpisode(episodes: JSONArray, episodeId: String, episodeNumber: Float): JSONObject? {
			val availableEpisodes = (0 until episodes.length())
				.asSequence()
				.mapNotNull(episodes::optJSONObject)
				.toList()
			return availableEpisodes.firstOrNull { it.optString("episode_id") == episodeId }
				?: availableEpisodes.firstOrNull {
					val freshNumber = episodeNumber(it)
					freshNumber != null && abs(freshNumber - episodeNumber) <= EPISODE_NUMBER_EPSILON
				}
		}

		fun alternativeEndpointCandidates(serverUrl: String): List<String> = buildList {
			add(serverUrl.replace("\\", "%5C"))
			add(serverUrl.replace("\\", "/"))
			add(serverUrl)
		}.distinct()

		/**
		 * Anime Slayer's legacy CDN endpoint frequently returns 404 while the same
		 * episode remains available through the alternative-server endpoint. Both
		 * URLs carry the anime slug and episode number, so keep the working endpoint
		 * as a fallback instead of losing the whole server list.
		 */
		fun alternativeUrlFromCdn(serverUrl: String): String? {
			val uri = runCatching { URI(serverUrl.replace("|", "%7C")) }.getOrNull() ?: return null
			if (!uri.path.orEmpty().endsWith("/vq.php", ignoreCase = true)) return null
			val query = uri.rawQuery.orEmpty()
				.split('&')
				.mapNotNull { part ->
					val separator = part.indexOf('=')
					if (separator <= 0) return@mapNotNull null
					part.substring(0, separator) to URLDecoder.decode(
						part.substring(separator + 1),
						StandardCharsets.UTF_8.name(),
					)
				}
				.toMap()
			val anime = query["f"]?.trim()?.takeIf(String::isNotEmpty) ?: return null
			val episode = query["e"]
				?.substringBefore('|')
				?.trim()
				?.takeIf(String::isNotEmpty)
				?: return null
			return "https://a-reslayer.com/la/public/api/f?n=${"$anime\\$episode".urlEncoded()}"
		}

		fun parseAlternativeLinks(raw: String): List<String> {
			val decoded = Parser.unescapeEntities(raw, false)
				.replace("\\/", "/")
				.replace("\\u0026", "&", ignoreCase = true)
			val root = runCatching<Any> { JSONArray(decoded.trim()) }.getOrNull()
				?: runCatching<Any> { JSONObject(decoded.trim()) }.getOrNull()
			val fromJson = buildList {
				collectWebLinks(root, this)
			}
			if (fromJson.isNotEmpty()) return fromJson.distinct()
			return ABSOLUTE_URL.findAll(decoded)
				.map { it.value.trimEnd('\\', '"', '\'', ')', ']') }
				.filter(::isWebUrl)
				.distinct()
				.toList()
		}

		private fun isWebUrl(value: String): Boolean =
			value.startsWith("https://") || value.startsWith("http://") || value.startsWith("//")

		private fun collectWebLinks(value: Any?, output: MutableList<String>) {
			when (value) {
				is String -> value.trim().takeIf(::isWebUrl)?.let(output::add)
				is JSONArray -> for (index in 0 until value.length()) {
					collectWebLinks(value.opt(index), output)
				}
				is JSONObject -> value.keys().forEach { key ->
					collectWebLinks(value.opt(key), output)
				}
			}
		}

		fun extractMediaFireDirectUrl(document: Document): String? = document
			.select("#downloadButton[href], .download_link a[href], a[href]")
			.asSequence()
			.map { element -> element.attr("abs:href").ifBlank { element.attr("href") } }
			.firstOrNull(::isDirectMediaUrl)
			?: findDirectMediaUrls(document.html()).firstOrNull()

		fun isOkRuUrl(value: String): Boolean = (runCatching { URI(value).host }
			.getOrNull()
			?.let { host -> host.equals("ok.ru", true) || host.endsWith(".ok.ru", true) }) == true

		fun okRuEmbedUrl(value: String): String? {
			if (!isOkRuUrl(value)) return null
			val id = OK_RU_VIDEO_ID.find(value)?.groupValues?.getOrNull(1) ?: return null
			return "https://ok.ru/videoembed/$id"
		}

		fun extractOkRuVideos(document: Document): List<Pair<String, String?>> {
			val output = LinkedHashMap<String, String?>()
			for (element in document.select("[data-options]")) {
				val options = runCatching { JSONObject(element.attr("data-options")) }.getOrNull() ?: continue
				val metadata = sequenceOf(
					options.optJSONObject("flashvars")?.optString("metadata"),
					options.optString("metadata"),
				).firstOrNull { !it.isNullOrBlank() }
					?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
					?: continue
				collectOkRuVideos(metadata, output)
				metadata.optJSONObject("movie")?.let { movie -> collectOkRuVideos(movie, output) }
			}
			return output.map { (url, quality) -> url to quality }
		}

		private fun collectOkRuVideos(value: JSONObject, output: MutableMap<String, String?>) {
			sequenceOf("hlsManifestUrl", "hlsMasterPlaylistUrl", "manifestUrl")
				.map(value::optString)
				.filter(String::isNotBlank)
				.forEach { url -> output.putIfAbsent(url, null) }
			val videos = value.optJSONArray("videos") ?: return
			for (index in 0 until videos.length()) {
				val video = videos.optJSONObject(index) ?: continue
				val url = video.optString("url").takeIf(String::isNotBlank) ?: continue
				if (!url.startsWith("http://") && !url.startsWith("https://") && !url.startsWith("//")) continue
				if ("youtube.com/" in url || "youtu.be/" in url) continue
				output.putIfAbsent(url, okRuQuality(video.optString("name")))
			}
		}

		private fun okRuQuality(name: String): String? = when (name.lowercase(Locale.ROOT)) {
			"mobile" -> "144p"
			"lowest" -> "240p"
			"low" -> "360p"
			"sd" -> "480p"
			"hd" -> "720p"
			"full" -> "1080p"
			"quad" -> "1440p"
			"ultra" -> "2160p"
			else -> null
		}

		fun extractStreamTapeDirectUrl(document: Document, baseUrl: String): String? {
			val value = document.select("#ideoooolink, #norobotlink, #robotlink")
				.asSequence()
				.map { it.text().trim() }
				.firstOrNull { "/get_video?" in it }
				?: return null
			val absolute = when {
				value.startsWith("//") -> "https:$value"
				value.matches(Regex("""^/streamtape\.[^/]+/get_video\?.+""", RegexOption.IGNORE_CASE)) ->
					"https:/$value"
				value.startsWith("/get_video?") -> URI(baseUrl).resolve(value).toString()
				else -> absoluteUrl(value, baseUrl)
			}
			return ensureStreamTapeStreamingUrl(absolute)
		}

		/**
		 * StreamTape intentionally leaves invalid tokens in its hidden nodes.
		 * The working URL is assembled by a small script such as:
		 *
		 * `'//stre' + ('xxxxamtape.to/get_video?...').substring(4)`
		 *
		 * Reading #ideoooolink directly therefore yields a URL which returns a
		 * 500 response. Reproduce only the string concatenation/substring
		 * operations instead of executing arbitrary page JavaScript.
		 */
		fun extractStreamTapeScriptUrl(raw: String, baseUrl: String): String? {
			val decoded = Parser.unescapeEntities(raw, false)
				.replace("\\/", "/")
				.replace("\\u0026", "&", ignoreCase = true)
			val assignments = STREAM_TAPE_ASSIGNMENT.findAll(decoded).toList()
				.sortedBy { match ->
					when (match.groupValues[2].lowercase(Locale.ROOT)) {
						"captchalink" -> 0
						"ideoooolink" -> 1
						else -> 2
					}
				}
			for (assignment in assignments) {
				val expression = assignment.groupValues[3]
				val value = buildString {
					for (term in JS_STRING_TERM.findAll(expression)) {
						var part = term.groupValues[2]
							.replace("\\/", "/")
							.replace("\\u0026", "&", ignoreCase = true)
						part = applyJsStringTransforms(part, term.groupValues[3])
						append(part)
					}
				}
				if ("/get_video?" !in value) continue
				return ensureStreamTapeStreamingUrl(
					when {
						value.startsWith("//") -> "https:$value"
						value.matches(
							Regex(
								"""^/streamtape\.[^/]+/get_video\?.+""",
								RegexOption.IGNORE_CASE,
							),
						) -> "https:/$value"
						else -> absoluteUrl(value, baseUrl)
					},
				)
			}
			return null
		}

		private fun applyJsStringTransforms(value: String, calls: String): String {
			var result = value
			for (call in JS_STRING_TRANSFORM.findAll(calls)) {
				val operation = call.groupValues[1].lowercase(Locale.ROOT)
				val first = call.groupValues[2].toIntOrNull() ?: continue
				val second = call.groupValues[3].toIntOrNull()
				result = when (operation) {
					"substring" -> {
						val start = first.coerceIn(0, result.length)
						val end = (second ?: result.length).coerceIn(0, result.length)
						result.substring(minOf(start, end), maxOf(start, end))
					}
					"substr" -> {
						val start = (if (first < 0) result.length + first else first).coerceIn(0, result.length)
						val end = second?.coerceAtLeast(0)?.let { (start + it).coerceAtMost(result.length) }
							?: result.length
						result.substring(start, end)
					}
					"slice" -> {
						val start = (if (first < 0) result.length + first else first).coerceIn(0, result.length)
						val rawEnd = second ?: result.length
						val end = (if (rawEnd < 0) result.length + rawEnd else rawEnd).coerceIn(0, result.length)
						if (end < start) "" else result.substring(start, end)
					}
					else -> result
				}
			}
			return result
		}

		fun findDirectMediaUrls(raw: String): List<String> {
			val decoded = Parser.unescapeEntities(raw, false)
				.replace("\\/", "/")
				.replace("\\u0026", "&", ignoreCase = true)
			return DIRECT_MEDIA_URL.findAll(decoded)
				.map { absoluteUrl(it.value.trimEnd('\\', '"', '\'', ')', ']'), "") }
				.distinct()
				.toList()
		}

		fun findStreamTapeUrl(raw: String): String? {
			val decoded = Parser.unescapeEntities(raw, false)
				.replace("\\/", "/")
				.replace("\\u0026", "&", ignoreCase = true)
			extractStreamTapeScriptUrl(decoded, "https://streamtape.com/")
				?.let { return it }
			extractStreamTapeDirectUrl(Jsoup.parse(decoded, "https://streamtape.com/"), "https://streamtape.com/")
				?.let { return it }
			STREAM_TAPE_URL.find(decoded)?.value?.let {
				return ensureStreamTapeStreamingUrl(absoluteUrl(it, "https://streamtape.com/"))
			}
			val fragment = ROBOT_LINK.find(decoded)?.groupValues?.getOrNull(1) ?: return null
			return fragment.takeIf { "/get_video?" in it }?.let {
				ensureStreamTapeStreamingUrl(absoluteUrl(it, "https://streamtape.com/"))
			}
		}

		private fun ensureStreamTapeStreamingUrl(url: String): String {
			if (Regex("""(?:[?&])stream=""", RegexOption.IGNORE_CASE).containsMatchIn(url)) {
				return url
			}
			return "$url${if ('?' in url) '&' else '?'}stream=1"
		}

		fun isPlayableResponse(type: String?): Boolean {
			val mime = type?.substringBefore(';')?.trim()?.lowercase() ?: return false
			return mime.startsWith("video/") || mime == "application/x-mpegurl" || mime == "application/vnd.apple.mpegurl"
		}

		fun isDirectMediaUrl(value: String): Boolean {
			val path = value.substringBefore('?').lowercase(Locale.ROOT)
			return path.endsWith(".mp4") || path.endsWith(".m3u8")
		}

		fun absoluteUrl(value: String, baseUrl: String): String = runCatching {
			when {
				value.startsWith("//") -> "https:$value"
				value.startsWith("https://") || value.startsWith("http://") -> value
				baseUrl.isNotBlank() -> URI(baseUrl).resolve(value).toString()
				else -> value
			}
		}.getOrDefault(value)
	}
}

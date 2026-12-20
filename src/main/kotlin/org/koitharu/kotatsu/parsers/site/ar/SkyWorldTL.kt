package org.koitharu.kotatsu.parsers.site.ar

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseJsonArray
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("SKYWORLDTL", "سماء الروايات", "ar", ContentType.NOVEL)
internal class SkyWorldTL(loader: MangaLoaderContext) :
	PagedMangaParser(loader, MangaParserSource.SKYWORLDTL, pageSize = 100) {

	override val configKeyDomain = ConfigKey.Domain("www.skyworldtl.com")
	override val availableSortOrders: Set<SortOrder> = setOf(SortOrder.UPDATED)
	override val filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)
	override suspend fun getFilterOptions() = MangaListFilterOptions()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		if (page > 1) return emptyList()
		val library = get("https://$domain/series/api/library").parseJsonArray()
		return parseLibrary(library, filter.query.orEmpty().trim())
	}

	internal fun parseLibrary(library: JSONArray, query: String): List<Manga> = buildList {
		for (i in 0 until library.length()) {
			val book = library.optJSONObject(i) ?: continue
			val id = book.optInt("id").takeIf { it > 0 } ?: continue
			val title = book.optString("title").trim().takeIf(String::isNotEmpty) ?: continue
			val alt = setOf(book.optString("title_en"), book.optString("title_original"))
				.filter { it.isNotBlank() && it != title && it != "null" }.toSet()
			val slug = book.optString("slug")
			if (!title.contains(query, true) && !slug.contains(query, true) && alt.none { it.contains(query, true) }) continue
			val path = "/series/api/novel/$id"
			val genres = listOfNotNull(book.optJSONArray("genres"), book.optJSONArray("tags")).flatMap { list ->
				(0 until list.length()).map { list.optString(it).trim() }.filter(String::isNotEmpty)
			}
			add(Manga(
				id = generateUid(path), title = title, altTitles = alt, url = path,
				publicUrl = book.optString("url").ifBlank { "https://$domain/p/library.html" },
				rating = RATING_UNKNOWN, contentRating = null, coverUrl = book.optString("cover").takeIf(String::isNotBlank),
				description = book.optString("summary").takeIf(String::isNotBlank),
				tags = genres.mapTo(linkedSetOf()) { MangaTag(it, it, source) },
				state = when (book.optString("status")) {
					"مكتملة" -> MangaState.FINISHED
					"مستمرة" -> MangaState.ONGOING
					else -> null
				},
				authors = emptySet(), source = source,
			))
		}
	}.distinctBy { it.id }

	override suspend fun getDetails(manga: Manga): Manga {
		val id = manga.url.substringAfterLast('/').toInt()
		val rows = get("https://$domain/series/api/novel/$id").parseJsonArray()
		return manga.copy(chapters = parseChapters(rows).ifEmpty { error("لم تظهر روابط الفصول في صفحة الرواية") })
	}

	internal fun parseChapters(rows: JSONArray): List<MangaChapter> {
		val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
			timeZone = TimeZone.getTimeZone("UTC")
		}
		return buildList {
			for (i in 0 until rows.length()) {
				val row = rows.optJSONObject(i) ?: continue
				val path = chapterPath(row) ?: continue
				val number = row.optDouble("num", Double.NaN).toFloat().takeIf { it.isFinite() } ?: continue
				add(MangaChapter(
					id = generateUid(path), title = row.optString("title").takeIf(String::isNotBlank),
					number = number, volume = 0, url = path, scanlator = null,
					uploadDate = runCatching { format.parse(row.optString("date"))?.time }.getOrNull() ?: 0L,
					branch = null, source = source,
				))
			}
		}.distinctBy { it.id }.sortedBy { it.number }
	}

	private fun chapterPath(row: JSONObject): String? {
		for (key in listOf("url", "link", "bpath")) {
			val value = row.optString(key)
			val path = if (value.startsWith('/')) value else {
				val url = value.toHttpUrlOrNull() ?: continue
				if (url.host !in setOf(domain, "skyworldtl.com", "novelskyworld.com", "www.novelskyworld.com")) continue
				url.encodedPath
			}
			if (CHAPTER_PATH.matches(path)) return path
		}
		return null
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = emptyList()

	override suspend fun getChapterContent(chapter: MangaChapter): NovelChapterContent {
		require(CHAPTER_PATH.matches(chapter.url))
		return parseText(get("https://$domain${chapter.url}", reading = true).parseHtml())
	}

	internal fun parseText(doc: Document): NovelChapterContent {
		val body = doc.selectFirst("#nsw-text-body, .actual-text") ?: doc.selectFirst("#reading-content")
			?: error("تعذّر العثور على نص الفصل")
		body.select("script,style,iframe,noscript,nav,form,button,aside,.adsbygoogle,[hidden]").remove()
		// Both the new reader and legacy posts contain runs of bare text
		// separated by repeated line breaks, sometimes without a wrapping p.
		val containers = body.select("br").mapNotNull { it.parent() }.distinct().asReversed()
		for (container in containers) {
			val wrapper = if (container.tagName() == "p") container.tagName("div") else container
			val nodes = wrapper.childNodes().toList()
			wrapper.empty()
			var line = Element("p")
			fun endLine() {
				if (line.hasText() || line.selectFirst("img") != null) wrapper.appendChild(line)
				line = Element("p")
			}
			for (node in nodes) {
				when {
					node.nodeName() == "br" -> endLine()
					node is Element && node.isBlock -> {
						endLine()
						wrapper.appendChild(node)
					}
					else -> line.appendChild(node)
				}
			}
			endLine()
		}
		// Some books use divs for whole paragraphs and empty divs as spacing.
		// Only promote leaves when there is no mixed prose on their ancestors.
		val divisions = body.select("div").filter { it !== body }
		if (body.ownText().isBlank() && divisions.none { it.ownText().isNotBlank() && it.children().any(Element::isBlock) }) {
			divisions.filter { it.hasText() && it.children().none(Element::isBlock) }.forEach { it.tagName("p") }
		}
		require(body.text().isNotBlank()) { "نص الفصل فارغ" }
		return NovelChapterContent("<article dir=\"rtl\">${body.html()}</article>")
	}

	// Library, chapter lists and reading share the same per-site request limit.
	private suspend fun get(url: String, reading: Boolean = false): okhttp3.Response {
		if (reading) waitingReaders.incrementAndGet()
		try {
			while (true) {
				val waitMs = requestGate.withLock {
					val elapsed = (System.nanoTime() - lastRequest) / 1_000_000L
					when {
						!reading && waitingReaders.get() > 0 -> 120L
						lastRequest != 0L && elapsed in 0 until SPACING_MS -> SPACING_MS - elapsed
						else -> {
							lastRequest = System.nanoTime()
							0L
						}
					}
				}
				if (waitMs == 0L) break
				delay(waitMs)
			}
		} finally {
			if (reading) waitingReaders.decrementAndGet()
		}
		return webClient.httpGet(url)
	}

	private companion object {
		const val SPACING_MS = 3_200L
		val requestGate = Mutex()
		val waitingReaders = java.util.concurrent.atomic.AtomicInteger()
		var lastRequest = 0L
		val CHAPTER_PATH = Regex("""/(?:series/[\w%-]+/c[\w.-]+|\d{4}/\d{2}/[^/?#]+\.html)""")
	}
}

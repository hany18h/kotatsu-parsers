package org.koitharu.kotatsu.parsers.site.madara.en

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.io.IOException

@MangaSourceParser("COFFEEMANGA", "Coffee Manga", "en")
internal class CoffeeManga(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.COFFEEMANGA, pageSize = 20) {

	override val configKeyDomain = ConfigKey.Domain("coffeemanga.net")
	override val availableSortOrders = setOf(SortOrder.UPDATED)
	override val filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)
	override suspend fun getFilterOptions() = MangaListFilterOptions()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val path = if (page > 1) "page/$page/" else ""
		val query = filter.query.orEmpty().trim()
		val url = if (query.isEmpty()) "https://$domain/manga/$path"
		else "https://$domain/$path?s=${query.urlEncoded()}&post_type=wp-manga"
		return listing(webClient.httpGet(url).parseHtml())
	}

	internal fun listing(doc: Document): List<Manga> {
		val links = doc.select("a[href*=/manga/]").groupBy { it.absUrl("href").toHttpUrlOrNull() }
		return links.mapNotNull { (url, anchors) ->
			if (url == null || url.host != domain || !SERIES.matches(url.encodedPath)) return@mapNotNull null
			val image = anchors.firstNotNullOfOrNull { it.selectFirst("img") }
			val title = anchors.firstOrNull { it.closest("h2,h3,h4") != null }?.text()
				?: anchors.firstNotNullOfOrNull { it.selectFirst("h2,h3,h4")?.text() }
				?: image?.attr("alt")?.removePrefix("Cover of ")?.takeIf { it.isNotBlank() }
				?: anchors.firstNotNullOfOrNull { it.attr("title").takeIf(String::isNotBlank) }
				?: return@mapNotNull null
			val path = url.encodedPath
			Manga(
				id = generateUid(path), title = title.trim(), altTitles = emptySet(),
				url = path, publicUrl = url.toString(), rating = RATING_UNKNOWN, contentRating = null,
				coverUrl = image?.src(), tags = emptySet(), state = null, authors = emptySet(), source = source,
			)
		}.distinctBy(Manga::id)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.publicUrl).parseHtml()
		val chapters = doc.select("a[href*=/chapter-]").mapNotNull { link ->
			val url = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
			val path = url.encodedPath
			if (url.host != domain || !path.startsWith(manga.url.trimEnd('/') + "/chapter-")) return@mapNotNull null
			val number = CHAPTER.find(path)?.groupValues?.get(1)?.replace('-', '.')?.toFloatOrNull()
				?: return@mapNotNull null
			MangaChapter(
				id = generateUid(path), title = null, number = number, volume = 0,
				url = path, scanlator = null, uploadDate = 0L, branch = null, source = source,
			)
		}.distinctBy(MangaChapter::id).sortedBy(MangaChapter::number)
		if (chapters.isEmpty()) throw IOException("No public chapters found on Coffee Manga")
		return manga.copy(
			chapters = chapters, title = doc.selectFirst("h1")?.text()?.ifBlank { manga.title } ?: manga.title,
			description = doc.selectFirst("meta[name=description]")?.attr("content"),
			largeCoverUrl = doc.selectFirst("meta[property=og:image]")?.absUrl("content"),
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> =
		pages(webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml())

	internal fun pages(doc: Document): List<MangaPage> {
		val images = doc.select("img[alt^=Page ], .reading-content img, .page-break img, [data-page] img")
			.mapNotNull { it.src() }.filter { it.startsWith("https://") }.distinct()
		// The paged reader may render only the first page and publish the remaining
		// ordered image URLs in JSON. Preserve signed paths exactly as published.
		val embedded = doc.select("script, [data-pages]").map { node ->
			val raw = (node.data() + node.attr("data-pages")).replace("\\/", "/")
			IMAGE.findAll(raw).mapNotNull { match ->
				val url = match.value.toAbsoluteUrl(domain)
				url.takeIf { it.toHttpUrlOrNull()?.host == domain }
			}.distinct().toList()
		}.filter { images.isEmpty() || images.first() in it }.maxByOrNull { it.size }.orEmpty()
		val urls = if (embedded.size > images.size) embedded else images
		val expected = COUNT.find(doc.text())?.groupValues?.get(1)?.toIntOrNull()
		if (urls.isEmpty() || (expected != null && urls.size < expected)) {
			throw IOException("Incomplete Coffee Manga chapter. Open the source and retry.")
		}
		return urls.map { MangaPage(id = generateUid(it), url = it, preview = null, source = source) }
	}

	private companion object {
		val SERIES = Regex("""/manga/(?!page/)[^/]+/?""")
		val CHAPTER = Regex("""/chapter-([0-9]+(?:[.-][0-9]+)?)""")
		val COUNT = Regex("""\b1\s*/\s*(\d+)\b""")
		val IMAGE = Regex("""(?:https://coffeemanga\.net)?/img/[^"'\s<>\\]+""")
	}
}

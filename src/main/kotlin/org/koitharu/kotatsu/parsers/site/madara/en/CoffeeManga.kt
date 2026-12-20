package org.koitharu.kotatsu.parsers.site.madara.en

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.network.UserAgents
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.io.IOException

@MangaSourceParser("COFFEEMANGA", "Coffee Manga", "en")
internal class CoffeeManga(private val loader: MangaLoaderContext) :
	PagedMangaParser(loader, MangaParserSource.COFFEEMANGA, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("coffeemanga.net")
	override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_MOBILE)

	private suspend fun document(url: String): Document = webClient.httpGet(
		url, getRequestHeaders().newBuilder().set("Accept", "text/html").set("Accept-Language", "en").build(),
	).parseHtml()

	override val availableSortOrders = setOf(SortOrder.UPDATED)
	override val filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)
	override suspend fun getFilterOptions() = MangaListFilterOptions()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val path = if (page > 1) "page/$page/" else ""
		val query = filter.query.orEmpty().trim()
		val url = if (query.isEmpty()) "https://$domain/manga/$path"
		else "https://$domain/search?q=${query.urlEncoded()}&page=$page"
		return listing(document(url))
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
		val doc = document(manga.publicUrl)
		val data = props(doc)
		val chapters = if (data?.optJSONArray("chapters") != null) {
			val rows = mutableListOf<MangaChapter>()
			val seen = hashSetOf<String>()
			var page = data
			while (page != null) {
				rows += chapterRows(page, manga.url)
				val next = page.optJSONObject("chapters_pagination")?.optString("next") ?: break
				if (next.isBlank() || next == "null") break
				if (!next.startsWith(manga.url.trimEnd('/') + "/chapters/") || !seen.add(next)) {
					throw IOException("Invalid Coffee Manga page link")
				}
				page = props(document(next.toAbsoluteUrl(domain))) ?: throw IOException("Missing chapter list")
			}
			rows.distinctBy(MangaChapter::id).sortedBy(MangaChapter::number)
		} else doc.select("a[href*=/chapter-]").mapNotNull { link ->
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

	private fun props(doc: Document): JSONObject? =
		doc.selectFirst("script[data-page]")?.data()?.let { JSONObject(it).optJSONObject("props") }

	internal fun chapterRows(data: JSONObject, series: String): List<MangaChapter> {
		val rows = data.optJSONArray("chapters") ?: return emptyList()
		return buildList {
			for (i in 0 until rows.length()) {
				val row = rows.optJSONObject(i) ?: continue
				if (row.optBoolean("locked") || row.optString("access", "free") != "free") continue
				val path = row.optString("url")
				if (!path.startsWith(series.trimEnd('/') + "/chapter-")) continue
				val number = row.optString("number").toFloatOrNull() ?: continue
				add(MangaChapter(
					id = generateUid(path), title = row.optString("title").takeUnless { it.isBlank() || it == "null" },
					number = number, volume = 0, url = path, scanlator = null, uploadDate = 0L, branch = null, source = source,
				))
			}
		}
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val url = chapter.url.toAbsoluteUrl(domain)
		val doc = document(url)
		val data = props(doc) ?: return pages(doc)
		if (data.optJSONObject("chapter")?.optBoolean("locked") == true) throw IOException("Locked chapter")
		val total = data.optInt("total")
		val visible = data.optJSONArray("pages") ?: return pages(doc)
		if (total <= 0) throw IOException("No public pages")
		if (visible.length() == total) {
			return orderedPages(total, (0 until total).map { visible.getJSONObject(it).getString("src") })
		}

		// Public paged reader only renders one page initially. Use its normal Strip
		// control and collect page images actually rendered by the site, in order.
		val raw = loader.evaluateJs(url, """
			(function(){
				const root = document.querySelector('main.reader-pages');
				if (!root || document.readyState === 'loading') return null;
				const buttons = Array.from(document.querySelectorAll('button'));
				const strip = buttons.find(b => b.textContent.trim() === 'Strip');
				const collect = () => {
					const result = root.__readPages || (root.__readPages = {});
					for (const img of root.querySelectorAll('img[alt^="Page "]')) {
						const n = Number(img.alt.split(' ')[1]);
						const src = img.src;
						if (n >= 1 && n <= $total && src && src.startsWith('https://') && src.includes('/img/')) result[n] = src;
					}
					return result;
				};
				const rows = collect();
				if (Object.keys(rows).length === $total) {
					clearInterval(root.__readerScroll);
					const images = Array.from({length:$total}, (_,i) => rows[i+1]);
					if (root.__choseStrip) buttons.find(b => b.textContent.trim() === 'Pages')?.click();
					return images;
				}
				if (strip && !root.__readerScroll) {
					if (Object.keys(rows).length <= 1 && strip.getAttribute('aria-pressed') !== 'true') {
						root.__choseStrip = true;
						strip.click();
					}
					let steps = 0;
					root.__readerScroll = setInterval(() => {
						if (!root.isConnected || ++steps > 160 || Object.keys(collect()).length === $total) {
							clearInterval(root.__readerScroll);
						} else window.scrollBy(0, Math.max(800, window.innerHeight));
					}, 150);
				}
				return null;
			})()
		""".trimIndent(), mapOf("User-Agent" to config[userAgentKey], "Accept-Language" to "en"))
			?: throw IOException("Incomplete Coffee Manga chapter. Open the source and retry.")
		val images = JSONArray(raw)
		return orderedPages(total, (0 until images.length()).map(images::getString))
	}

	internal fun orderedPages(total: Int, urls: List<String>): List<MangaPage> {
		if (total <= 0 || urls.distinct().size != total || urls.size != total) throw IOException("Incomplete chapter")
		return urls.map {
			val url = it.toAbsoluteUrl(domain).toHttpUrlOrNull() ?: throw IOException("Invalid page URL")
			if (!url.isHttps || url.host != domain || !url.encodedPath.startsWith("/img/")) throw IOException("Invalid page image")
			MangaPage(id = generateUid(url.toString()), url = url.toString(), preview = null, source = source)
		}
	}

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

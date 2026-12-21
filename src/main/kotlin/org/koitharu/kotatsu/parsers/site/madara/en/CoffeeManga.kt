package org.koitharu.kotatsu.parsers.site.madara.en

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.koitharu.kotatsu.parsers.exception.TooManyRequestExceptions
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

	// The catalogue and chapters share a rate limit. A queue prevents each
	// simultaneous request from independently retrying on the same second.
	private suspend fun <T> request(load: suspend () -> T): T = gate.withLock {
		suspend fun attempt(): T {
			delay(((nextStart - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L))
			nextStart = System.nanoTime() + 450_000_000L
			return load()
		}
		try {
			attempt()
		} catch (e: TooManyRequestExceptions) {
			val wait = e.getRetryDelay().takeIf { it >= 0 } ?: throw e
			if (wait > 12_000) throw e
			nextStart = System.nanoTime() + (wait + 250L) * 1_000_000L
			attempt()
		}
	}

	private suspend fun document(url: String): Document = request {
		webClient.httpGet(
			url, getRequestHeaders().newBuilder().set("Accept", "text/html").set("Accept-Language", "en").build(),
		).parseHtml()
	}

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
		val index = data?.optJSONObject("chapters_pagination")
		val fullList = if (index != null && index.optInt("last") > 1) {
			// The chapter picker advertises a compact, complete catalogue.
			val endpoint = manga.publicUrl.trimEnd('/') + "/chapters.json"
			val catalogue = try {
				request {
					webClient.httpGet(endpoint, getRequestHeaders().newBuilder()
						.set("Accept", "application/json").set("Referer", manga.publicUrl).build()).parseJson()
				}
			} catch (_: org.koitharu.kotatsu.parsers.exception.NotFoundException) {
				null
			} catch (_: org.json.JSONException) {
				null
			}
			catalogue?.let { pickerRows(it, manga.url, index.optInt("total")) }
		} else null
		val chapters = fullList ?: if (data?.optJSONArray("chapters") != null) {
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

	internal fun pickerRows(data: JSONObject, series: String, total: Int): List<MangaChapter>? {
		val items = data.optJSONArray("items") ?: return null
		if (items.length() != total || total <= 0) return null
		val rows = JSONArray()
		val seen = hashSetOf<String>()
		for (i in 0 until items.length()) {
			val item = items.optJSONObject(i) ?: return null
			val slug = item.optString("slug")
			val number = CHAPTER.matchEntire("/$slug")?.groupValues?.get(1)?.replace('-', '.') ?: return null
			if (!seen.add(slug) || !item.has("locked") || !item.has("access")) return null
			if (item.optBoolean("locked", true) || item.optString("access") != "free") continue
			rows.put(JSONObject().put("url", series.trimEnd('/') + "/$slug/").put("number", number))
		}
		return chapterRows(JSONObject().put("chapters", rows), series).sortedBy(MangaChapter::number)
	}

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
		// Navigate once. Fetching this same page through HTTP before loading it
		// in the site's reader consumed a second request for every chapter.
		val raw = request {
			withTimeoutOrNull(18_000L) {
				loader.evaluateJs(url, READER, mapOf(
					"User-Agent" to config[userAgentKey], "Accept-Language" to "en",
					"Referer" to url.substringBeforeLast("/chapter-") + "/",
				))
			}
		} ?: throw IOException("تعذر تحميل صور الفصل في الوقت المحدد. افتح الفصل في المتصفح للتحقق من توفره.")
		val result = JSONObject(raw)
		when (result.optString("error")) {
			"locked" -> throw IOException("هذا الفصل مقفل لدى المصدر")
			"limited" -> throw IOException("طلبات كثيرة لدى Coffee Manga. حاول لاحقًا.")
			"blocked" -> throw IOException("رفض الموقع الطلب. حاول لاحقًا.")
			"verify" -> loader.requestBrowserAction(this, url)
		}
		val images = result.getJSONArray("images")
		return orderedPages(result.getInt("total"), (0 until images.length()).map(images::getString))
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
		val gate = Mutex()
		var nextStart = System.nanoTime()
		val READER = """
			(function() {
				if (document.readyState === 'loading' || !document.body) return null;
				if (document.querySelector('#cf-error-details') || /attention required|access denied/i.test(document.title)) return {error:'blocked'};
				if (/too many requests|^429/.test(document.title.toLowerCase())) return {error:'limited'};
				if (document.querySelector('#challenge-form') || /just a moment|^لحظة/i.test(document.title)) return {error:'verify'};
				const data = document.querySelector('script[data-page]');
				if (!data) return null;
				const props = JSON.parse(data.textContent).props;
				if (!props || !props.chapter) return null;
				if (props.chapter.locked || (props.chapter.access && props.chapter.access !== 'free')) return {error:'locked'};
				const total = Number(props.total);
				if (!Number.isInteger(total) || total < 1 || total > 10000) return null;
				const state = window.__coffeePages || (window.__coffeePages = {urls:{}, tries:0});
				const button = name => Array.from(document.querySelectorAll('button')).find(b => {
					const label = b.textContent.trim();
					return label === name || label === (name === 'Strip' ? 'reader.mode_vertical' : 'reader.mode_paged');
				});
				const add = (n, src) => {
					if (!src || n < 1 || n > total || /^(data:|blob:)/i.test(src)) return;
					const url = new URL(src, location.href);
					if (url.origin === location.origin && url.pathname.startsWith('/img/')) state.urls[n] = url.href;
				};
				if (props.pages && props.pages.length === total) props.pages.forEach((p,i) => add(i+1,p.src));
				const collect = () => {
					const root = document.querySelector('main.reader-pages, main[aria-label="Chapter pages"]');
					if (!root) return;
					let next;
					const images = Array.from(root.querySelectorAll('img'));
					for (const [index, img] of images.entries()) {
						const m = (img.alt || '').match(/^Page\s+(\d+)/i);
						// After hydration a locale bundle can replace the alt text with
						// reader.page_alt. Only use DOM order for a complete strip.
						const i = m ? Number(m[1]) : images.length === total ? index + 1 : 0;
						if (!i) continue;
						for (const src of [img.getAttribute('data-src'), img.getAttribute('src'), img.currentSrc]) {
							add(i,src);
							if (state.urls[i]) break;
						}
						if (!state.urls[i] && !next) next = img;
					}
					if (Object.keys(state.urls).length === total) {
						clearInterval(state.tick);
						return;
					}
					const strip = button('Strip');
					if (strip && strip.getAttribute('aria-pressed') === 'false') {
						// An early click on server-rendered markup before hydration is a no-op.
						if (state.tries++ % 5 === 0 && state.tries < 18) { strip.click(); state.changed = true; }
					} else if (next) {
						next.scrollIntoView({block:'center'});
					} else {
						window.scrollBy(0, Math.max(600, innerHeight * 0.85));
					}
				};
				collect();
				if (Object.keys(state.urls).length === total) {
					if (state.changed && button('Pages')) button('Pages').click();
					return {total:total, images:Array.from({length:total}, (_,i) => state.urls[i+1])};
				}
				if (!state.tick) state.tick = setInterval(collect, 135);
				return null;
			})()
		""".trimIndent()
		val SERIES = Regex("""/manga/(?!page/)[^/]+/?""")
		val CHAPTER = Regex("""/chapter-([0-9]+(?:[.-][0-9]+)?)""")
		val COUNT = Regex("""\b1\s*/\s*(\d+)\b""")
		val IMAGE = Regex("""(?:https://coffeemanga\.net)?/img/[^"'\s<>\\]+""")
	}
}

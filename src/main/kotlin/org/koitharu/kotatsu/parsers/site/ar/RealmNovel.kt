package org.koitharu.kotatsu.parsers.site.ar

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.network.UserAgents
import org.koitharu.kotatsu.parsers.util.*
import java.io.IOException

@MangaSourceParser("REALMNOVEL", "عالم الروايات بالعربي (Realm Novel)", "ar", ContentType.NOVEL)
internal class RealmNovel(loader: MangaLoaderContext) :
	PagedMangaParser(loader, MangaParserSource.REALMNOVEL, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("realmnovel.com")
	override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_MOBILE)
	override val availableSortOrders = setOf(SortOrder.UPDATED)
	override val filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)
	override suspend fun getFilterOptions() = MangaListFilterOptions()

	private suspend fun document(path: String): Document {
		val headers = getRequestHeaders().newBuilder()
			.set("Accept", "text/html")
			.set("Accept-Language", "ar,en;q=0.8")
			.build()
		return webClient.httpGet("https://$domain$path", headers).parseHtml()
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val params = buildList {
			filter.query?.trim()?.takeIf(String::isNotEmpty)?.let { add("q=${it.urlEncoded()}") }
			if (page > 1) add("page=$page")
		}
		return listing(document(if (params.isEmpty()) "/" else "/?" + params.joinToString("&")))
	}

	internal fun listing(doc: Document): List<Manga> = doc.select("a.g3card[href]").mapNotNull { card ->
		val path = card.attr("href").trim().trimEnd('/')
		if (!BOOK.matches(path)) return@mapNotNull null
		val title = card.selectFirst(".g3title")?.text()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
		val original = card.selectFirst(".g3sub")?.text()?.takeUnless { it.isBlank() || it == title }
		Manga(
			id = generateUid(path), title = title, altTitles = setOfNotNull(original),
			url = path, publicUrl = "https://$domain$path", rating = RATING_UNKNOWN, contentRating = null,
			coverUrl = card.selectFirst("img")?.absUrl("src")?.takeIf(String::isNotBlank),
			state = when (card.selectFirst(".g3status")?.text()) {
				"مستمرة" -> MangaState.ONGOING
				"مكتملة" -> MangaState.FINISHED
				else -> null
			},
			tags = emptySet(), authors = emptySet(), source = source,
		)
	}.distinctBy(Manga::id)

	override suspend fun getDetails(manga: Manga): Manga {
		require(BOOK.matches(manga.url))
		return details(manga, document(manga.url))
	}

	internal fun details(manga: Manga, doc: Document): Manga {
		val header = doc.selectFirst("article.novel-head") ?: throw IOException("تعذر قراءة بيانات الرواية")
		// The website advertises a total and shows a limited window of public
		// chapter links. Never infer missing URLs from that total or the latest link.
		val prefix = "${manga.url}/chapter/"
		val chapters = doc.select(".chapters a.chapter-row[href]").mapNotNull { link ->
			if (link.hasClass("is-locked") || link.text().contains("🔒") || link.attr("rel") == "nofollow") {
				return@mapNotNull null
			}
			val path = link.attr("href").trim().trimEnd('/')
			if (!path.startsWith(prefix)) return@mapNotNull null
			val label = path.removePrefix(prefix)
			if (!NUMBER.matches(label)) return@mapNotNull null
			val number = label.toFloatOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null
			val title = link.selectFirst("span")?.text()?.substringAfter('—', "")?.trim()
				?.takeUnless { it.isBlank() || it == "الفصل $label" }
			MangaChapter(
				id = generateUid(path), number = number, title = title, volume = 0, url = path,
				scanlator = null, uploadDate = 0, branch = null, source = source,
			)
		}.distinctBy(MangaChapter::id).sortedBy(MangaChapter::number)
		val total = header.select(".badge").firstOrNull { it.text().contains("فصل") }?.text()
		val description = Element("div").apply {
			appendElement("p").text(buildString {
				if (total != null) append("العدد المعلن: $total. ")
				append("المتاح للقراءة على الموقع: ${chapters.size}.")
			})
			header.selectFirst(".desc")?.text()?.let { appendElement("p").text(it) }
		}
		return manga.copy(
			chapters = chapters,
			description = description.html(),
			largeCoverUrl = header.selectFirst("img.cover")?.absUrl("src")?.takeIf(String::isNotBlank),
			tags = header.select("a.tag").mapNotNullTo(linkedSetOf()) {
				val tag = it.text().trim().ifEmpty { return@mapNotNullTo null }
				MangaTag(tag, tag, source)
			},
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = emptyList()

	override suspend fun getChapterContent(chapter: MangaChapter): NovelChapterContent {
		require(!chapter.isLocked && CHAPTER.matches(chapter.url))
		return text(document(chapter.url))
	}

	internal fun text(doc: Document): NovelChapterContent {
		val body = doc.selectFirst(".chapter-content") ?: throw IOException("هذا الفصل غير متاح للقراءة على الموقع")
		body.select("script, style, noscript, iframe, nav, aside, button, form, [hidden], .adsbygoogle").remove()
		if (!body.hasText()) throw IOException("نص الفصل فارغ")
		return NovelChapterContent("<article dir=\"rtl\">${body.html()}</article>")
	}

	private companion object {
		val BOOK = Regex("/novel/[a-zA-Z0-9_-]+")
		val NUMBER = Regex("""[0-9]+(?:\.[0-9]+)?""")
		val CHAPTER = Regex("${BOOK.pattern}/chapter/${NUMBER.pattern}")
	}
}

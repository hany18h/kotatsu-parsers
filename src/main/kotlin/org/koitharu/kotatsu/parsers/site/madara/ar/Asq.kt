package org.koitharu.kotatsu.parsers.site.madara.ar

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser
import org.koitharu.kotatsu.parsers.model.*
import org.jsoup.HttpStatusException
import kotlinx.coroutines.delay
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.exception.ContentUnavailableException
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl

@MangaSourceParser("ASQORG", "3Asq", "ar")
internal class Asq(context: MangaLoaderContext) :
	MadaraParser(context, MangaParserSource.ASQORG, "3asq.online") {
	override val configKeyDomain = ConfigKey.Domain("3asq.online", "3asq.org")

	// The site's madara_load_more endpoint now returns an empty body. Its regular
	// archive/search pages still contain the complete manga cards.
	override val withoutAjax = true
	override val datePattern = "d MMMM، yyyy"
	// Both inline and AJAX chapter lists are paginated by the current site.
	override val selectTestAsync = "body"

	override suspend fun getChapters(manga: Manga, doc: Document): List<MangaChapter> {
		val url = manga.url.toAbsoluteUrl(domain).substringBefore('?').trimEnd('/') + "/ajax/chapters/"
		suspend fun page(number: Int) = webClient.httpPost("$url?t=$number", emptyMap<String, String>()).parseHtml()
		val first = if (doc.select(".listing-chapters_wrap $selectChapter").isEmpty()) page(1) else doc
		val last = first.select(".listing-chapters_wrap .pagination a[data-page]")
			.mapNotNull { it.attr("data-page").toIntOrNull() }.maxOrNull() ?: 1
		if (last !in 1..1000) throw ContentUnavailableException("Invalid 3Asq chapter pagination")
		val combined = Document.createShell("https://$domain/")
		val seen = HashSet<String>()
		val signatures = HashSet<List<String>>()
		for (number in 1..last) {
			val part = if (number == 1) first else page(number)
			val rows = part.select(selectChapter)
			val links = rows.map { it.selectFirst("a[href]")?.attr("href").orEmpty() }
			if (rows.isEmpty() || links.any(String::isBlank) || !signatures.add(links)) {
				throw ContentUnavailableException("لم يكتمل تحميل جميع فصول مانغا العاشق. أعد المحاولة.")
			}
			for ((index, row) in rows.withIndex()) {
				if (seen.add(links[index])) combined.body().appendChild(row.clone())
			}
		}
		return super.getChapters(manga, combined)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> =
		retryUnavailable { super.getListPage(page, order, filter) }
	override suspend fun getDetails(manga: Manga): Manga = retryUnavailable { super.getDetails(manga) }
	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = retryUnavailable { super.getPages(chapter) }
	override suspend fun getFilterOptions(): MangaListFilterOptions = retryUnavailable { super.getFilterOptions() }

	internal suspend fun <T> retryUnavailable(load: suspend () -> T): T = try {
		load()
	} catch (error: HttpStatusException) {
		// A short server outage is recoverable. Real protection/authentication
		// errors and cancellation must still reach the application's resolver.
		if (error.statusCode != 503) throw error
		delay(600)
		load()
	}
}

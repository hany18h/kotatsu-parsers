package org.koitharu.kotatsu.parsers.site.ar

import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class MarkazRiwayatTest {
	@Test fun migratesSavedNovelWithoutChangingItsLibraryIdentity() {
		val parser=MarkazRiwayat(org.koitharu.kotatsu.parsers.MangaLoaderContextMock)
		val novels=parser.parseNovelList(Jsoup.parse("""<article class="wor-library-card"><h2 class="wor-library-card__title"><a href="/novel/example/">رواية</a></h2></article>""", "https://galaxynovels.com"))
		val fresh=novels.single()
		assertEquals(org.koitharu.kotatsu.parsers.model.MangaParserSource.MARKAZ_RIWAYAT, fresh.source)
		val saved=fresh.copy(id=42,url="/api-novel/123",publicUrl="https://markazriwayat.com/novel/example/")
		val upgraded=parser.upgradeSavedNovel(saved)
		assertEquals(42L,upgraded.id)
		assertEquals(saved.source,upgraded.source)
		assertEquals("/novel/example/",upgraded.url)
		assertEquals("https://galaxynovels.com/novel/example/",upgraded.publicUrl)
	}

	@Test
	fun removesHiddenAntiCopyTextAndPromotesImages() {
		val document = Jsoup.parse(
			"""
			<div class="reading-content">
			  <p>نص صحيح</p>
			  <span class="theam-chobf" aria-hidden="true">محتوى مسروق</span>
			  <p>=====================</p>
			  <img src="data:image/gif;base64,AA" data-src="https://markazriwayat.com/image.jpg">
			</div>
			""".trimIndent(),
			"https://markazriwayat.com/chapter/",
		)
		val content = document.selectFirst(".reading-content")!!

		MarkazRiwayat.sanitizeChapterContent(content)

		assertTrue(content.text().contains("نص صحيح"))
		assertFalse(content.text().contains("محتوى مسروق"))
		assertFalse(content.text().contains("===="))
		assertEquals("https://markazriwayat.com/image.jpg", content.selectFirst("img")?.attr("src"))
	}

	@Test
	fun convertsSummaryMarkdownBold() {
		assertEquals(
			"<p><strong>الوصف</strong></p>",
			MarkazRiwayat.normalizeMarkdownBold("<p>**الوصف**</p>"),
		)
	}
}

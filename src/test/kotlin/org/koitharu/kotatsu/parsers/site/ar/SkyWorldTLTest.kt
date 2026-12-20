package org.koitharu.kotatsu.parsers.site.ar

import org.json.JSONArray
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock

internal class SkyWorldTLTest {
	private val parser = SkyWorldTL(MangaLoaderContextMock)

	@Test fun libraryFiltersAlternateNamesAndDuplicates() {
		val book = """{"id":1,"title":"Story","title_en":"مثال","genres":["فانتازيا"],"tags":["فانتازيا"]}"""
		val library = JSONArray("[$book,$book,{}]")
		val item = parser.parseLibrary(library, "مثال").single()
		assertEquals("Story", item.title)
		assertEquals("فانتازيا", item.tags.single().title)
		assertTrue(parser.parseLibrary(library, "missing").isEmpty())
	}

	@Test fun chaptersAreSortedWithLegacyLinksAndWithoutExternalSites() {
		val rows = parser.parseChapters(JSONArray("""[
			{"num":2,"url":"https://www.skyworldtl.com/series/example/c2"},
			{"num":1,"link":"https://www.novelskyworld.com/2026/09/1.html?m=1"},
			{"num":8,"url":"https://bad.example/2026/09/1.html"}
		]"""))
		assertEquals(listOf(1f, 2f), rows.map { it.number })
		assertEquals("/2026/09/1.html", rows.first().url)
	}

	@Test fun onlyChapterText() {
		val chapter = parser.parseText(Jsoup.parse("""<div id="reading-content">التالي
			<div id="nsw-text-body"><script>ads()</script><p>نص</p></div></div>"""))
		assertEquals("نص", Jsoup.parse(chapter.html).text())
		assertThrows(IllegalStateException::class.java) { parser.parseText(Jsoup.parse("<h1>Access denied</h1>")) }
	}

	@Test fun splitsReaderLinesWithoutEmptyBlocksOrLosingFormatting() {
		val text = parser.parseText(Jsoup.parse("""
			<div class="actual-text"><p>أول<br><br><br><b>ثان</b><br>آخر</p></div>
		"""))
		val body = Jsoup.parse(text.html)
		assertEquals(listOf("أول", "ثان", "آخر"), body.select("p").eachText())
		assertEquals("ثان", body.select("p b").text())
	}

	@Test fun handlesBareTextAlongsideExistingParagraphs() {
		val text = parser.parseText(Jsoup.parse("""
			<div id="nsw-text-body">أول<br><br><br>ثان<p>ثالث</p>رابع<br>آخر</div>
		"""))
		assertEquals(listOf("أول", "ثان", "ثالث", "رابع", "آخر"), Jsoup.parse(text.html).select("p").eachText())
	}

	@Test fun nestedDivParagraphsAndSpacerRows() {
		val text = parser.parseText(Jsoup.parse("""
			<div id="nsw-text-body"><div><div>بداية</div><div><br></div><div><b>نهاية</b></div></div></div>
		"""))
		assertEquals(listOf("بداية", "نهاية"), Jsoup.parse(text.html).select("p").eachText())
	}
}

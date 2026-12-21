package org.koitharu.kotatsu.parsers.site.madara.en

import java.io.IOException
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock

class CoffeeMangaTest {
	private val parser = CoffeeManga(MangaLoaderContextMock)

	@Test fun mergesCoverAndTitleWithoutChapterLinks() {
		val doc = Jsoup.parse("""
			<a href="/manga/a/"><img src="/cover.jpg"></a>
			<h2><a href="/manga/a/">Work A</a></h2>
			<a href="/manga/a/chapter-2/">Chapter 2</a>
		""", "https://coffeemanga.net/manga/")
		assertEquals("Work A", parser.listing(doc).single().title)
	}

	@Test fun preservesOrderAndRejectsSinglePagePreviewOfLongerChapter() {
		val doc = Jsoup.parse("""<h1>Chapter 9</h1> 1 / 2 <img alt="Page 1" src="/img/a">""", "https://coffeemanga.net/")
		assertThrows(IOException::class.java) { parser.pages(doc) }
		doc.body().append("""<script>window.pages=["/img/a","/img/b"];</script>""")
		assertEquals(listOf("a", "b"), parser.pages(doc).map { it.url.substringAfterLast('/') })
	}

	@Test fun ignoresPaidAndUnrelatedChapterRows() {
		val rows = org.json.JSONObject("""{"chapters":[
			{"url":"/manga/a/chapter-1/","number":"1","access":"free","locked":false},
			{"url":"/manga/a/chapter-2/","number":"2","locked":true},
			{"url":"/manga/b/chapter-1/","number":"1","access":"free","locked":false}
		]}""")
		assertEquals(1f, parser.chapterRows(rows, "/manga/a/").single().number)
	}

	@Test fun rejectsIncompleteDuplicatesAndExternalImages() {
		assertThrows(IOException::class.java) { parser.orderedPages(2, listOf("/img/a", "/img/a")) }
		assertThrows(IOException::class.java) { parser.orderedPages(1, listOf("https://example.org/img/a")) }
		assertEquals(2, parser.orderedPages(2, listOf("/img/a", "/img/b")).size)
	}

	@Test fun pickerPreservesAccessAndDecimalChaptersAndRejectsTruncatedLists() {
		val data = org.json.JSONObject("""{"items":[
			{"slug":"chapter-3","access":"vip","locked":true},
			{"slug":"chapter-2","access":"free","locked":false},
			{"slug":"chapter-0-1","access":"free","locked":false}
		]}""")
		assertEquals(null, parser.pickerRows(data, "/manga/a/", 4))
		val rows = requireNotNull(parser.pickerRows(data, "/manga/a/", 3))
		assertEquals(listOf(0.1f, 2f), rows.map { it.number })
		assertEquals("/manga/a/chapter-0-1/", rows.first().url)
		data.getJSONArray("items").getJSONObject(0).put("slug", "../chapter-1")
		assertEquals(null, parser.pickerRows(data, "/manga/a/", 3))
	}
}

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
}

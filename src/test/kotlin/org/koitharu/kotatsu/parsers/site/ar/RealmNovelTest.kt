package org.koitharu.kotatsu.parsers.site.ar

import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock
import java.io.IOException

internal class RealmNovelTest {
	private val parser = RealmNovel(MangaLoaderContextMock)
	private val manga = parser.listing(Jsoup.parse("""
		<a href="/novel/test" class="g3card">
			<img src="/img/cover.jpg"><div class="g3title">عنوان</div><div class="g3sub">Title</div>
		</a>
	""", "https://realmnovel.com/")).single()

	@Test fun readsArabicAndEnglishSearchResults() {
		assertEquals("عنوان", manga.title)
		assertEquals(setOf("Title"), manga.altTitles)
		assertEquals("https://realmnovel.com/img/cover.jpg", manga.coverUrl)
		assertTrue(parser.listing(Jsoup.parse("<main></main>")).isEmpty())
	}

	@Test fun noPhantomChaptersFromTotalsOrLockedRows() {
		val doc = Jsoup.parse("""
			<article class="novel-head"><span class="badge">998 فصل</span><p class="desc">وصف</p></article>
			<div class="chapters">
				<a class="chapter-row is-locked" href="/novel/test/chapter/998">الفصل الأخير</a>
				<a class="chapter-row" href="/novel/test/chapter/997">🔒</a>
				<a class="chapter-row" href="/novel/test/chapter/2.5"><span>الفصل 2.5 — بين فصلين</span></a>
				<a class="chapter-row" href="/novel/other/chapter/3">آخر</a>
				<a class="chapter-row" href="/novel/test/chapter/1">اقرأ</a>
				<a class="chapter-row" href="/novel/test/chapter/1">اقرأ</a>
			</div>
		""")
		val book = parser.details(manga, doc)
		assertEquals(listOf(1f, 2.5f), book.chapters!!.map { it.number })
		assertTrue(book.description!!.contains("998 فصل"))
		assertTrue(book.description!!.contains("الموقع: 2"))
	}

	@Test fun keepsEveryPublishedChapterBeyondThePreviewWindow() {
		val links = (1..83).joinToString("") {
			"""<a class="chapter-row" href="/novel/test/chapter/$it">الفصل $it</a>"""
		}
		val book = parser.details(manga, Jsoup.parse("""
			<article class="novel-head"></article><div class="chapters">$links</div>
		"""))
		assertEquals((1..83).map(Int::toFloat), book.chapters!!.map { it.number })
	}

	@Test fun readsOnlyPublicProse() {
		val html = parser.text(Jsoup.parse("""
			<h1>صفحة</h1><div class="chapter-content"><p>أولاً</p><aside>إعلان</aside>
			<p>ثانياً</p><script>nothing()</script></div>
		""")).html
		assertEquals(listOf("أولاً", "ثانياً"), Jsoup.parse(html).select("p").eachText())
		assertThrows(IOException::class.java) { parser.text(Jsoup.parse("<h1>حمّل التطبيق</h1>")) }
	}
}

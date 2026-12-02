package org.koitharu.kotatsu.parsers.site.madara.ar

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.exception.ContentUnavailableException
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody

internal class AsqTest {
	private val parser = Asq(MangaLoaderContextMock)
	@Test fun readsEveryAdvertisedChapterPageInGlobalOrder() = runBlocking {
		val pages = mutableListOf<Int>()
		val parser = Asq(chapterContext(pages))
		val chapters = requireNotNull(parser.getDetails(seed()).chapters)
		assertEquals(listOf(1, 2, 3), pages)
		assertEquals(121, chapters.size)
		assertTrue(chapters.first().url.contains("/1/"))
		assertTrue(chapters.last().url.contains("/121/"))
		assertEquals(121, chapters.map { it.id }.toSet().size)
	}

	@Test fun repeatedServerPageCannotBecomeASuccessfulPartialList() {
		val parser = Asq(chapterContext(mutableListOf(), repeatFirst = true))
		assertThrows(ContentUnavailableException::class.java) { runBlocking { parser.getDetails(seed()) } }
	}

	@Test fun missingLaterPageCannotSilentlyKeepOnly50Chapters() {
		val parser = Asq(chapterContext(mutableListOf(), emptyLater = true))
		assertThrows(ContentUnavailableException::class.java) { runBlocking { parser.getDetails(seed()) } }
	}

	private fun seed() = Manga(id = 1, title = "Fixture", altTitles = emptySet(), url = "/manga/fixture/",
		publicUrl = "https://3asq.online/manga/fixture/", rating = RATING_UNKNOWN, contentRating = null,
		coverUrl = null, tags = emptySet(), state = null, authors = emptySet(), source = MangaParserSource.ASQORG)

	private fun chapterContext(requested: MutableList<Int>, repeatFirst: Boolean = false, emptyLater: Boolean = false) = object : MangaLoaderContext() {
		override val cookieJar = CookieJar.NO_COOKIES
		override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
			val request = chain.request()
			val html = if (request.method == "GET") "<h1>Fixture</h1><div id='manga-chapters-holder' data-id='1'></div>" else {
				val number = requireNotNull(request.url.queryParameter("t")).toInt()
				requested += number
				val page = if (repeatFirst) 1 else number
				val high = 121 - (page - 1) * 50
				val low = maxOf(1, high - 49)
				val rows = if (emptyLater && number > 1) "" else (high downTo low).joinToString("") {
					"<li class='wp-manga-chapter'><a href='https://3asq.online/manga/fixture/$it/'>$it</a></li>"
				}
				"<div class='listing-chapters_wrap'><ul>$rows</ul><div class='pagination'><a data-page='2'>2</a><a data-page='3'>3</a></div></div>"
			}
			Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
				.body(html.toResponseBody()).build()
		}.build()
		override fun getConfig(source: MangaSource) = MangaLoaderContextMock.getConfig(source)
		override fun getDefaultUserAgent() = MangaLoaderContextMock.getDefaultUserAgent()
		override suspend fun evaluateJs(script: String): String? = error("Unexpected browser")
		override suspend fun evaluateJs(baseUrl: String, script: String): String? = error("Unexpected browser")
		override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = error("Unused")
		override fun createBitmap(width: Int, height: Int): Bitmap = error("Unused")
	}
	@Test fun retriesTemporary503Once() = runTest {
		var attempts = 0
		assertEquals("ready", parser.retryUnavailable {
			if (++attempts == 1) throw HttpStatusException("Unavailable", 503, "https://3asq.online/")
			"ready"
		})
		assertEquals(2, attempts)
	}
	@Test fun persistent503StopsAfterOneRetry() = runTest {
		var attempts = 0
		try {
			parser.retryUnavailable { attempts++; throw HttpStatusException("Unavailable", 503, "https://3asq.online/") }
			fail<Unit>("Expected failure")
		} catch (error: HttpStatusException) { assertEquals(503, error.statusCode) }
		assertEquals(2, attempts)
	}
	@Test fun doesNotRetryProtectionErrorsOrCancellation() = runTest {
		for (error in listOf(HttpStatusException("Blocked", 403, "https://3asq.online/"), CancellationException("Leave"))) {
			var attempts = 0
			try { parser.retryUnavailable { attempts++; throw error }; fail<Unit>("Expected failure") }
			catch (actual: Exception) { assertSame(error, actual) }
			assertEquals(1, attempts)
		}
	}
}

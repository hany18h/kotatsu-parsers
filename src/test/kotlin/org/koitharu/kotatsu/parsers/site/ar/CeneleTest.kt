package org.koitharu.kotatsu.parsers.site.ar

import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class CeneleTest {
	@Test fun librarySettingsReadOneObjectIncludingNestedFieldsAndLiteralBraces() {
		val settings = Cenele.librarySettings("""
			var nhvLibrary = {"text":"a } b","nested":{"count":2},"nonce":"test"}; initLibrary();
		""")
		assertEquals("test", settings?.getString("nonce"))
		assertEquals(2, settings?.getJSONObject("nested")?.getInt("count"))
		assertNull(Cenele.librarySettings("var nhvLibrary = {"))
		assertNull(Cenele.librarySettings("var nhvLibrary = null;"))
		assertNull(Cenele.librarySettings("var othernhvLibrary = {};"))
	}

	@Test fun offersVerificationInsteadOfAnEmptySourceAndRetriesNativeHtmlAfterwards()=kotlinx.coroutines.runBlocking {
		val fixture=object:org.koitharu.kotatsu.parsers.MangaLoaderContext() {
			var verified=false
			var browserUrl:String?=null
			override val cookieJar=org.koitharu.kotatsu.parsers.MangaLoaderContextMock.cookieJar
			override val httpClient=okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
				val html=if(verified) """<article class="nhv-library-card"><h3><a href="/cont/novel/">رواية</a></h3></article>""" else "<title>Just a moment...</title>"
				okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
					.body(html.toResponseBody()).build()
			}.build()
			@Deprecated("Provide a base url")
			override suspend fun evaluateJs(script:String):String?=error("Base URL required")
			override suspend fun evaluateJs(baseUrl:String,script:String):String?=org.json.JSONObject.quote("<title>Just a moment...</title>")
			override fun requestBrowserAction(parser:org.koitharu.kotatsu.parsers.MangaParser,url:String):Nothing {
				browserUrl=url;throw VerificationRequested()
			}
			override fun getConfig(source:org.koitharu.kotatsu.parsers.model.MangaSource)=org.koitharu.kotatsu.parsers.MangaLoaderContextMock.getConfig(source)
			override fun getDefaultUserAgent()=org.koitharu.kotatsu.parsers.network.UserAgents.CHROME_MOBILE
			override fun redrawImageResponse(response:okhttp3.Response,redraw:(org.koitharu.kotatsu.parsers.bitmap.Bitmap)->org.koitharu.kotatsu.parsers.bitmap.Bitmap)=error("Unused")
			override fun createBitmap(width:Int,height:Int):org.koitharu.kotatsu.parsers.bitmap.Bitmap=error("Unused")
		}
		val parser=Cenele(fixture)
		try {
			parser.getListPage(1,org.koitharu.kotatsu.parsers.model.SortOrder.UPDATED,org.koitharu.kotatsu.parsers.model.MangaListFilter())
			org.junit.jupiter.api.Assertions.fail<Unit>("Challenge must request verification")
		} catch(_:VerificationRequested) { }
		assertTrue(fixture.browserUrl?.startsWith("https://cenele.com/cont/")==true)
		fixture.verified=true
		assertEquals(1,parser.getListPage(1,org.koitharu.kotatsu.parsers.model.SortOrder.UPDATED,org.koitharu.kotatsu.parsers.model.MangaListFilter()).size)
	}
	private class VerificationRequested:RuntimeException()
	@Test fun usesTheDesktopProfileAcceptedByThePublicCatalogue() {
		val parser = Cenele(org.koitharu.kotatsu.parsers.MangaLoaderContextMock)
		val userAgent = parser.getRequestHeaders()["User-Agent"].orEmpty()
		assertTrue(userAgent.contains("Windows NT 10.0"))
		assertFalse(userAgent.contains("Mobile"))
	}

	@Test fun neverAcceptsAChallengeAsAnEmptyCatalogue() {
		assertTrue(Cenele.isBlockedDocument(Jsoup.parse("<title>Just a moment...</title>")))
		assertFalse(Cenele.isReadyDocument(Jsoup.parse("<main>Loading</main>"), "article.nhv-library-card"))
		assertTrue(Cenele.isReadyDocument(Jsoup.parse("<div class='nhv-library-empty'>No results</div>"), "article.nhv-library-card"))
	}

	@Test
	fun readsPublicChapterListParametersFromTheNovelPage() {
		val document = Jsoup.parse(
			"""
			<div data-manga-id="7715"></div>
			<script>window.nhvChapters = {"postId":"7715","chaptersNonce":"01a510b36c"};</script>
			""".trimIndent(),
		)

		assertEquals("7715" to "01a510b36c", Cenele.chapterListRequest(document))
		assertNull(Cenele.chapterListRequest(Jsoup.parse("<div data-manga-id='7715'></div>")))
	}

	@Test
	fun readsOnlyChapterLinksPublishedInPublicHtml() {
		val document = Jsoup.parse(
			"""
			<ul class="nhv-novel-chapters-list nhv-novel-recent__list">
			  <li class="wp-manga-chapter" data-chapter-id="22"><a href="/cont/novel/chapter-22/">الفصل 22</a></li>
			  <li class="wp-manga-chapter" data-chapter-id="21"><a href="/cont/novel/chapter-21/">الفصل 21</a></li>
			</ul>
			<div id="novel-chapters"><div class="nhv-chapter-drawer__list"></div></div>
			""".trimIndent(),
		)

		assertEquals(2, Cenele.selectPublicChapterElements(document).size)
	}

	@Test
	fun decodesPublicPageHtmlReturnedByWebView() {
		val encoded = "\"\\u003Chtml\\u003E\\u003Cbody\\u003Echapter\\u003C/body\\u003E\\u003C/html\\u003E\""

		assertEquals("<html><body>chapter</body></html>", Cenele.decodeWebViewString(encoded))
	}

	@Test
	fun recognizesServerBlockPage() {
		val blocked = Jsoup.parse("<title>Blocked</title><p>تم حظرك من قبل الخادم</p>")
		val content = Jsoup.parse("<title>Novel</title><p>نص الفصل الحقيقي</p>")

		assertTrue(Cenele.isBlockedDocument(blocked))
		assertFalse(Cenele.isBlockedDocument(content))
	}

	@Test
	fun waitsForRealContentAfterBrowserChallenge() {
		val challenge = Jsoup.parse("<title>Checking your browser</title><main>Please wait</main>")
		val blocked = Jsoup.parse("<h1>Sorry, you have been blocked</h1><article class='nhv-library-card'></article>")
		val library = Jsoup.parse("<article class='nhv-library-card'><h3>رواية</h3></article>")
		val selector = "article.nhv-library-card"

		assertFalse(Cenele.isReadyDocument(challenge, selector))
		assertFalse(Cenele.isReadyDocument(blocked, selector))
		assertTrue(Cenele.isReadyDocument(library, selector))
	}

	@Test
	fun acceptsArticleAsChapterContentContainer() {
		val document = Jsoup.parse(
			"""<article class="text-left"><p>chapter body</p></article>""",
		)

		val content = document.selectFirst(".text-left")

		assertTrue(content != null)
		assertTrue(content?.tagName() == "article")
	}

	@Test
	fun detectsRandomizedAsideBeforeSiteAddsTextLeftClass() {
		val document = Jsoup.parse(
			"""
			<div id="chapter-53320" class="reading-content current" data-block-chapter-id="53320">
			  <div class="chapter-warning"><p>support form</p></div>
			  <aside class="t4644676f">
			    <input type="hidden" id="chapter-url-53320" value="https://cenele.com/cont/example/3/">
			    <style>.reading-content .bait{display:none!important;}</style>
			    <p>real chapter body</p>
			  </aside>
			  <script>document.currentScript.previousElementSibling.classList.add('text-left')</script>
			</div>
			""".trimIndent(),
		)

		val withLocator = Cenele.findDirectChapterContent(
			document,
			CeneleChapterLocator("67184", "53320"),
		)
		val legacyUrl = Cenele.findDirectChapterContent(document, null)

		assertTrue(withLocator?.tagName() == "aside")
		assertTrue(withLocator?.text()?.contains("real chapter body") == true)
		assertTrue(legacyUrl === withLocator)
	}

	@Test
	fun detectsRandomizedSectionFromCurrentSiteMarkup() {
		val document = Jsoup.parse(
			"""
			<div id="chapter-53320" class="reading-content current" data-block-chapter-id="53320">
			  <div class="chapter-warning"><p>support form</p></div>
			  <section class="tab635be0">
			    <input type="hidden" id="chapter-url-53320" value="https://cenele.com/cont/example/3/">
			    <style>.reading-content .bait{display:none!important;}</style>
			    <p>real current chapter body</p>
			  </section>
			</div>
			""".trimIndent(),
		)

		val content = Cenele.findDirectChapterContent(
			document,
			CeneleChapterLocator("67184", "53320"),
		)

		assertTrue(content?.tagName() == "section")
		assertTrue(content?.text()?.contains("real current chapter body") == true)
	}

	@Test
	fun prefersExactRandomizedChapterWrapperOverPromoArticle() {
		val document = Jsoup.parse(
			"""
			<div id="chapter-87692" class="reading-content current" data-block-chapter-id="87692">
			  <article class="reader-promo"><p>دعم الموقع</p></article>
			  <section class="tab635be0">
			    <input type="hidden" id="chapter-url-87692" value="https://cenele.com/cont/example/1822/">
			    <p>النص الحقيقي للفصل 1822</p>
			  </section>
			</div>
			""".trimIndent(),
		)

		val content = Cenele.findDirectChapterContent(
			document,
			CeneleChapterLocator("20368", "87692"),
		)

		assertEquals("section", content?.tagName())
		assertTrue(content?.text()?.contains("النص الحقيقي") == true)
	}

	@Test
	fun keepsRealTextWhenHiddenBaitIsInsideTheSameParagraph() {
		val document = Jsoup.parse(
			"""
			<div class="text-left">
			  <p><strong>هذا نص الفصل الحقيقي</strong>
			    <span aria-hidden="true" role="presentation">
			      هذا نص تمويهي من موقع فضاء الروايات فقط، تطبيق سارق cenele.com
			    </span>
			  </p>
			  <template data-nhv-rb="1"></template>
			  <p>هذا تنبيه من موقع فضاء الروايات، تطبيق سارق cenele.com</p>
			  <p><strong>فقرة حقيقية ثانية</strong></p>
			</div>
			""".trimIndent(),
		)
		val content = document.selectFirst(".text-left")!!

		Cenele.sanitizeChapterContent(content)

		assertTrue(content.text().contains("هذا نص الفصل الحقيقي"))
		assertTrue(content.text().contains("فقرة حقيقية ثانية"))
		assertFalse(content.text().contains("نص تمويهي"))
		assertFalse(content.text().contains("هذا تنبيه"))
	}

	@Test
	fun keepsRealParagraphAfterBaitMarker() {
		val document = Jsoup.parse(
			"""
			<div class="text-left">
			  <template data-nhv-rb="1"></template>
			  <p>هذا هو النص الحقيقي للفصل</p>
			  <p aria-hidden="true">هذا نص​ ت⁣موي​ه⁣ي من موقع فضاء الروايات، المصدر مسروق cenele.com</p>
			</div>
			""".trimIndent(),
		)
		val content = document.selectFirst(".text-left")!!

		Cenele.sanitizeChapterContent(content)

		assertTrue(content.text().contains("النص الحقيقي"))
		assertFalse(content.text().contains("تمويهي"))
		assertFalse(content.html().contains("template"))
	}

	@Test
	fun detectsAntiCopyTextContainingZeroWidthMarks() {
		assertTrue(
			Cenele.isAntiCopyText(
				"هذا نص\u200B ت\u2063موي\u200Bهي من موقع فضاء الروايات، تطبيق سارق cenele.com",
			),
		)
		assertFalse(Cenele.isAntiCopyText("هذا نص حقيقي من الفصل"))
	}

	@Test
	fun keepsCompleteLiveStyleChapterBody() {
		val document = Jsoup.parse(
			"""
			<div class="reading-content current">
			  <h3 class="chapter-name">الفصل 90</h3>
			  <div class="text-left">
			    <style id="nhv-reader-bait-style">template + p { position:absolute }</style>
			    <p>لورد الغوامض المجلد الأول</p>
			    <p>كانت غرفة النوم أكبر من غرفة المعيشة.
			      <span aria-hidden="true" role="presentation">
			        ه⁣ذا ن​ص ت​موي⁣ه​ي من موقع⁣ فض​اء ا​لرو​اي⁣ات⁣ فقط، تطبيق سارق cenele.com
			      </span>
			    </p>
			    <template data-nhv-rb="1"></template>
			    <p>هذا تنبيه من موقع فضاء الروايات، تطبيق سارق cenele.com</p>
			    <p>تطلع كلاين حوله ببطء للبحث عن آثار أخرى.</p>
			  </div>
			</div>
			""".trimIndent(),
		)
		val content = document.selectFirst(".text-left")!!

		Cenele.sanitizeChapterContent(content)

		assertTrue(content.select("p").size >= 3)
		assertTrue(content.text().contains("كانت غرفة النوم أكبر"))
		assertTrue(content.text().contains("تطلع كلاين حوله"))
		assertFalse(content.text().contains("هذا تنبيه"))
		assertFalse(content.text().contains("نص تمويهي"))
	}

	@Test
	fun removesRandomAntiCopyClassDeclaredHiddenByInlineCss() {
		val document = Jsoup.parse(
			"""
			<article class="random-body">
			  <style>.reading-content .r04dfb668cee13df{display:none!important;}</style>
			  <p>الفقرة الحقيقية الأولى</p>
			  <div class="r04dfb668cee13df"><p>نص طُعم متغير</p></div>
			  <p>الفقرة الحقيقية الثانية</p>
			</article>
			""".trimIndent(),
		)
		val content = document.selectFirst("article")!!

		Cenele.sanitizeChapterContent(content)

		assertTrue(content.text().contains("الفقرة الحقيقية الأولى"))
		assertTrue(content.text().contains("الفقرة الحقيقية الثانية"))
		assertFalse(content.text().contains("نص طُعم متغير"))
	}

	@Test
	fun removesCurrentSitePromosAndInvisibleWatermarksWithoutLosingStory() {
		val document = Jsoup.parse(
			"""
			<novel-chapter>
			  <input type="hidden" id="chapter-url-123" value="/cont/example/chapter-1/">
			  <div class="nhv-reader-promo" data-nhv-reader-promo="start">حمّل تطبيق فضاء الروايات</div>
			  <style>.reading-content .refd54feb3810b13{position:absolute!important;width:1px!important;height:1px!important;overflow:hidden!important}</style>
			  <section class="refd54feb3810b13" inert data-nosnippet="true">بقي الأثر واضحًا على السطح. هـٰـذَا اﻟـتـطـبـيـق يـسـرـق 40e209874d</section>
			  <p>أصبحت أنا وكيريكو أصدقاء مراسلة في الخريف.</p>
			  <div class="refd54feb3810b13">إعلان مخفي آخر</div>
			  <p>كان آخر يوم لي في المدرسة.</p>
			  <p><img src="https://cenele.com/story-image.jpg"></p>
			  <div class="nhv-reader-promo" data-nhv-reader-promo="end">تطبيق فضاء الروايات الرسمي</div>
			</novel-chapter>
			""".trimIndent(),
		)
		val content = document.selectFirst("novel-chapter")!!

		Cenele.sanitizeChapterContent(content)

		assertTrue(content.text().contains("أصبحت أنا وكيريكو"))
		assertTrue(content.text().contains("كان آخر يوم"))
		assertEquals(1, content.select("img").size)
		assertFalse(content.text().contains("يسرق"))
		assertFalse(content.text().contains("إعلان مخفي"))
		assertFalse(content.text().contains("تطبيق فضاء الروايات"))
	}

	@Test fun legacyPermalinkWithOnePublicChapterAndMovedMarker() {
		val doc = Jsoup.parse("""
			<div class="reading-content current" id="chapter-99">
				<aside><input id="chapter-url-99"></aside>
				<section><p>أول فقرة</p><p>آخر فقرة</p></section>
			</div>
		""")
		assertEquals("أول فقرة آخر فقرة", Cenele.findDirectChapterContent(doc, null)?.text())
	}

	@Test fun denialIsNotAnInteractiveChallenge() {
		val denied = Jsoup.parse("<title>Attention Required! | Cloudflare</title><h1>Sorry, you have been blocked</h1>")
		assertTrue(Cenele.isHardBlock(denied))
		assertFalse(Cenele.isReadyDocument(denied, "h1"))
		val challenge = Jsoup.parse("<title>لحظة…</title><form id='challenge-form'></form>")
		assertFalse(Cenele.isHardBlock(challenge))
		assertTrue(Cenele.isBlockedDocument(challenge))
		assertFalse(Cenele.isBlockedDocument(Jsoup.parse("<article>نص الفصل متاح</article>")))
	}

	@Test fun publicLibrarySearchUsesTheSameIdsAndRejectsOtherDestinations() {
		val parser = Cenele(org.koitharu.kotatsu.parsers.MangaLoaderContextMock)
		val rows = org.json.JSONArray("""[
			{"url":"https://cenele.com/cont/authors-pov/","title":"منظور المؤلف","thumb":"/c.jpg"},
			{"url":"/cont/authors-pov/","title":"duplicate"},
			{"url":"https://example.com/cont/fake/","title":"foreign"},
			{"url":"/cont/authors-pov/chapter-13/","title":"chapter"}
		]""")
		val book = parser.searchItems(rows).single()
		assertEquals("/cont/authors-pov/", book.url)
		assertEquals("منظور المؤلف", book.title)
		assertEquals("https://cenele.com/c.jpg", book.coverUrl)
	}
}

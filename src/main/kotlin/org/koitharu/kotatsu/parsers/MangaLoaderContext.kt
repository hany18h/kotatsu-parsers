package org.koitharu.kotatsu.parsers

import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.util.LinkResolver
import java.util.*

public abstract class MangaLoaderContext {

	public abstract val httpClient: OkHttpClient

	public abstract val cookieJar: CookieJar

	public fun newParserInstance(source: MangaParserSource): MangaParser = source.newParser(this)

	public fun newLinkResolver(link: HttpUrl): LinkResolver = LinkResolver(this, link)

	public fun newLinkResolver(link: String): LinkResolver = newLinkResolver(link.toHttpUrl())

	public open fun encodeBase64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

	public open fun decodeBase64(data: String): ByteArray = Base64.getDecoder().decode(data)

	public open fun getPreferredLocales(): List<Locale> = listOf(Locale.getDefault())

	/**
	 * Execute JavaScript code and return result
	 * @param script JavaScript source code
	 * @return execution result as string, may be null
	 */
	@Deprecated("Provide a base url")
	public abstract suspend fun evaluateJs(script: String): String?

	/**
	 * Execute JavaScript code and return result
	 * @param script JavaScript source code
	 * @param baseUrl url of page script will be executed in context of
	 * @return execution result as string, may be null
	 */
	public abstract suspend fun evaluateJs(baseUrl: String, script: String): String?

	/**
	 * Execute JavaScript with the same request headers as the source's HTTP
	 * requests. Older hosts may ignore the headers and use their default browser.
	 */
	public open suspend fun evaluateJs(
		baseUrl: String,
		script: String,
		headers: Map<String, String>,
	): String? = evaluateJs(baseUrl, script)

	/** Execute self-contained client code in an empty same-origin document, without fetching the reader. */
	public open suspend fun evaluateJsInEmptyDocument(
		baseUrl: String,
		script: String,
		headers: Map<String, String>,
	): String? = evaluateJs(baseUrl, script, headers)

	/** Run a site's verification script in a visible, cancellable browser surface. */
	public open suspend fun evaluateJsWithUserInteraction(
		parser: MangaParser,
		baseUrl: String,
		script: String,
		headers: Map<String, String>,
	): String? = requestBrowserAction(parser, baseUrl)

	/** Execute [documentStartScript] before the page's own JavaScript, then poll [script] for a result. */
	public open suspend fun evaluateJsAtDocumentStart(
		baseUrl: String,
		script: String,
		documentStartScript: String,
		headers: Map<String, String>,
	): String? = evaluateJs(baseUrl, script, headers)

	/**
	 * Open [url] in browser for some external action (e.g. captcha solving or non cookie-based authorization)
	 */
	public open fun requestBrowserAction(parser: MangaParser, url: String): Nothing {
		throw UnsupportedOperationException("Browser is not available")
	}

	public abstract fun getConfig(source: MangaSource): MangaSourceConfig

	public abstract fun getDefaultUserAgent(): String

	/**
	 * Helper function to be used in an interceptor
	 * to descramble images
	 * @param response Image response
	 * @param redraw lambda function to implement descrambling logic
	 */
	public abstract fun redrawImageResponse(
		response: Response,
		redraw: (image: Bitmap) -> Bitmap,
	): Response

	/**
	 * create a new empty Bitmap with given dimensions
	 */
	public abstract fun createBitmap(
		width: Int,
		height: Int,
	): Bitmap
}

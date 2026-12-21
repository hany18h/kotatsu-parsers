package org.koitharu.kotatsu.parsers.site.ar

import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ContentUnavailableException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.network.OkHttpWebClient
import org.koitharu.kotatsu.parsers.util.*
import java.net.SocketTimeoutException
import java.io.IOException
import java.text.SimpleDateFormat
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.*
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@MangaSourceParser("MANGATEK", "MangaTek", "ar", ContentType.MANGA)
internal class MangaTek(private val loaderContext: MangaLoaderContext) :
    PagedMangaParser(loaderContext, MangaParserSource.MANGATEK, pageSize = 24) {

    override val configKeyDomain = ConfigKey.Domain("mangatek.com")
    // Match the actual host WebView rather than freezing an old Chrome identity.
    override val userAgentKey = ConfigKey.UserAgent(loaderContext.getDefaultUserAgent().ifBlank { USER_AGENT })

    // A read timeout alone is reset by each received chunk. Bound the whole
    // request (including response-body parsing), without changing other sources.
    private val boundedWebClient = OkHttpWebClient(
        loaderContext.httpClient.newBuilder().callTimeout(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS).build(), source,
    )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
        keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
    }

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
        )

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.ALPHABETICAL,
    )

    override suspend fun getFilterOptions() = MangaListFilterOptions()

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim().orEmpty()
        val url = buildString {
            append("https://")
            append(domain)
            append("/manga-list")
            
            when {
                query.isNotEmpty() -> {
                    append("?search=")
                    append(query.urlEncoded())
                }
                else -> {
                    append("?sort=")
                    append(
                        when (order) {
                            SortOrder.POPULARITY -> "views"
                            SortOrder.ALPHABETICAL -> "title&sortOrder=ASC"
                            else -> "latest"
                        }
                    )
                }
            }
            
            if (page > 1) {
                append("&page=")
                append(page)
            }
        }

        val doc = loadDocument(url, if (query.isEmpty()) "a.manga-card" else "main h1")
        
        // إزالة العناصر المزعجة
        cleanDocument(doc)
        
        return doc.select("div.grid a.manga-card").mapNotNull { card ->
            val link = card.attr("href")
            if (link.isEmpty()) return@mapNotNull null
            
            val slug = link.removePrefix("/manga/")
            
            val title = card.selectFirst("h3")?.text()?.trim()
            if (title.isNullOrEmpty()) return@mapNotNull null
            
            val ratingElement = card.selectFirst("span:has(i.fa-star) > span:not(:has(i))")
            val rating = ratingElement?.text()?.toFloatOrNull()?.div(10) ?: RATING_UNKNOWN
            
            Manga(
                id = generateUid(slug),
                url = slug,
                publicUrl = "https://$domain$link",
                title = title,
                coverUrl = card.selectFirst("img")?.src(),
                altTitles = emptySet(),
                rating = rating,
                tags = emptySet(),
                authors = emptySet(),
                state = null,
                source = source,
                contentRating = ContentRating.SAFE,
            )
        }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val url = "https://$domain/manga/${manga.url}"
        val doc = loadDocument(url, "astro-island[component-url*='MangaChaptersLoader'], a[href^='/reader/']")
        
        // إزالة العناصر المزعجة
        cleanDocument(doc)
        
        val title = doc.selectFirst("h1")?.text() ?: manga.title
        
        // تحسين استخراج الوصف مع تنظيفه من الرسائل غير المرغوب فيها
        val description = extractCleanDescription(doc)
        
        val statusText = doc.selectFirst("span.border")?.text()
        val state = when {
            statusText?.contains("مستمر") == true -> MangaState.ONGOING
            statusText?.contains("مكتمل") == true -> MangaState.FINISHED
            statusText?.contains("متوقف") == true -> MangaState.PAUSED
            else -> null
        }
        
        val tags = doc.select("div.flex.gap-2 span.text-gray-300").mapNotNullToSet { tag ->
            val tagName = tag.text().trim()
            if (tagName.isEmpty()) return@mapNotNullToSet null
            MangaTag(
                key = tagName,
                title = tagName,
                source = source
            )
        }
        
        val ratingText = doc.selectFirst("span:has(i.fa-star)")?.text()
        val rating = ratingText?.replace(Regex("[^0-9.]"), "")?.toFloatOrNull()?.div(10) ?: manga.rating
        
        val chapters = parseChapters(manga.url, doc)
        
        return manga.copy(
            title = title,
            description = description,
            state = state,
            tags = tags,
            rating = rating,
            chapters = chapters,
        )
    }

    /**
     * تنظيف الوثيقة من العناصر المزعجة
     */
    private fun cleanDocument(doc: org.jsoup.nodes.Document) {
        // إزالة إشعارات مانع الإعلانات
        doc.select("[class*='adblock'], [id*='adblock'], [class*='ad-block'], [id*='ad-block']").remove()
        
        // إزالة الإشعارات والتنبيهات
        doc.select(".alert, .notice, .warning, .notification").remove()
        
        // إزالة overlays و modals
        doc.select(".overlay, .modal, .popup, [class*='overlay'], [id*='overlay']").remove()
        
        // إزالة الإعلانات
        doc.select(".ad, .ads, .advertisement, [class*='ad-'], [id*='ad-']").remove()
        
        // إزالة scripts غير ضرورية
        doc.select("script:not([src])").remove()
    }

    /**
     * استخراج وصف نظيف بدون رسائل مزعجة
     */
    private fun extractCleanDescription(doc: org.jsoup.nodes.Document): String? {
        val descriptionElement = doc.selectFirst("div.grid p, p.text-gray-300, div.description, div.synopsis")
        
        if (descriptionElement != null) {
            var description = descriptionElement.text().trim()
            
            // إزالة الجمل المتعلقة بمانع الإعلانات والرسائل المزعجة
            val unwantedPhrases = listOf(
                "يرجى تعطيل مانع الإعلانات",
                "قم بإيقاف مانع الإعلانات",
                "Please disable",
                "AdBlock",
                "ad blocker",
                "turn off your ad blocker",
                "disable your adblocker",
                "يبدو أنك تستخدم",
                "نرجو منك",
                "للمتابعة",
                "to continue"
            )
            
            for (phrase in unwantedPhrases) {
                // إزالة الجملة الكاملة التي تحتوي على العبارة
                val regex = Regex("[^.!?]*$phrase[^.!?]*[.!?]?", RegexOption.IGNORE_CASE)
                description = description.replace(regex, "")
            }
            
            // تنظيف المسافات الزائدة
            description = description.replace(Regex("\\s+"), " ").trim()
            
            return if (description.isNotEmpty()) description else null
        }
        
        return null
    }

    private fun parseChapters(mangaSlug: String, doc: Document): List<MangaChapter> {
        val scriptContent = doc.select("astro-island[component-url*='MangaChaptersLoader']")
            .attr("props")
        
        if (scriptContent.isEmpty()) {
            return parseChaptersFromHtml(doc)
        }
        
        return try {
            val chapters = mutableListOf<MangaChapter>()
            
            // استخراج الفصول من JSON
            val chapterPattern = """"chapter_number"\s*:\s*\[0,\s*"([^"]+)"\]""".toRegex()
            val chapterMatches = chapterPattern.findAll(scriptContent)
            
            chapterMatches.forEach { match ->
                val chapterNum = match.groupValues[1]
                
                chapters.add(
                    MangaChapter(
                        id = generateUid("$mangaSlug-$chapterNum"),
                        title = "الفصل $chapterNum",
                        number = chapterNum.toFloatOrNull() ?: 0f,
                        volume = 0,
                        url = "/reader/$mangaSlug/$chapterNum",
                        uploadDate = 0L,
                        source = source,
                        scanlator = null,
                        branch = null,
                    )
                )
            }
            
            chapters.reversed()
        } catch (e: Exception) {
            parseChaptersFromHtml(doc)
        }
    }

    /**
     * Fallback: تحليل الفصول من HTML مباشرة
     */
    private fun parseChaptersFromHtml(doc: org.jsoup.nodes.Document): List<MangaChapter> {
        return doc.select("div.manga-chapter a, div.grid a[href^='/reader/']").mapNotNull { element ->
            val chapterUrl = element.attr("href")
            if (chapterUrl.isEmpty()) return@mapNotNull null
            
            val chapterTitle = element.selectFirst("h3")?.text() ?: "Chapter"
            val chapterNumber = chapterTitle
                .replace(Regex("[^0-9.]"), "")
                .toFloatOrNull() ?: 0f
            
            val dateText = element.selectFirst("span:has(i.fa-calendar-alt)")?.text()
                ?: element.selectFirst("p.text-sm")?.text()
            
            MangaChapter(
                id = generateUid(chapterUrl),
                title = chapterTitle,
                number = chapterNumber,
                volume = 0,
                url = chapterUrl,
                uploadDate = parseDate(dateText),
                source = source,
                scanlator = null,
                branch = null,
            )
        }.reversed()
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val fullUrl = chapter.url.toAbsoluteUrl(domain)
        var doc = loadDocument(fullUrl, "div.manga-page img[src], div.manga-page img[data-src], div.manga-page img[data-url]")
        // The public reader now sends only two image URLs in its HTML. Fetch
        // the same complete pages response as the reader, without depending on
        // every hidden WebView image node having finished React hydration.
        val imageUrls = if (hasCompleteReaderImages(doc)) extractReaderImageUrls(doc, domain) else {
            loadReaderImageUrls(doc, fullUrl) ?: run {
                doc = loadDocument(fullUrl, "div.manga-page img[src], div.manga-page img[data-src], div.manga-page img[data-url]", completeReader = true)
                extractReaderImageUrls(doc, domain)
            }
        }
        if (imageUrls.isEmpty()) throw ContentUnavailableException("MT2: no reader images in chapter page")
        // Do not silently return text-free images if unlocking fails. Such pages
        // would otherwise be cached/downloaded as successfully completed chapters.
        val overlayPages = loadOverlayPages(doc, imageUrls.size, fullUrl)
        return imageUrls.mapIndexed { index, imageUrl ->
            MangaPage(
                id = generateUid("${chapter.id}-$index"),
                url = overlayPages[index]?.let { buildOverlayPageUrl(imageUrl, it) } ?: imageUrl,
                preview = null,
                source = source,
            )
        }
    }

    override suspend fun getPageUrl(page: MangaPage): String = if (
        page.url.startsWith(OVERLAY_PAGE_SCHEME, ignoreCase = true)
    ) page.url else super.getPageUrl(page)

    private suspend fun loadReaderImageUrls(document: Document, chapterUrl: String): List<String>? {
        val raw = document.selectFirst("astro-island[component-url*='ChapterImageViewer']")?.attr("props")
            ?.takeIf(String::isNotBlank) ?: return null
        val props = JSONObject(raw)
        val token = props.astroString("unlockToken")
        val chapterId = props.astroLong("chapterId")
        val slug = props.astroString("mangaSlug")
        val number = props.astroValue("chapterNumber")?.toString().orEmpty()
        if (token.isBlank() || chapterId <= 0 || slug.isBlank() || number.isBlank()) return null
        val payload = JSONObject().put("chapterId", chapterId).put("mangaSlug", slug)
            .put("chapterNumber", number).put("token", token).put("proof", computeUnlockProof(token, chapterId))
        val headers = siteHeaders(chapterUrl).newBuilder().set("Accept", "application/json")
            .set("Origin", "https://$domain").removeAll("Upgrade-Insecure-Requests").build()
        suspend fun fetchPages() = withTimeoutOrNull(HTTP_TIMEOUT_MS) {
            boundedWebClient.httpPost(READER_PAGES_URL.toHttpUrl(), payload, headers).parseJson()
        } ?: throw SocketTimeoutException(LOAD_TIMEOUT_MESSAGE)
        val response = try { fetchPages() } catch (error: HttpStatusException) {
            if (error.statusCode != 403) throw error
            val proof = evaluateReaderCrypto(loadReaderModule(document, chapterUrl),
                JSONObject().put("mode", "proof").put("token", token).put("chapterId", chapterId), chapterUrl)
                .optString("proof")
            if (proof.isBlank() || proof == payload.optString("proof")) throw ContentUnavailableException(INCOMPLETE_READER_MESSAGE)
            payload.put("proof", proof)
            fetchPages()
        }
        val urls = response.optJSONArray("data") ?: throw ContentUnavailableException(INCOMPLETE_READER_MESSAGE)
        val result = (0 until urls.length()).mapNotNull { index ->
            (urls.opt(index) as? String)?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        }
        val expected = expectedReaderImageCount(document)
        if (!response.optBoolean("success") || result.isEmpty() || result.size != urls.length() ||
            expected != null && result.size != expected) throw ContentUnavailableException(INCOMPLETE_READER_MESSAGE)
        return result
    }

    private suspend fun loadOverlayPages(document: Document, imageCount: Int, chapterUrl: String): Map<Int, JSONObject> {
        val rawProps = document.selectFirst("astro-island[component-url*='ChapterImageViewer']")?.attr("props")
            ?.takeIf(String::isNotBlank) ?: return emptyMap()
        val props = JSONObject(rawProps)
        val textMode = props.astroString("textMode")
        var token = props.astroString("unlockToken")
        var chapterId = props.astroLong("chapterId")
        // Baked chapters already contain their translated text in the images.
        // Their token unlocks the image list only, not a separate speech layer.
        if (textMode == "baked") return emptyMap()
        // Keep unknown modes with an unlock token strict, so a future mode
        // change cannot silently save a translated chapter without its text.
        if (textMode != "overlay" && token.isBlank()) return emptyMap()
        if (token.isEmpty() || chapterId <= 0L) {
            throw ContentUnavailableException(
                "MT2: speech text unlock token missing (page_mode=$textMode, chapterId=$chapterId)",
            )
        }
        // Match the public reader's cross-origin POST, including its origin and
        // exact chapter referrer. Omitting Origin can fail the API's CSRF check.
        val headers = siteHeaders(chapterUrl).newBuilder()
            .set("Accept", "application/json")
            .set("Origin", "https://$domain")
            .removeAll("Upgrade-Insecure-Requests")
            .build()
        var clientModule: String? = null
        suspend fun module(): String = clientModule ?: loadReaderModule(document, chapterUrl).also { clientModule = it }
        suspend fun unlock(unlockToken: String, unlockChapterId: Long): JSONObject {
            // The public client sends its stored random session id on every
            // unlock call, including the challenge answer. The server refuses
            // the answer (repeats needs_challenge) when it is missing.
            val payload = JSONObject().put("chapterId", unlockChapterId).put("token", unlockToken)
                .put("proof", computeUnlockProof(unlockToken, unlockChapterId))
                .put("esid", readerEsid())
            suspend fun post() =
                withTimeoutOrNull(HTTP_TIMEOUT_MS) {
                    boundedWebClient.httpPost(OVERLAY_UNLOCK_URL.toHttpUrl(), payload, headers).parseJson()
                } ?: throw SocketTimeoutException(LOAD_TIMEOUT_MESSAGE)
            var response = try {
                post()
            } catch (error: HttpStatusException) {
                if (error.statusCode != 403) throw error
                // A JSON rejection from the reader API is not a blocked chapter page.
                // If its public client changed, ask that client's local proof helper
                // once; never loop, forge a browser session or solve a CAPTCHA here.
                val currentProof = runCatchingCancellable {
                    evaluateReaderCrypto(module(), JSONObject().put("mode", "proof")
                        .put("token", unlockToken).put("chapterId", unlockChapterId), chapterUrl).optString("proof")
                }.getOrNull()
                if (currentProof.isNullOrBlank() || currentProof == payload.optString("proof")) {
                    throw ContentUnavailableException(
                        "MT2: unlock denied 403 (page_mode=$textMode, client_proof=${if (currentProof.isNullOrBlank()) "unavailable" else "rejected"})",
                    )
                }
                payload.put("proof", currentProof)
                try { post() } catch (retryError: HttpStatusException) {
                    if (retryError.statusCode != 403) throw retryError
                    throw ContentUnavailableException(
                        "MT2: unlock denied 403 with current client proof (page_mode=$textMode)",
                    )
                }
            }
            if (response.optBoolean("needs_challenge")) {
                // Some chapters answer the unlock with a challenge instead of
                // the speech layer. The public reader answers it by solving a
                // small hashcash-style proof of work (SHA-256 of "nonce:counter"
                // with a base36 counter, counting leading zero bits) and, only
                // when the response demands it, by running the site's own
                // verification widget. Do exactly that, once, like the public
                // client; never loop and never hide a required user step.
                val nonce = response.optString("nonce")
                val powBits = response.optInt("pow_bits", 0)
                val turnstileRequired = response.optBoolean("turnstile_required")
                // The server binds every answer to this nonce, including
                // Turnstile-only challenges whose pow_bits is zero.
                if (nonce.isNotBlank()) payload.put("nonce", nonce)
                if (nonce.isNotBlank() && powBits > 0) {
                    val pow = solveReaderPow(nonce, powBits)
                        ?: throw ContentUnavailableException(
                            "MT2: challenge proof of work unsolved (pow_bits=$powBits, turnstile=$turnstileRequired)",
                        )
                    payload.put("pow", pow)
                }
                if (turnstileRequired) {
                    val verification = requestReaderVerification(module(), chapterUrl)
                    if (verification.isNullOrBlank()) {
                        throw ContentUnavailableException(
                            "MT2: chapter requires the site's own verification, which did not complete (turnstile_required=true)",
                        )
                    }
                    payload.put("turnstileToken", verification)
                }
                if (!payload.has("pow") && !payload.has("turnstileToken")) {
                    val challengeKeys = response.keys().asSequence().joinToString(",")
                    throw ContentUnavailableException(
                        "MT2: challenge without a solvable answer (keys=$challengeKeys)",
                    )
                }
                response = try {
                    post()
                } catch (error: HttpStatusException) {
                    throw ContentUnavailableException(
                        "MT2: challenge answer denied ${error.statusCode} (turnstile=$turnstileRequired)",
                    )
                }
                if (response.optBoolean("needs_challenge")) {
                    val challengeKeys = response.keys().asSequence().joinToString(",")
                    throw ContentUnavailableException(
                        "MT2: challenge still required after answer (turnstile=$turnstileRequired, keys=$challengeKeys)",
                    )
                }
            }
            return response
        }
        fun speechMaterial(unlockResponse: JSONObject): Triple<String, String, String> = Triple(
            unlockResponse.optString("overlay").ifBlank { unlockResponse.optString("overlay_blob") },
            unlockResponse.optString("key").ifBlank { unlockResponse.optString("encryption_key") },
            unlockResponse.optString("ks"),
        )
        var response = unlock(token, chapterId)
        if (!response.optBoolean("success") && !response.optBoolean("ok")) {
            throw ContentUnavailableException(
                "MT2: unlock rejected (page_mode=$textMode, msg=${response.optString("message").take(60)})",
            )
        }
        var (encrypted, key, keySeed) = speechMaterial(response)
        var diagState = "first_unlock_empty"
        if (encrypted.isBlank() || (key.isBlank() && keySeed.isBlank())) {
            // The live reader inside the shared WebView can consume the page's
            // unlock token before the parser asks: the API then answers success
            // with text_mode "baked" and no overlay, although the page still
            // marks the chapter as overlay. Ask once more with a fresh page
            // (fresh token) fetched without a browser.
            val freshProps = fetchFreshChapterDocument(chapterUrl)?.let(::parseViewerProps)
            val freshToken = freshProps?.astroString("unlockToken").orEmpty()
            val freshChapterId = freshProps?.astroLong("chapterId") ?: 0L
            if (freshToken.isNotEmpty() && freshChapterId > 0L &&
                (freshToken != token || freshChapterId != chapterId)
            ) {
                token = freshToken
                chapterId = freshChapterId
                response = unlock(token, chapterId)
                if (!response.optBoolean("success") && !response.optBoolean("ok")) {
                    throw ContentUnavailableException(
                        "MT2: unlock rejected after fresh token (msg=${response.optString("message").take(60)})",
                    )
                }
                val material = speechMaterial(response)
                encrypted = material.first
                key = material.second
                keySeed = material.third
                diagState = "retried_fresh_token"
            } else {
                diagState = if (freshProps == null) "fresh_page_unavailable" else "fresh_token_same"
            }
        }
        if (encrypted.isBlank() || (key.isBlank() && keySeed.isBlank())) {
            // Only the server declaring the chapter baked may drop the speech
            // layer. Anything else stays an error, so untranslated images are
            // never cached as a completed chapter.
            val apiTextMode = response.optString("text_mode")
            if (apiTextMode == "baked") return emptyMap()
            val responseKeys = response.keys().asSequence().joinToString(",")
            throw ContentUnavailableException(
                "MT2: no speech text (page_mode=$textMode, api_mode=${apiTextMode.ifBlank { "-" }}, " +
                    "keys=$responseKeys, state=$diagState)",
            )
        }
        val pages = if (response.optInt("ev") >= 3 && keySeed.isNotBlank()) {
            evaluateReaderCrypto(module(), JSONObject().put("mode", "pages").put("overlay", encrypted)
                .put("ks", keySeed).put("token", token).put("chapterId", chapterId), chapterUrl)
                .optJSONArray("pages") ?: throw ContentUnavailableException("MT2: speech text decryption failed (ev=${response.optInt("ev")})")
        } else decryptOverlayPages(encrypted, key)
        if (pages.length() == 0) throw ContentUnavailableException("MT2: speech overlay decrypted to 0 pages")
        val offset = response.optInt("overlay_page_offset", props.astroInt("overlayPageOffset"))
        val overlays = buildMap {
            repeat(pages.length()) { position ->
                val page = pages.getJSONObject(position)
                val pageNumber = page.optInt("page_number", page.optInt("pageNumber", position + 1))
                val imageIndex = pageNumber + offset - 1
                if ((overlayItems(page)?.length() ?: 0) > 0) {
                    if (imageIndex !in 0 until imageCount) {
                        throw ContentUnavailableException("MT2: speech text outside image range (page=$pageNumber, offset=$offset, images=$imageCount)")
                    }
                    put(imageIndex, page)
                }
            }
        }
        if (overlays.isEmpty()) throw ContentUnavailableException("MT2: no speech overlays in ${"$"}{pages.length()} decrypted pages")
        return overlays
    }

    private suspend fun fetchFreshChapterDocument(chapterUrl: String): Document? = runCatchingCancellable {
        withTimeoutOrNull(HTTP_TIMEOUT_MS) {
            boundedWebClient.httpGet(chapterUrl, siteHeaders(chapterUrl)).parseHtml()
        }
    }.getOrNull()?.takeIf {
        isUsablePage(it, "div.manga-page img[src], div.manga-page img[data-src], div.manga-page img[data-url]")
    }

    private fun parseViewerProps(document: Document): JSONObject? =
        document.selectFirst("astro-island[component-url*='ChapterImageViewer']")?.attr("props")
            ?.takeIf(String::isNotBlank)?.let(::JSONObject)

    private suspend fun loadReaderModule(document: Document, chapterUrl: String): String {
        val asset = document.selectFirst("astro-island[component-url*='ChapterImageViewer']")
            ?.attr("component-url")?.takeIf(String::isNotBlank)
            ?: throw ContentUnavailableException("MangaTek current reader module is missing")
        val chapter = chapterUrl.toHttpUrl()
        val url = chapter.resolve(asset)?.takeIf {
            it.scheme == "https" && it.host == chapter.host && it.port == chapter.port &&
                it.encodedPath.startsWith("/_astro/ChapterImageViewer.") && it.encodedPath.endsWith(".js") &&
                it.username.isEmpty() && it.password.isEmpty() && it.encodedQuery == null && it.fragment == null
        } ?: throw ContentUnavailableException("Unexpected MangaTek reader module URL")
        return withTimeoutOrNull(HTTP_TIMEOUT_MS) {
            boundedWebClient.httpGet(url, siteHeaders(chapterUrl)).parseRaw()
        }?.takeIf { it.length in 1..300_000 }
            ?: throw ContentUnavailableException("MangaTek current reader module did not load")
    }

    /**
     * Run the site's own verification widget in the host browser and return
     * its token, exactly what the public reader does when an unlock response
     * demands verification. Null when the widget cannot run or is declined.
     */
    private suspend fun requestReaderVerification(module: String, chapterUrl: String): String? {
        val script = MangaTekWebCrypto.buildScript(
            module, JSONObject().put("mode", "turnstile"), UUID.randomUUID().toString(),
        )
        val raw = withTimeoutOrNull(TURNSTILE_TIMEOUT_MS) {
            loaderContext.evaluateJsWithUserInteraction(this@MangaTek, chapterUrl, script, siteHeaders(chapterUrl).toMap())
        } ?: return null
        val result = decodeWebViewString(raw)?.let(::JSONObject) ?: return null
        return result.optString("token").takeIf { it.length >= 10 }
    }

    private suspend fun evaluateReaderCrypto(module: String, input: JSONObject, chapterUrl: String): JSONObject {
        val script = MangaTekWebCrypto.buildScript(module, input, UUID.randomUUID().toString())
        val raw = withTimeoutOrNull(BROWSER_TIMEOUT_MS) {
            loaderContext.evaluateJsInEmptyDocument(chapterUrl, script, siteHeaders(chapterUrl).toMap())
        }
        val result = decodeWebViewString(raw.orEmpty())?.let(::JSONObject)
        if (result == null || result.has("error")) {
            throw ContentUnavailableException("MangaTek current client could not decrypt speech text; update Android System WebView or retry")
        }
        return result
    }

    private fun overlayItems(page: JSONObject) = sequenceOf("overlays", "speech_overlays", "texts")
        .mapNotNull(page::optJSONArray)
        .firstOrNull { it.length() > 0 }

    private fun JSONObject.astroValue(name: String): Any? {
        val value = opt(name)
        return if (value is org.json.JSONArray && value.length() > 1 && value.opt(0) is Number) {
            value.opt(1)
        } else {
            value
        }
    }

    private fun JSONObject.astroString(name: String): String = astroValue(name) as? String ?: ""

    private fun JSONObject.astroLong(name: String): Long = when (val value = astroValue(name)) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun JSONObject.astroInt(name: String): Int = when (val value = astroValue(name)) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull() ?: 0
        else -> 0
    }

    /**
     * Keep HTTP and the host browser on the same current identity. WebView can
     * load a public page, but a hard denial is not a solvable challenge.
     */
    private suspend fun loadDocument(url: String, readySelector: String, completeReader: Boolean = false): Document {
        fun usable(document: Document) = isUsablePage(document, readySelector) &&
            (!completeReader || hasCompleteReaderImages(document))
        var challenged = false
        val directResult = runCatchingCancellable {
            withTimeoutOrNull(HTTP_TIMEOUT_MS) {
                val response = boundedWebClient.httpGet(url, siteHeaders("https://$domain/"))
                challenged = response.code == 403
                response.parseHtml().also { challenged = challenged || isCaptchaPage(it) }
            } ?: throw SocketTimeoutException(LOAD_TIMEOUT_MESSAGE)
        }
        directResult.getOrNull()?.takeIf(::usable)?.let { return it }

        // The host can report a CAPTCHA, hard block or transport failure as an
        // IOException. Do not hide that actionable error behind a second,
        // invisible browser request and finally replace it with a timeout.
        // Plain HTTP status errors may still need the existing browser fallback
        // (some pages load normally in the user's verified browser session).
        directResult.exceptionOrNull()?.let { error ->
            if (error is IOException && error !is HttpStatusException) throw error
        }

        val quotedSelector = JSONObject.quote(readySelector)
        val webViewResult = runCatchingCancellable {
            // Include waiting for the host's shared browser in this deadline.
            // Our own timeout must become an ordinary error, not cancellation:
            // list loaders intentionally ignore cancellation when navigating away.
            val rawResult = withTimeoutOrNull(BROWSER_TIMEOUT_MS) {
                loaderContext.evaluateJs(
                    url,
                    """
                    (function() {
                      if (document.readyState === 'loading') return null;
                      var html = document.documentElement ? document.documentElement.outerHTML : '';
                      if (document.querySelector('#cf-error-details, .cf-error-details, #challenge-form, #challenge-running') ||
                          /sorry, you have been blocked|you are unable to access/i.test(document.body ? document.body.innerText : '')) return html;
                      if (!document.querySelector($quotedSelector)) return null;
                      if ($completeReader) {
                        // The site's normal reader resolves pending image URLs
                        // after hydration. Never compress a 29-page chapter into
                        // its two server-rendered images and shift speech boxes.
                        var pages = Array.from(document.querySelectorAll('div.manga-page'));
                        var pending = pages.find(function(page) {
                          var image = page.querySelector('img');
                          return !image || !['data-url','data-src','src'].some(function(attr) {
                            return /^(https?:\/\/|\/[^\/])/.test((image.getAttribute(attr) || '').trim());
                          });
                        });
                        if (pending) {
                          pending.scrollIntoView({block:'center'});
                          return null;
                        }
                      }
                      return html || null;
                    })()
                    """.trimIndent(),
                    siteHeaders("https://$domain/").toMap(),
                )
            } ?: throw SocketTimeoutException(LOAD_TIMEOUT_MESSAGE)
            decodeWebViewString(rawResult)?.let { Jsoup.parse(it, url) }
        }
        webViewResult.getOrNull()?.takeIf(::usable)?.let { return it }

        val browserDocument = webViewResult.getOrNull()
        if (browserDocument?.let(::isAccessBlocked) == true) {
            throw ContentUnavailableException(ACCESS_DENIED_MESSAGE)
        }
        // Only an actual challenge offers Continue. Never label every HTTP 403
        // as interactive verification (the former behaviour opened a hard ban).
        if (browserDocument?.let(::isCaptchaPage) == true && browserDocument.let(::hasInteractiveChallenge)) {
            loaderContext.requestBrowserAction(this, url)
        }
        if (challenged || (directResult.exceptionOrNull() as? HttpStatusException)?.statusCode == 403) {
            throw ContentUnavailableException(ACCESS_DENIED_MESSAGE)
        }
        webViewResult.exceptionOrNull()?.let { throw it }
        directResult.exceptionOrNull()?.let { throw it }
        if (completeReader) throw ContentUnavailableException(INCOMPLETE_READER_MESSAGE)
        error("MangaTek returned an incomplete page or a CAPTCHA instead of public content")
    }

    internal fun hasCompleteReaderImages(document: Document): Boolean {
        val containers = document.select("div.manga-page")
        if (containers.isEmpty() || containers.any { extractReaderImageUrls(Jsoup.parse(it.outerHtml()), domain).size != 1 }) return false
        val expected = expectedReaderImageCount(document)
        return expected == null || expected == containers.size
    }

    private fun expectedReaderImageCount(document: Document): Int? = document
        .selectFirst("astro-island[component-url*='ChapterImageViewer']")?.attr("props")
        ?.takeIf(String::isNotBlank)?.let { JSONObject(it).astroValue("imageUrls") as? org.json.JSONArray }?.length()

    internal fun isUsablePage(document: Document, readySelector: String): Boolean =
        !isAccessBlocked(document) && !isCaptchaPage(document) && document.selectFirst(readySelector) != null

    internal fun isAccessBlocked(document: Document): Boolean {
        val text = document.text().lowercase(Locale.ROOT)
        return document.selectFirst("#cf-error-details, .cf-error-details, [data-translate='blocked_why_headline']") != null ||
            "sorry, you have been blocked" in text || "you are unable to access" in text || "error 1020" in text
    }

    private fun hasInteractiveChallenge(document: Document): Boolean = document.selectFirst(
        "#challenge-form, #challenge-running, .cf-turnstile, input[name='cf-turnstile-response']",
    ) != null

    internal fun decodeWebViewString(rawResult: String): String? = runCatching {
        JSONObject("{\"value\":$rawResult}").optString("value").trim().takeIf(String::isNotEmpty)
    }.getOrNull()

    internal fun isCaptchaPage(document: Document): Boolean {
        val text = (document.title() + " " + document.text()).lowercase(Locale.ROOT)
        return CAPTCHA_MARKERS.any(text::contains) || hasInteractiveChallenge(document) ||
            document.title().startsWith("لحظة") || document.title().contains("just a moment", ignoreCase = true)
    }

    private fun siteHeaders(referer: String): Headers = Headers.Builder()
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .add("Accept-Language", "ar,en-US;q=0.7,en;q=0.3")
        .add("Referer", referer)
        .add("Upgrade-Insecure-Requests", "1")
        .add("User-Agent", config[userAgentKey])
        .build()

    private fun parseDate(dateText: String?): Long {
        if (dateText.isNullOrEmpty()) return 0L
        
        return try {
            val formats = listOf(
                SimpleDateFormat("dd/MM/yyyy", Locale.US),
                SimpleDateFormat("yyyy-MM-dd", Locale.US),
            )
            
            for (format in formats) {
                try {
                    return format.parse(dateText)?.time ?: 0L
                } catch (_: Exception) {
                    continue
                }
            }
            0L
        } catch (e: Exception) {
            0L
        }
    }

    internal companion object {
        internal const val HTTP_TIMEOUT_MS = 12_000L
        internal const val BROWSER_TIMEOUT_MS = 15_000L
        // The site's own verification widget allows itself about 30 seconds.
        internal const val TURNSTILE_TIMEOUT_MS = 45_000L
        private const val LOAD_TIMEOUT_MESSAGE = "لم يستجب مصدر MangaTek في الوقت المحدد. أعد المحاولة لاحقًا أو تحقق من فتح الموقع في المتصفح."
        private const val ACCESS_DENIED_MESSAGE = "يرفض موقع MangaTek الوصول إلى هذا الفصل (403). إذا ظهرت صفحة حظر في المتصفح أيضًا، فلا يمكن إكمال التحقق من التطبيق؛ يلزم رفع الحظر من جهة الموقع."
        private const val UNLOCK_DENIED_MESSAGE = "تعذر الحصول على نصوص الفصل من خادم MangaTek (403)، رغم تحميل صفحة الفصل. حدّث المصدر وأعد المحاولة؛ هذا لا يعني أن صفحة الفصل محظورة."
        private const val OVERLAY_UNLOCK_URL = "https://api.mangatek.com/api/reader/unlock"
        private const val READER_PAGES_URL = "https://api.mangatek.com/api/reader/pages"
        private const val INCOMPLETE_READER_MESSAGE = "لم يكتمل تحميل صور الفصل من مانجاتك. أعد المحاولة؛ لم يتم حفظ فصل ناقص."
        private const val OVERLAY_PAGE_SCHEME = "mangatek-overlay://render"
        private const val READER_PROOF_SALT = "e6087d64cdd66021e1f0b3abc694b5b61f049c6f6e5d7ef6"

        internal fun extractReaderImageUrls(document: Document, domain: String): List<String> = document
            .select("div.manga-page img[data-url], div.manga-page img[data-src], div.manga-page img[src]")
            .mapNotNull { image ->
                sequenceOf("data-url", "data-src", "src").map { image.attr(it).trim() }
                    .firstOrNull { it.startsWith("https://") || it.startsWith("http://") || it.startsWith('/') }
                    ?.toAbsoluteUrl(domain)
            }

        /**
         * The public reader's proof of work: the first base36 counter, starting
         * at 0, whose SHA-256 hash of "nonce:counter" has at least [bits]
         * leading zero bits, with the site's own 5,000,000-attempt limit.
         * Verified byte-for-byte against the site's client (12 bits over
         * "mangapeak-test-nonce" yields "3c7" on both).
         */
        internal fun solveReaderPow(nonce: String, bits: Int): String? {
            if (bits <= 0 || bits > 30) return null
            val digest = MessageDigest.getInstance("SHA-256")
            val prefix = "$nonce:".toByteArray(Charsets.UTF_8)
            for (attempt in 0 until 5_000_000) {
                val counter = Integer.toString(attempt, 36)
                digest.update(prefix)
                val hash = digest.digest(counter.toByteArray(Charsets.US_ASCII))
                var leadingZeros = 0
                for (byte in hash) {
                    val value = byte.toInt() and 0xFF
                    if (value == 0) {
                        leadingZeros += 8
                        continue
                    }
                    leadingZeros += Integer.numberOfLeadingZeros(value) - 24
                    break
                }
                if (leadingZeros >= bits) return counter
            }
            return null
        }

        @Volatile
        private var readerEsidValue: String? = null

        /**
         * The public client keeps one random 8-hex-char session id per browser
         * profile and sends it as "esid" on every unlock call (captured from
         * the live client: body {chapterId, token, proof, esid:"685c4a48"}).
         * Keep one per process; the challenge answer must carry the same id
         * as the call that was challenged.
         */
        internal fun readerEsid(): String = readerEsidValue ?: synchronized(this) {
            readerEsidValue ?: ByteArray(4).also(SecureRandom()::nextBytes)
                .joinToString("") { "%02x".format(it) }
                .also { readerEsidValue = it }
        }

        internal fun computeUnlockProof(token: String, chapterId: Long): String = MessageDigest.getInstance("SHA-256")
            .digest("$READER_PROOF_SALT|$token|$chapterId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        internal fun decryptOverlayPages(encrypted: String, keyHex: String) = encrypted.split(':').let { parts ->
            require(parts.size == 3) { "Invalid MangaTek overlay payload" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyHex.decodeHex(), "AES"), GCMParameterSpec(128, parts[0].decodeHex()))
            JSONObject(String(cipher.doFinal(parts[1].decodeHex() + parts[2].decodeHex()), Charsets.UTF_8)).getJSONArray("pages")
        }

        internal fun buildOverlayPageUrl(imageUrl: String, overlay: JSONObject): String {
            val encoder = Base64.getUrlEncoder().withoutPadding()
            val image = encoder.encodeToString(imageUrl.toByteArray(Charsets.UTF_8))
            val text = encoder.encodeToString(overlay.toString().toByteArray(Charsets.UTF_8))
            return "$OVERLAY_PAGE_SCHEME?image=$image&overlay=$text"
        }

        private fun String.decodeHex(): ByteArray {
            require(length % 2 == 0) { "Invalid MangaTek hexadecimal payload" }
            return ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        internal const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val CAPTCHA_MARKERS = listOf(
            "captcha",
            "cf-turnstile",
            "verify you are human",
            "التحقق من أنك إنسان",
            "مطلوب التحقق",
        )
    }
}

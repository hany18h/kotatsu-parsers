package org.koitharu.kotatsu.parsers.site.ar

import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import java.net.URI

/** Markaz's old domain now redirects to Galaxy; its former REST routes no longer exist. */
@MangaSourceParser("MARKAZ_RIWAYAT", "مركز الروايات", "ar", ContentType.NOVEL)
internal class MarkazRiwayat(context: MangaLoaderContext) : GalaxyNovels(context, "MARKAZ_RIWAYAT") {
    override suspend fun getDetails(manga: Manga): Manga = super.getDetails(upgradeSavedNovel(manga))

    internal fun upgradeSavedNovel(manga: Manga): Manga {
        if (!manga.url.startsWith(INTERNAL_NOVEL_PATH)) return manga
        val public = URI(manga.publicUrl)
        require(public.host?.lowercase() in setOf("markazriwayat.com", "www.markazriwayat.com", "galaxynovels.com", domain)) {
            "Refresh Markaz's novel list to update the saved link"
        }
        val path = public.rawPath?.takeIf { it.startsWith('/') && it.length > 1 }
            ?: error("Refresh Markaz's novel list to update the saved link")
        return manga.copy(url = path, publicUrl = "https://$domain$path")
    }

	internal companion object {
		const val INTERNAL_NOVEL_PATH = "/api-novel/"
		val EMPTY_SEPARATOR = Regex("""^[\s=_\-–—•·]{5,}$""")
		val MARKDOWN_BOLD = Regex("""\*\*(.+?)\*\*""")

		fun sanitizeChapterContent(content: Element): Element {
			content.select(
				"script, style, iframe, noscript, form, input, select, option, textarea, button, label, svg, canvas, " +
					"[class*=donat], [id*=donat], [class*=support], [id*=support], " +
					"[class*=paypal], [id*=paypal], [class*=vip], [id*=vip], " +
					".theam-chobf, [data-theam-chobf], [hidden], [aria-hidden=true]",
			).remove()
			content.select("img").forEach { promoteLazyImage(it) }
			content.select("p, div, span").forEach { element ->
				if (EMPTY_SEPARATOR.matches(element.text().trim()) && element.selectFirst("img") == null) {
					element.remove()
				}
			}
			content.select("p").forEach { paragraph ->
				if (paragraph.text().trim().isEmpty() && paragraph.selectFirst("img") == null) {
					paragraph.remove()
				}
			}
			content.select("*").forEach { element ->
				element.removeAttr("class")
				.removeAttr("id")
				.removeAttr("style")
				.removeAttr("dir")
				.removeAttr("data-lazyloaded")
				.removeAttr("loading")
				.removeAttr("decoding")
			}
			return content
		}

		fun promoteLazyImage(image: Element): String? {
			val current = image.attr("src").trim().takeUnless {
				it.isEmpty() || it.startsWith("data:", true) || it == "#"
			}
			val value = current ?: sequenceOf(
				"data-src",
				"data-lazy-src",
				"data-original",
				"data-url",
			).map { image.attr(it).trim() }.firstOrNull {
				it.isNotEmpty() && !it.startsWith("data:", true)
			} ?: return null
			val absolute = runCatching {
				when {
					value.startsWith("//") -> "https:$value"
					value.startsWith("http://") || value.startsWith("https://") -> value
					else -> URI(image.baseUri()).resolve(value).toString()
				}
			}.getOrDefault(value)
			image.attr("src", absolute)
				.removeAttr("srcset")
				.removeAttr("data-src")
				.removeAttr("data-lazy-src")
				.removeAttr("data-original")
				.removeAttr("data-url")
			return absolute
		}

		fun normalizeMarkdownBold(html: String): String =
			MARKDOWN_BOLD.replace(html) { match -> "<strong>${match.groupValues[1]}</strong>" }
	}
}

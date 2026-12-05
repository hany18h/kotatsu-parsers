package org.koitharu.kotatsu.parsers.site.ar

import okhttp3.HttpUrl
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.bitmap.Rect
import java.io.IOException

/** Layout supplied by the authorized reader, without persisting its decoder key. */
internal class DilarPageTiles private constructor(
    private val columns: Int,
    private val rows: Int,
    private val tileWidth: Int,
    private val tileHeight: Int,
    private val order: List<Int>,
) {
    fun redraw(context: MangaLoaderContext, image: Bitmap): Bitmap {
        if (columns * tileWidth > image.width || rows * tileHeight > image.height) {
            throw IOException("Dilar image dimensions do not match its page layout")
        }
        val output = context.createBitmap(image.width, image.height)
        val bounds = Rect(0, 0, image.width, image.height)
        // The last few pixels outside the tile grid are already in their original positions.
        output.drawBitmap(image, bounds, bounds)
        order.forEachIndexed { source, destination ->
            fun rect(index: Int): Rect {
                val x = index % columns * tileWidth
                val y = index / columns * tileHeight
                return Rect(x, y, x + tileWidth, y + tileHeight)
            }
            output.drawBitmap(image, rect(source), rect(destination))
        }
        return output
    }

    companion object {
        private const val PREFIX = "dilar-s2="

        fun attach(url: HttpUrl, layout: JSONObject): HttpUrl {
            parse(layout) // Reject incomplete layouts before returning any page URL.
            return url.newBuilder().fragment(PREFIX + layout.toString()).build()
        }

        fun fromUrl(url: HttpUrl): DilarPageTiles? {
            val fragment = url.fragment?.takeIf { it.startsWith(PREFIX) } ?: return null
            return try { parse(JSONObject(fragment.removePrefix(PREFIX))) }
            catch (e: Exception) { throw IOException("Invalid Dilar page layout; refresh the chapter", e) }
        }

        private fun parse(layout: JSONObject): DilarPageTiles {
            val c = layout.getInt("c")
            val r = layout.getInt("r")
            val tw = layout.getInt("tw")
            val th = layout.getInt("th")
            require(c in 1..16 && r in 1..64 && c * r in 3..256)
            require(tw in 1..8192 && th in 1..8192)
            val values = layout.getJSONArray("order")
            require(values.length() == c * r)
            val order = (0 until values.length()).map { values.getInt(it) }
            require(order.toSet() == (0 until c * r).toSet())
            return DilarPageTiles(c, r, tw, th, order)
        }
    }
}

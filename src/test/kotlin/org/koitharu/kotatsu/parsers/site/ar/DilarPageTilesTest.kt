package org.koitharu.kotatsu.parsers.site.ar

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock
import org.koitharu.kotatsu.test_util.BitmapTestImpl
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

internal class DilarPageTilesTest {
    private fun layout(order: String = "[2,0,3,1]") = JSONObject("""{"c":2,"r":2,"tw":2,"th":2,"order":$order}""")

    @Test fun interceptorRestoresEveryPixelAndPreservesTheUntiledBorder() {
        val source = BufferedImage(5, 5, BufferedImage.TYPE_INT_RGB)
        for (y in 0..4) for (x in 0..4) source.setRGB(x, y, (y * 5 + x + 1) * 1000)
        val url = DilarPageTiles.attach("https://dilar.tube/uploads/releases/fixture/sq/page.png?t=issued".toHttpUrl(), layout())
        val client = OkHttpClient.Builder().addInterceptor(DilarTube(MangaLoaderContextMock)).addInterceptor { chain ->
            assertEquals("/uploads/releases/fixture/sq/page.png", chain.request().url.encodedPath)
            assertEquals("issued", chain.request().url.queryParameter("t"))
            assertNull(chain.request().header("Range"))
            assertNull(chain.request().header("If-Range"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(BitmapTestImpl(source).compress("png").toResponseBody()).build()
        }.build()
        client.newCall(Request.Builder().url(url).header("Range", "bytes=100-").header("If-Range", "old-rendered-image").build()).execute().use { response ->
            val restored = ImageIO.read(response.body!!.byteStream())
            val order = listOf(2, 0, 3, 1)
            for (y in 0..4) for (x in 0..4) {
                if (x == 4 || y == 4) assertEquals(source.getRGB(x, y), restored.getRGB(x, y))
                else {
                    val src = (y / 2) * 2 + x / 2
                    val dst = order[src]
                    assertEquals(source.getRGB(x, y), restored.getRGB(dst % 2 * 2 + x % 2, dst / 2 * 2 + y % 2))
                }
            }
        }
    }

    @Test fun invalidPermutationsAndOversizedGridsAreRejected() {
        for (order in listOf("[0,0,2,3]", "[0,1,2]", "[0,1,2,4]")) {
            assertThrows(IllegalArgumentException::class.java) {
                DilarPageTiles.attach("https://fixture.invalid/page".toHttpUrl(), layout(order))
            }
        }
        val url = DilarPageTiles.attach("https://fixture.invalid/page".toHttpUrl(), layout())
        assertThrows(java.io.IOException::class.java) {
            DilarPageTiles.fromUrl(url)!!.redraw(MangaLoaderContextMock, BitmapTestImpl(BufferedImage(3, 3, BufferedImage.TYPE_INT_RGB)))
        }
        assertNull(DilarPageTiles.fromUrl("https://fixture.invalid/page".toHttpUrl()))
    }
}

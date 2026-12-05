package org.koitharu.kotatsu.parsers.site.ar

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class RequestedImageBatcherTest {
    @Test fun fourRequestedImagesUseOneBrowserSessionAndNoNeighbours() = runTest {
        val batches = ArrayList<List<String>>()
        val loader = RequestedImageBatcher<String>(scope = this) { urls ->
            batches.add(urls); urls.associateWith { "bytes:$it" }
        }
        val results = (1..4).map { async { loader.get("page-$it") } }.awaitAll()
        assertEquals(listOf("bytes:page-1", "bytes:page-2", "bytes:page-3", "bytes:page-4"), results)
        assertEquals(listOf(listOf("page-1", "page-2", "page-3", "page-4")), batches)
    }

    @Test fun duplicatesShareTheResultAndBatchesStayBounded() = runTest {
        val batches = ArrayList<List<String>>()
        val loader = RequestedImageBatcher<String>(scope = this) { urls ->
            batches.add(urls); delay(100); urls.associateWith { it }
        }
        val urls = (1..9).map { "page-$it" } + "page-1"
        assertEquals(urls, urls.map { async { loader.get(it) } }.awaitAll())
        assertEquals(3, batches.size)
        assertTrue(batches.all { it.size <= 4 })
        assertEquals((1..9).map { "page-$it" }, batches.flatten())
    }

    @Test fun cancelledQueuedImagesAreNotDownloaded() = runTest {
        val requested = ArrayList<String>()
        val loader = RequestedImageBatcher<String>(scope = this) { urls -> requested.addAll(urls); urls.associateWith { it } }
        val cancelled = async { loader.get("cancelled") }
        val needed = async { loader.get("visible") }
        runCurrent(); cancelled.cancelAndJoin()
        assertEquals("visible", needed.await())
        assertEquals(listOf("visible"), requested)
    }

    @Test fun aFailedPageDoesNotHideTheSuccessfulPagesOrPoisonTheNextBatch() = runTest {
        var calls = 0
        val loader = RequestedImageBatcher<String>(scope = this) { urls ->
            if (++calls == 1) throw IOException("Browser unavailable")
            urls.filterNot { it == "refused" }.associateWith { it }
        }
        assertNull(loader.get("first"))
        val results = listOf("refused", "visible").map { async { loader.get(it) } }.awaitAll()
        assertEquals(listOf(null, "visible"), results)
        assertEquals(2, calls)
    }
}

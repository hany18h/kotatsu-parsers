package org.koitharu.kotatsu.parsers.site.ar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class ReaderUserAgentTest {
    @Test fun matchesTheHostEngineWithoutTurningTheDesktopProfileIntoAWebViewProfile() {
        val configured="Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/140.0.0.0 Safari/537.36"
        val browser="Mozilla/5.0 (Linux; Android 15; wv) Chrome/158.0.8127.46 Mobile Safari/537.36"
        assertEquals(configured.replace("140.0.0.0","158.0.8127.46"),readerUserAgent(configured,browser))
    }
    @Test fun preservesProfilesWithNoCompatibleEngine() {
        assertEquals("custom Firefox/123",readerUserAgent("custom Firefox/123","Chrome/158.0.8127.46"))
        assertEquals("Chrome/140.0.0.0",readerUserAgent("Chrome/140.0.0.0","Firefox/123"))
    }
}

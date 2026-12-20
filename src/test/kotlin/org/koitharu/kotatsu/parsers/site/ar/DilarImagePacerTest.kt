package org.koitharu.kotatsu.parsers.site.ar

import java.io.InterruptedIOException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class DilarImagePacerTest {
	@Test fun delayAndServerBackoff() {
		var time = 0L
		val pacer = DilarImagePacer({ time }, { time += it })
		pacer.awaitSlot { false }
		assertEquals(0L, time)
		pacer.awaitSlot { false }
		assertEquals(900L, time)
		pacer.record(429, "4")
		pacer.awaitSlot { false }
		assertEquals(4900L, time)
		pacer.record(429, null)
		assertThrows(InterruptedIOException::class.java) { pacer.awaitSlot { true } }
		pacer.awaitSlot { false }
		assertEquals(19900L, time)
	}
}

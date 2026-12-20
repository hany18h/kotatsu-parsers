package org.koitharu.kotatsu.parsers.site.ar

import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

/** Pace only release images. Covers, search and chapter listings remain independent. */
internal class DilarImagePacer(
	private val clock: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
	private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
	private var next: Long? = null

	fun awaitSlot(cancelled: () -> Boolean) {
		while (true) {
			if (cancelled()) throw InterruptedIOException("Image request cancelled")
			val wait = synchronized(this) {
				val now = clock()
				val remaining = (next ?: now) - now
				if (remaining <= 0L) {
					next = now + 900L
					return
				}
				if (remaining > 20_000L) throw java.io.IOException("ديلار يطلب الانتظار قبل إعادة المحاولة")
				remaining.coerceAtMost(250L)
			}
			try {
				sleep(wait)
			} catch (_: InterruptedException) {
				Thread.currentThread().interrupt()
				throw InterruptedIOException("Image request interrupted")
			}
		}
	}

	@Synchronized
	fun record(code: Int, retryAfter: String?) {
		if (code != 429 && code != 503 && code != 403) return
		val seconds = retryAfter?.toLongOrNull()?.takeIf { it >= 0 } ?: if (code == 429) 15L else return
		val now = clock()
		next = maxOf(next ?: now, now + TimeUnit.SECONDS.toMillis(seconds.coerceAtMost(86400)))
	}
}

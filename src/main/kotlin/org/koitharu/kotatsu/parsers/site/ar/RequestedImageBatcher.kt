package org.koitharu.kotatsu.parsers.site.ar

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Combines requests already made by the reader; it never schedules neighbouring pages. */
internal class RequestedImageBatcher<T>(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val batchSize: Int = 4,
    private val collectDelay: Long = 25,
    private val fetch: suspend (List<String>) -> Map<String, T>,
) {
    private val mutex = Mutex()
    private class Waiting<T>(val result: CompletableDeferred<T?> = CompletableDeferred(), var waiters: Int = 0)
    private val pending = LinkedHashMap<String, Waiting<T>>()
    private val inFlight = HashMap<String, Waiting<T>>()
    private var running = false

    init { require(batchSize > 0 && collectDelay >= 0) }

    suspend fun get(url: String): T? {
        if (!scope.isActive) return null
        val result = mutex.withLock {
            (inFlight[url] ?: pending.getOrPut(url) { Waiting() }).also {
                it.waiters++
                if (!running) {
                    running = true
                    scope.launch { drain() }
                }
            }
        }
        return try { result.result.await() } finally {
            withContext(NonCancellable) { mutex.withLock {
                result.waiters--
                if (result.waiters == 0 && pending[url] === result) {
                    pending.remove(url)
                    result.result.complete(null)
                }
            } }
        }
    }

    private suspend fun drain() {
        var finished = false
        try {
            while (true) {
                delay(collectDelay)
                val batch = mutex.withLock {
                    if (pending.isEmpty()) { running = false; finished = true; return }
                    pending.entries.take(batchSize).associate { it.key to it.value }.also { selected ->
                        selected.forEach { (url, deferred) -> pending.remove(url); inFlight[url] = deferred }
                    }
                }
                val values = try { fetch(batch.keys.toList()) } catch (_: Exception) { emptyMap() }
                mutex.withLock {
                    batch.forEach { (url, deferred) -> inFlight.remove(url); deferred.result.complete(values[url]) }
                }
            }
        } finally {
            if (!finished) withContext(NonCancellable) { mutex.withLock {
                // Cancellation/failure must not leave another OkHttp caller waiting forever.
                (pending.values + inFlight.values).forEach { it.result.complete(null) }
                pending.clear(); inFlight.clear(); running = false
            } }
        }
    }
}

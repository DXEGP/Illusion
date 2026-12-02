package io.github.dxegp.d3d12.shader

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class CompilationRevokedException : IllegalStateException("Compilation generation has been revoked")

internal class CompletedCompilationCache<Value : Any>(
    private val maxEntries: Int = 512,
    private val maxBytes: Long = 32L * 1024 * 1024,
    private val sizeOf: (Value) -> Long,
) : AutoCloseable {
    private data class Entry<Value>(val value: Value, val bytes: Long)

    private val lock = Any()
    private val completed = LinkedHashMap<String, Entry<Value>>(16, 0.75f, true)
    private val inFlight = HashMap<String, CompletableFuture<Value>>()
    private var retainedBytes = 0L
    private var currentGeneration = 0L
    private var closed = false

    init {
        require(maxEntries > 0 && maxBytes > 0)
    }

    val generation: Long get() = synchronized(lock) {
        check(!closed) { "Compiler is closed" }
        currentGeneration
    }

    fun checkGeneration(expected: Long) = synchronized(lock) {
        if (closed || expected != currentGeneration) throw CompilationRevokedException()
    }

    fun getOrCompile(expected: Long, key: String, compile: () -> Value): Value {
        val pending: CompletableFuture<Value>
        var owner = false
        synchronized(lock) {
            checkGeneration(expected)
            completed[key]?.let { return it.value }
            val running = inFlight[key]
            if (running != null) {
                pending = running
            } else {
                pending = CompletableFuture()
                inFlight[key] = pending
                owner = true
            }
        }
        if (!owner) return await(pending)

        val result = try {
            compile()
        } catch (failure: Throwable) {
            fail(key, pending, failure)
            throw failure
        }
        val bytes = sizeOf(result).coerceAtLeast(1) + key.length * 2L + 96
        try {
            synchronized(lock) {
                checkGeneration(expected)
                inFlight.remove(key, pending)
                if (bytes <= maxBytes) {
                    while (completed.size >= maxEntries || retainedBytes > maxBytes - bytes) {
                        val oldest = completed.entries.iterator()
                        retainedBytes -= oldest.next().value.bytes
                        oldest.remove()
                    }
                    completed[key] = Entry(result, bytes)
                    retainedBytes += bytes
                }
            }
        } catch (failure: Throwable) {
            fail(key, pending, failure)
            throw failure
        }
        pending.complete(result)
        return result
    }

    private fun await(pending: CompletableFuture<Value>): Value = try {
        pending.join()
    } catch (failure: CompletionException) {
        throw failure.cause ?: failure
    }

    private fun fail(key: String, pending: CompletableFuture<Value>, failure: Throwable) {
        synchronized(lock) { inFlight.remove(key, pending) }
        pending.completeExceptionally(failure)
    }

    fun invalidate(): Long {
        var revoked: List<CompletableFuture<Value>> = emptyList()
        var generation = 0L
        synchronized(lock) {
            check(!closed) { "Compiler is closed" }
            currentGeneration = Math.incrementExact(currentGeneration)
            completed.clear()
            retainedBytes = 0
            revoked = inFlight.values.toList()
            inFlight.clear()
            generation = currentGeneration
        }
        revoked.forEach { it.completeExceptionally(CompilationRevokedException()) }
        return generation
    }

    override fun close() {
        var revoked: List<CompletableFuture<Value>> = emptyList()
        synchronized(lock) {
            closed = true
            completed.clear()
            retainedBytes = 0
            revoked = inFlight.values.toList()
            inFlight.clear()
        }
        revoked.forEach { it.completeExceptionally(CompilationRevokedException()) }
    }
}

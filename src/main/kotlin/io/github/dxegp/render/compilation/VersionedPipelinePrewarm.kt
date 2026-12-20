package io.github.dxegp.render.compilation

import io.github.dxegp.d3d12.shader.CompilationRevokedException
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

class VersionedPipelinePrewarm<Key, Value : AutoCloseable> : AutoCloseable {
    private val lock = Any()
    private var currentGeneration = 0L
    private var closed = false

    val generation: Long get() = synchronized(lock) {
        check(!closed) { "Prewarm owner is closed" }
        currentGeneration
    }

    fun invalidate(): Long = synchronized(lock) {
        check(!closed) { "Prewarm owner is closed" }
        currentGeneration = Math.incrementExact(currentGeneration)
        currentGeneration
    }

    /**
     * 在 [executor] 上并行编译整份清单。首个失败即停止派发新任务，已编译出的对象全部关闭；
     * 保持 [inventory] 的顺序进入 [Prepared]，发布端不依赖 Map 的遍历顺序。
     */
    fun prepare(
        expectedGeneration: Long,
        inventory: Iterable<Key>,
        executor: Executor,
        compile: (Key) -> Value,
        validate: (Value) -> Boolean,
    ): Prepared<Key, Value> {
        checkGeneration(expectedGeneration)
        val keys = inventory.toList()
        val duplicate = keys.groupingBy { it }.eachCount().entries.firstOrNull { it.value > 1 }
        require(duplicate == null) { "Duplicate pipeline in prewarm inventory: ${duplicate?.key}" }
        val staged = ConcurrentHashMap<Key, Value>(keys.size)
        val failure = AtomicReference<Throwable>()
        val tasks = ArrayList<CompletableFuture<Void>>(keys.size)
        try {
            for (key in keys) {
                if (failure.get() != null) break
                tasks += CompletableFuture.runAsync({
                    if (failure.get() != null) return@runAsync
                    try {
                        checkGeneration(expectedGeneration)
                        val pipeline = compile(key)
                        staged[key] = pipeline
                        check(validate(pipeline)) { "Pipeline prewarm failed: $key" }
                        checkGeneration(expectedGeneration)
                    } catch (error: Throwable) {
                        failure.compareAndSet(null, error)
                    }
                }, executor)
            }
        } catch (error: Throwable) {
            failure.compareAndSet(null, error)
        }
        CompletableFuture.allOf(*tasks.toTypedArray()).join()
        try {
            failure.get()?.let { throw it }
            checkGeneration(expectedGeneration)
            val ordered = LinkedHashMap<Key, Value>(keys.size)
            for (key in keys) ordered[key] = staged.getValue(key)
            return Prepared(this, expectedGeneration, Collections.unmodifiableMap(ordered))
        } catch (error: Throwable) {
            closeAll(staged.values, error)
            throw error
        }
    }

    fun withPrepared(prepared: Prepared<Key, Value>, publication: (Map<Key, Value>) -> Unit) {
        synchronized(lock) {
            check(prepared.owner === this) { "Prewarm belongs to another owner" }
            checkGeneration(prepared.generation)
            synchronized(prepared) {
                val pipelines = checkNotNull(prepared.staged) { "Prewarm is already consumed" }
                publication(pipelines)
            }
        }
    }

    private fun checkGeneration(expected: Long) = synchronized(lock) {
        if (closed || expected != currentGeneration) throw CompilationRevokedException()
    }

    override fun close() = synchronized(lock) {
        closed = true
    }

    class Prepared<Key, Value : AutoCloseable> internal constructor(
        internal val owner: VersionedPipelinePrewarm<Key, Value>,
        internal val generation: Long,
        internal var staged: Map<Key, Value>?,
    ) : AutoCloseable {
        internal fun transferOwnership() {
            staged = null
        }

        override fun close() {
            val abandoned = synchronized(this) {
                val pipelines = staged ?: return
                staged = null
                pipelines.values.toList()
            }
            closeAll(abandoned)
        }
    }

    private companion object {
        fun closeAll(values: Collection<AutoCloseable>, initialFailure: Throwable? = null) {
            var failure = initialFailure
            values.forEach { value ->
                try {
                    value.close()
                } catch (cleanup: Throwable) {
                    if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
                }
            }
            if (initialFailure == null) failure?.let { throw it }
        }
    }
}

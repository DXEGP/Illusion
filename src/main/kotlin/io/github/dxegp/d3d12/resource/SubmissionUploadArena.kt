package io.github.dxegp.d3d12.resource

import java.util.ArrayDeque

internal fun interface FenceCompletion {
    fun isComplete(fence: Long): Boolean
}

internal class SubmissionRetirement<Resource>(
    private val completion: FenceCompletion,
    private val retire: (Resource) -> Unit
) {
    private class Batch<Resource> {
        val entries = ArrayList<Resource>()
        var fence = 0L
        var cursor = 0

        fun release(retire: (Resource) -> Unit) {
            while (cursor < entries.size) {
                retire(entries[cursor])
                cursor++
            }
            entries.clear()
            cursor = 0
        }
    }

    private var recording = Batch<Resource>()
    private val submitted = ArrayDeque<Batch<Resource>>()
    private val spare = ArrayDeque<Batch<Resource>>()
    private var lastFence = 0L

    fun retain(resource: Resource) {
        recording.entries.add(resource)
    }

    fun seal(fence: Long) {
        require(fence > lastFence) { "Submission fence must advance within its context" }
        lastFence = fence
        if (recording.entries.isNotEmpty()) {
            val next = spare.pollFirst() ?: Batch<Resource>()
            recording.fence = fence
            submitted.addLast(recording)
            recording = next
        }
        collect()
    }

    fun collect() {
        while (true) {
            val oldest = submitted.peekFirst() ?: return
            if (!completion.isComplete(oldest.fence)) return
            oldest.release(retire)
            submitted.removeFirst()
            if (spare.size < 3) spare.addLast(oldest)
        }
    }

    fun drainAfterCompletion() {
        while (submitted.isNotEmpty()) {
            submitted.first.release(retire)
            submitted.removeFirst()
        }
        recording.release(retire)
        spare.clear()
    }
}

internal class SubmissionUploadArena<Resource>(
    private val defaultPageSize: Long,
    private val maxPooledPageSize: Long,
    private val maxPoolBytes: Long,
    private val create: (Int, Long) -> Resource,
    private val release: (Resource) -> Unit,
    completion: FenceCompletion
) {
    init {
        require(defaultPageSize > 0L) { "Upload page size must be positive" }
        require(maxPooledPageSize >= 0L) { "Maximum pooled page size must be non-negative" }
        require(maxPoolBytes >= 0L) { "Maximum pooled bytes must be non-negative" }
    }

    internal class Page<Resource>(val resource: Resource, val capacity: Long, val usage: Int,
        var used: Long = 0L, var reusable: Boolean = true)

    private val available = mutableListOf<Page<Resource>>()
    private val active = ArrayList<Page<Resource>>(2)
    private var pooledBytes = 0L
    private var closing = false
    private val retirement = SubmissionRetirement<Page<Resource>>(completion) { page ->
        if (!closing && page.reusable && page.capacity <= maxPooledPageSize
            && page.capacity <= maxPoolBytes - pooledBytes) {
            page.used = 0L
            available.add(page)
            pooledBytes += page.capacity
        } else {
            release(page.resource)
        }
    }

    inline fun <T> allocate(size: Long, alignment: Long, usage: Int, minimumAllocation: Long = 0L,
        consume: (Resource, Long) -> T): T {
        val page = reserve(size, alignment, usage, minimumAllocation)
        return consume(page.resource, page.used - size)
    }

    private fun reserve(size: Long, alignment: Long, usage: Int, minimumAllocation: Long): Page<Resource> {
        require(size in 0L..Int.MAX_VALUE.toLong()) { "Upload allocation must fit a ByteBuffer" }
        require(alignment > 0L && minimumAllocation >= 0L) { "Invalid upload allocation alignment or minimum" }
        check(!closing) { "Upload arena is closed" }
        var slot = -1
        for (index in active.indices) {
            if (active[index].usage == usage) {
                slot = index
                break
            }
        }
        var page = if (slot >= 0) active[slot] else null
        var offset = if (page == null) 0L else alignUp(page.used, alignment)
        if (page == null || offset > page.capacity || size > page.capacity - offset) {
            retirement.collect()
            val capacity = alignUp(maxOf(size, minimumAllocation, defaultPageSize), alignment)
            val reusableIndex = available.indexOfFirst { it.usage == usage && it.capacity >= capacity }
            page = if (reusableIndex >= 0) available.removeAt(reusableIndex).also {
                pooledBytes -= it.capacity
            } else Page(create(usage, capacity), capacity, usage)
            retirement.retain(page)
            if (slot >= 0) active[slot] = page else active.add(page)
            offset = 0L
        }
        page.used = Math.addExact(offset, size)
        return page
    }

    fun discard(resource: Resource) {
        val slot = active.indexOfFirst { it.resource === resource }
        if (slot >= 0) active.removeAt(slot).reusable = false
    }

    fun seal(fence: Long) {
        retirement.seal(fence)
        active.clear()
    }

    fun closeAfterCompletion() {
        closing = true
        retirement.drainAfterCompletion()
        for (page in available) release(page.resource)
        available.clear()
        active.clear()
        pooledBytes = 0L
    }

    companion object {
        fun alignUp(value: Long, alignment: Long): Long {
            require(value >= 0L && alignment > 0L) { "Invalid aligned range" }
            val remainder = value % alignment
            return if (remainder == 0L) value else Math.addExact(value, alignment - remainder)
        }

        fun commonAlignment(requested: Long, required: Long): Long {
            require(requested >= 0L && required > 0L) { "Invalid alignment" }
            val normalized = requested.coerceAtLeast(1L)
            var divisor = normalized
            var remainder = required
            while (remainder != 0L) {
                val next = divisor % remainder
                divisor = remainder
                remainder = next
            }
            return Math.multiplyExact(normalized / divisor, required)
        }
    }
}

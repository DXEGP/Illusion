package io.github.dxegp.d3d12.resource

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.buffers.TransientMemory
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.ffi.MCDRLayout
import io.github.dxegp.diagnostics.IllusionLogger
import java.nio.ByteBuffer
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.util.IdentityHashMap
import jdk.jfr.Event
import jdk.jfr.EventType
import jdk.jfr.Name

@Name("io.github.dxegp.TerrainCopyBatch")
internal class TerrainCopyBatchEvent : Event() {
    @JvmField var sectionLayers = 0
    @JvmField var copies = 0
    @JvmField var bytes = 0L
    @JvmField var recorded = false
    companion object {
        val type: EventType = EventType.getEventType(TerrainCopyBatchEvent::class.java)
    }
}

class D3D12TransientMemory(private val ctx: Long, private val ensureListOpen: Runnable,
    private val beforeCopy: Runnable = Runnable {}) : TransientMemory {
    private var closed = false
    private val buffers = SubmissionRetirement<D3D12GpuBuffer>(::isComplete) { it.close() }
    private val originalDrawReads = SubmissionRetirement<AutoCloseable>(::isComplete) { it.close() }
    private val originalDrawOwners = IdentityHashMap<Any, AutoCloseable>()
    private val uploadAllocations = SubmissionRetirement<D3D12UploadAllocation>(::isComplete) {
        it.buffer.retireUploadAllocation(it)
    }
    private val uploadReads = SubmissionRetirement<D3D12UploadSubmissionLease>(::isComplete) { it.close() }
    private var uploadRecording: D3D12UploadRecording? = null
    internal val currentUploadRecording: D3D12UploadRecording
        get() {
            check(!closed) { "D3D12TransientMemory is closed" }
            return uploadRecording ?: D3D12UploadRecording(ctx).also { uploadRecording = it }
        }
    private val mapped = uploadArena(4096L)
    private val staging = uploadArena(512L * 1024L)

    private var completeThrough = 0L
    private var incompleteFrom = Long.MAX_VALUE
    internal var terrainCopiesActive = false
        private set
    private var copyArena: Arena? = null
    private var copyRecords = MemorySegment.NULL
    private var copyTargets = arrayOfNulls<D3D12GpuBuffer>(0)
    private var copyCount = 0
    private var copyBytes = 0L
    private var copySectionLayers = 0

    private fun isComplete(fence: Long): Boolean {
        if (fence <= completeThrough) return true
        if (terrainCopiesActive && fence >= incompleteFrom) return false
        val complete = MCDR_ABI.D3D12WaitForFence(ctx, fence, 0L)
        if (complete) completeThrough = fence else if (terrainCopiesActive) incompleteFrom = fence
        return complete
    }

    internal fun beginTerrainCopies(sectionLayers: Int = 0) {
        check(!closed && !terrainCopiesActive)
        ensureListOpen.run()
        copySectionLayers = sectionLayers
        incompleteFrom = Long.MAX_VALUE
        terrainCopiesActive = true
    }

    internal fun stageTerrainCopy(destination: GpuBufferSlice, data: ByteBuffer): Boolean {
        if (!terrainCopiesActive) return false
        val bytes = data.remaining().toLong()
        require(bytes in 1L..destination.length())
        val allocation = staging.allocate(bytes, 4L, GpuBuffer.USAGE_MAP_WRITE or GpuBuffer.USAGE_COPY_SRC)
        allocation.resource.writeUnpublishedVertices(allocation.offset, data)
        recordBufferCopy(allocation.resource.slice(allocation.offset, bytes), destination, bytes)
        return true
    }

    internal fun recordBufferCopy(source: GpuBufferSlice, destination: GpuBufferSlice, bytes: Long) {
        require(bytes in 0L..source.length() && bytes <= destination.length())
        val target = destination.buffer() as D3D12GpuBuffer
        val sourceHandle = (source.buffer() as D3D12GpuBuffer).handle()
        if (!terrainCopiesActive) {
            check(MCDR_ABI.D3D12CopyBufferChecked(ctx, sourceHandle, source.offset(), target.handle(),
                destination.offset(), bytes)) { "Buffer copy recording failed: ${MCDR_ABI.D3D12LastError()}" }
            target.recordWrite()
            return
        }
        if (copyCount == copyTargets.size) {
            val capacity = maxOf(64, Math.multiplyExact(copyCount, 2))
            val targets = copyTargets.copyOf(capacity)
            val arena = Arena.ofShared()
            val records = try {
                arena.allocate(MCDRLayout.BUFFER_COPY_REGION, capacity.toLong()).also {
                    if (copyCount > 0) MemorySegment.copy(copyRecords, 0L, it, 0L, copyRecords.byteSize())
                }
            } catch (failure: Throwable) {
                arena.close()
                throw failure
            }
            copyArena?.close()
            copyArena = arena
            copyRecords = records
            copyTargets = targets
        }
        val offset = copyCount * MCDRLayout.BUFFER_COPY_REGION.byteSize()
        copyRecords.set(JAVA_LONG, offset, sourceHandle)
        copyRecords.set(JAVA_LONG, offset + 8L, source.offset())
        copyRecords.set(JAVA_LONG, offset + 16L, target.handle())
        copyRecords.set(JAVA_LONG, offset + 24L, destination.offset())
        copyRecords.set(JAVA_LONG, offset + 32L, bytes)
        copyTargets[copyCount++] = target
        copyBytes += bytes
    }

    internal fun flushTerrainCopies() {
        check(terrainCopiesActive)
        try {
            if (copyCount == 0) return
            val event = if (TerrainCopyBatchEvent.type.isEnabled) TerrainCopyBatchEvent().also {
                it.sectionLayers = copySectionLayers
                it.copies = copyCount
                it.bytes = copyBytes
                it.begin()
            } else null
            val recorded = try {
                MCDR_ABI.D3D12CopyBufferBatchChecked(ctx, copyRecords, copyCount).also { event?.recorded = it }
            } finally { event?.commit() }
            check(recorded) { "Terrain copy recording failed: ${MCDR_ABI.D3D12LastError()}" }
            for (index in 0 until copyCount) checkNotNull(copyTargets[index]).recordWrite()
        } finally { discardTerrainCopies() }
    }

    internal fun discardTerrainCopies() {
        copyTargets.fill(null, 0, copyCount)
        copyCount = 0
        copyBytes = 0L
        terrainCopiesActive = false
    }

    private fun uploadArena(pageSize: Long) = SubmissionUploadArena(
        pageSize, 8L * 1024L * 1024L, 12L * 1024L * 1024L,
        { usage, capacity -> D3D12GpuBuffer(usage, capacity) },
        { buffer: D3D12GpuBuffer -> buffer.close() }, ::isComplete)

    private fun beginAllocation() {
        check(!closed) { "D3D12TransientMemory is closed" }
        ensureListOpen.run()
        buffers.collect()
        originalDrawReads.collect()
        uploadReads.collect()
        uploadAllocations.collect()
    }

    override fun allocateCpu(size: Long, alignment: Long, minimumAllocation: Long, elementSize: Long): ByteBuffer {
        check(!closed) { "D3D12TransientMemory is closed" }
        require(size in 0L..Int.MAX_VALUE.toLong()) { "CPU allocation must fit a ByteBuffer" }
        return ByteBuffer.allocate(size.toInt())
    }

    override fun allocateStaging(size: Long, alignment: Long,
        usage: @GpuBuffer.Usage Int, minimumAllocation: Long, elementSize: Long): GpuBufferSlice.MappedView {
        beginAllocation()
        val allocation = staging.allocate(size, SubmissionUploadArena.commonAlignment(alignment, 512L),
            GpuBuffer.USAGE_MAP_WRITE or GpuBuffer.USAGE_COPY_SRC, minimumAllocation)
        if (size > 0L) uploadAllocations.retain(allocation.resource.registerUploadAllocation(allocation.offset, size))
        return allocation.resource.map(allocation.offset, size, false, true)
    }

    override fun allocateGpu(size: Long, alignment: Long,
        usage: @GpuBuffer.Usage Int, minimumAllocation: Long, elementSize: Long): GpuBufferSlice {
        beginAllocation()
        require(size >= 0L) { "GPU allocation size must be non-negative" }
        val buffer = D3D12GpuBuffer(usage or GpuBuffer.USAGE_COPY_DST, size)
        buffers.retain(buffer)
        return buffer.slice()
    }

    override fun allocateGpuMapped(size: Long, alignment: Long,
        usage: @GpuBuffer.Usage Int, minimumAllocation: Long, elementSize: Long): GpuBufferSlice.MappedView {
        beginAllocation()
        val allocation = mapped.allocate(size, SubmissionUploadArena.commonAlignment(alignment, 256L),
            usage or GpuBuffer.USAGE_MAP_WRITE or GpuBuffer.USAGE_COPY_SRC, minimumAllocation)
        if (size > 0L) uploadAllocations.retain(allocation.resource.registerUploadAllocation(allocation.offset, size))
        return allocation.resource.map(allocation.offset, size, false, true)
    }

    override fun uploadStaging(data: MutableList<ByteBuffer>, alignment: Long,
        usage: @GpuBuffer.Usage Int, minimumAllocation: Long, elementSize: Long): GpuBufferSlice {
        val total = totalBytes(data)
        require(total > 0L) { "Cannot upload zero bytes" }
        return writeIntoStagingBlock(total, alignment, minimumAllocation, 0) { destination ->
            for (buffer in data) destination.put(buffer.duplicate())
            total
        }.getOrThrow().first
    }

    @Suppress("NOTHING_TO_INLINE")
    internal inline fun writeIntoStagingBlock(total: Long, alignment: Long, extraUsage: Int = 0,
        crossinline write: (ByteBuffer) -> Long): Result<Pair<GpuBufferSlice, Long>> =
        writeIntoStagingBlock(total, alignment, 0L, extraUsage, write)

    @Suppress("NOTHING_TO_INLINE")
    private inline fun writeIntoStagingBlock(total: Long, alignment: Long, minimumAllocation: Long, extraUsage: Int,
        crossinline write: (ByteBuffer) -> Long): Result<Pair<GpuBufferSlice, Long>> {
        beginAllocation()
        var attempt = 0
        while (true) {
            val allocation = staging.allocate(total, SubmissionUploadArena.commonAlignment(alignment, 512L),
                GpuBuffer.USAGE_MAP_WRITE or GpuBuffer.USAGE_COPY_SRC or extraUsage, minimumAllocation)
            if (total > 0L) uploadAllocations.retain(allocation.resource.registerUploadAllocation(allocation.offset, total))
            val view = try {
                allocation.resource.map(allocation.offset, total, false, true)
            } catch (failure: Throwable) {
                staging.discard(allocation.resource)
                IllusionLogger.warnFormat("transientMemory: staging page mapping failed at %d+%d: %s%n",
                    allocation.offset, total, failure.toString())
                if (attempt++ >= 1) return Result.failure(failure)
                continue
            }
            return runCatching {
                view.use {
                    val written = write(it.data())
                    require(written in 0L..total) { "Staging writer exceeded its allocation" }
                    allocation.resource.slice(allocation.offset, written) to written
                }
            }
        }
    }

    override fun uploadGpu(data: MutableList<ByteBuffer>, alignment: Long,
        usage: @GpuBuffer.Usage Int, minimumAllocation: Long, elementSize: Long): GpuBufferSlice {
        val total = totalBytes(data)
        require(total > 0L) { "Cannot upload zero bytes" }
        val source = uploadStaging(data, alignment, usage, minimumAllocation, elementSize)
        val destination = allocateGpu(total, alignment, usage, minimumAllocation, elementSize)
        beforeCopy.run()
        check(MCDR_ABI.D3D12CopyBufferChecked(ctx, (source.buffer() as D3D12GpuBuffer).handle(), source.offset(),
            (destination.buffer() as D3D12GpuBuffer).handle(), destination.offset(), total)) {
            "GPU upload recording failed: ${MCDR_ABI.D3D12LastError()}"
        }
        return destination
    }

    override fun multiUploadStaging(data: MutableList<ByteBuffer>,
        alignment: Long, usage: @GpuBuffer.Usage Int): MutableList<GpuBufferSlice> {
        return data.mapTo(mutableListOf()) { buffer ->
            val length = buffer.remaining().toLong()
            writeIntoStagingBlock(length, alignment) { destination ->
                destination.put(buffer.duplicate())
                length
            }.getOrThrow().first
        }
    }

    override fun multiUploadGpu(data: MutableList<ByteBuffer>,
        alignment: Long, usage: @GpuBuffer.Usage Int): MutableList<GpuBufferSlice> {
        return data.mapTo(mutableListOf()) { buffer ->
            uploadGpu(mutableListOf(buffer), alignment, usage, 0L, 1L)
        }
    }

    fun rotate(submittedFence: Long) {
        check(!closed) { "D3D12TransientMemory is closed" }
        check(!terrainCopiesActive)
        uploadRecording?.seal()
        uploadRecording = null
        uploadReads.seal(submittedFence)
        uploadAllocations.seal(submittedFence)
        mapped.seal(submittedFence)
        staging.seal(submittedFence)
        buffers.seal(submittedFence)
        originalDrawReads.seal(submittedFence)
        originalDrawOwners.clear()
    }

    internal fun retireAfterSubmission(buffer: D3D12GpuBuffer) {
        check(!closed) { "D3D12TransientMemory is closed" }
        buffers.retain(buffer)
    }

    internal fun retainPreparedUploadRead(slice: GpuBufferSlice): D3D12UploadRead {
        check(!closed) { "D3D12TransientMemory is closed" }
        val buffer = slice.buffer() as? D3D12GpuBuffer
            ?: return D3D12UploadRead.Unavailable(D3D12UploadRead.Reason.OWNER_UNAVAILABLE)
        val recording = currentUploadRecording
        val read = buffer.retainUploadRead(slice.offset(), slice.length(), recording)
        if (read is D3D12UploadRead.Available) {
            val lease = checkNotNull(read.submissionLease)
            try {
                uploadReads.retain(lease)
            } catch (failure: Throwable) {
                lease.close()
                throw failure
            }
        }
        return read
    }

    internal fun retainOriginalDrawRead(owner: Any, acquire: () -> AutoCloseable) {
        check(!closed) { "D3D12TransientMemory is closed" }
        if (originalDrawOwners.containsKey(owner)) return
        val lease = acquire()
        try {
            originalDrawReads.retain(lease)
            originalDrawOwners[owner] = lease
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }

    internal fun retainUploadDestination(owner: Any, acquire: () -> AutoCloseable) {
        if (!terrainCopiesActive) beginAllocation()
        retainOriginalDrawRead(owner, acquire)
    }

    fun close() {
        if (closed) return
        uploadRecording?.seal()
        uploadRecording = null
        uploadReads.drainAfterCompletion()
        uploadAllocations.drainAfterCompletion()
        mapped.closeAfterCompletion()
        staging.closeAfterCompletion()
        buffers.drainAfterCompletion()
        originalDrawReads.drainAfterCompletion()
        originalDrawOwners.clear()
        copyArena?.close()
        closed = true
    }

    private fun totalBytes(data: List<ByteBuffer>): Long = data.fold(0L) { total, buffer ->
        Math.addExact(total, buffer.remaining().toLong())
    }
}

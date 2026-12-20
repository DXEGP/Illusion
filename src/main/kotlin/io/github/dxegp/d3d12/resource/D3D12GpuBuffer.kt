package io.github.dxegp.d3d12.resource

import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.backend.common.BaseGpuBuffer
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
/**
 * D3D12 缓冲。native 按用途和设备能力选堆，地形输入允许 GPU_UPLOAD。
 * [map] 返回持久映射内存上的 direct ByteBuffer。
 */
class D3D12GpuBuffer private constructor(private val usageFlags: Int, private val bufferSize: Long,
    private val label: String, private val handle: Long) : BaseGpuBuffer(usageFlags, bufferSize) {
    constructor(usageFlags: Int, bufferSize: Long, label: String = "") :
        this(usageFlags, bufferSize, label, MCDR_ABI.ID3D12CreateBuffer(usageFlags, bufferSize))
    @Volatile
    private var closed = false
    private var uploadRoot: D3D12UploadAllocation? = null
    private val uploadAllocations = TreeMap<Long, D3D12UploadAllocation>()
    private var mappedUpload: ByteBuffer? = null
    private var uploadReadPins = 0
    private var destroyed = false
    private val gpuWriteRevision = java.util.concurrent.atomic.AtomicLong()
    private var uniformBytes: ByteArray? = null
    private var uniformRecording: D3D12UploadRecording? = null
    private var uniformRevision = 0L

    internal val recordedWriteRevision: Long get() = gpuWriteRevision.get()

    internal fun recordWrite() {
        if (usageFlags and GpuBuffer.USAGE_UNIFORM != 0) gpuWriteRevision.incrementAndGet()
    }

    @Synchronized
    internal fun recordUniformUpload(recording: D3D12UploadRecording, payload: ByteBuffer) {
        require(bufferSize in 1L..MAX_UNIFORM_COPY && payload.remaining().toLong() == bufferSize)
        uniformRevision = gpuWriteRevision.incrementAndGet()
        uniformRecording = null
        val bytes = uniformBytes ?: ByteArray(bufferSize.toInt()).also { uniformBytes = it }
        payload.get(payload.position(), bytes)
        uniformRecording = recording
    }

    @Synchronized
    internal fun copyUniformPrefix(slice: GpuBufferSlice, recording: D3D12UploadRecording,
        destination: ByteArray, start: Int, bytes: Int): Boolean {
        val offset = slice.offset()
        if (closed || slice.buffer() !== this || !recording.isRecording || usageFlags and GpuBuffer.USAGE_UNIFORM == 0 ||
            bytes <= 0 || bytes > slice.length() || offset < 0L || offset > bufferSize - bytes) return false
        val root = uploadRoot
        if (root != null) {
            val upload = mappedUpload ?: return false
            if (uploadAllocations.isNotEmpty() || !root.canRead(offset, bytes.toLong())) return false
            upload.get(offset.toInt(), destination, start, bytes)
            return true
        }
        if (uniformRecording !== recording || uniformRevision != recordedWriteRevision) return false
        val source = uniformBytes ?: return false
        source.copyInto(destination, start, offset.toInt(), offset.toInt() + bytes)
        return uniformRevision == recordedWriteRevision
    }

    init {
        if (this.handle == 0L) {
            throw IllegalStateException("dx12CreateBuffer returned a null handle")
        }
        if (usageFlags and GpuBuffer.USAGE_MAP_WRITE != 0) uploadRoot = D3D12UploadAllocation(this, 0L, bufferSize)
    }

    /** Native handle ({@code Dx12Object*} as long). */
    fun handle(): Long {
        return this.handle
    }

    /**
     * vanilla 传下来的 debug label。后端靠它区分 UBO（`Projection` 这类 uniform 名不区分缓冲）；
     * 空串 = vanilla 没给 label，或本模组自建的缓冲。
     */
    fun label(): String {
        return this.label
    }

    @Synchronized
    override fun map(offset: Long, length: Long, read: Boolean, write: Boolean): GpuBufferSlice.MappedView {
        check(!closed) { "Cannot map a closed buffer" }
        require(!write || usageFlags and GpuBuffer.USAGE_MAP_WRITE != 0)
        require(!read || usageFlags and GpuBuffer.USAGE_MAP_READ != 0)
        require(offset >= 0L && length >= 0L && offset <= bufferSize && length <= bufferSize - offset)
        require(length <= Int.MAX_VALUE) { "Mapping buffer slice larger than 2GB is not supported" }
        val persistent = write && !read && usageFlags and GpuBuffer.USAGE_MAP_WRITE != 0 &&
            usageFlags and GpuBuffer.USAGE_MAP_READ == 0 && bufferSize <= Int.MAX_VALUE
        val data = if (persistent) {
            persistentUpload().slice(offset.toInt(), length.toInt())
        } else MCDR_ABI.D3D12MapBuffer(handle, offset, length, read, write)
        if (data == null) throw IllegalStateException(mapFailureMessage(offset, length, read, write))
        data.order(ByteOrder.LITTLE_ENDIAN)
        val root = if (write) checkNotNull(uploadRoot) else null
        // Registered ranges do not overlap. Most staging writes cover one exact range.
        val exact = if (write && length > 0L) uploadAllocations[offset]?.takeIf { it.byteLength == length } else null
        val overlaps = if (!write || exact != null || uploadAllocations.isEmpty()) emptyList() else buildList {
            forEachOverlappingUpload(offset, length) { add(it) }
        }
        root?.beginWrite()
        exact?.beginWrite()
        for (allocation in overlaps) allocation.beginWrite()
        var mappingClosed = false
        return GpuBufferSlice.MappedView(this.slice(offset, length), data) {
            synchronized(this) {
                if (mappingClosed) return@synchronized
                mappingClosed = true
                if (!persistent && mappedUpload == null) MCDR_ABI.D3D12UnmapBuffer(handle)
                if (root == null) return@synchronized
                root.completeWrite(offset, length)
                exact?.completeWrite(offset, length)
                for (allocation in overlaps) allocation.completeWrite(offset, length)
                // Ranges registered or replaced during an open map must also observe this write.
                if (uploadAllocations.isEmpty() || exact != null && uploadAllocations[offset] === exact) return@synchronized
                forEachOverlappingUpload(offset, length) { allocation ->
                    if (allocation !in overlaps) {
                        allocation.beginWrite()
                        allocation.completeWrite(offset, length)
                    }
                }
            }
        }
    }

    private inline fun forEachOverlappingUpload(offset: Long, length: Long, visit: (D3D12UploadAllocation) -> Unit) {
        var entry = uploadAllocations.floorEntry(offset) ?: uploadAllocations.ceilingEntry(offset)
        while (entry != null && entry.key < offset + length) {
            val allocation = entry.value
            if (allocation.byteOffset + allocation.byteLength > offset) visit(allocation)
            entry = uploadAllocations.higherEntry(entry.key)
        }
    }

    internal class UploadMappingFailure(message: String) : IllegalStateException(message)

    private fun persistentUpload(): ByteBuffer = mappedUpload
        ?: MCDR_ABI.D3D12MapBuffer(handle, 0L, bufferSize, false, true)?.also { mappedUpload = it }
        ?: throw UploadMappingFailure(mapFailureMessage(0L, bufferSize, false, true))

    @Synchronized
    internal fun writeUnpublishedVertices(offset: Long, vertices: ByteBuffer) {
        check(!closed)
        require(offset >= 0L && vertices.remaining() <= bufferSize - offset)
        persistentUpload().put(Math.toIntExact(offset), vertices, vertices.position(), vertices.remaining())
    }

    // Only for fresh ranges on the recording's private terrain page. No range escapes to a later submission.
    @Synchronized
    internal fun mapTerrainInput(offset: Long, bytes: Long): ByteBuffer {
        check(!closed && usageFlags and USAGE_TERRAIN_RAW_SRV != 0 && usageFlags and GpuBuffer.USAGE_MAP_WRITE != 0)
        check(uploadAllocations.isEmpty() && uploadReadPins == 0)
        require(bufferSize <= Int.MAX_VALUE && offset >= 0L && bytes in 1L..(bufferSize - offset))
        return persistentUpload().slice(offset.toInt(), bytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
    }

    @Synchronized
    internal fun registerUploadAllocation(offset: Long, length: Long): D3D12UploadAllocation {
        check(!closed && usageFlags and GpuBuffer.USAGE_MAP_WRITE != 0)
        require(offset >= 0L && length > 0L && offset <= bufferSize && length <= bufferSize - offset)
        val previous = uploadAllocations.floorEntry(offset)?.value
        val next = uploadAllocations.ceilingEntry(offset)?.value
        check(previous == null || previous.byteOffset + previous.byteLength <= offset)
        check(next == null || offset + length <= next.byteOffset)
        return D3D12UploadAllocation(this, offset, length).also { uploadAllocations[offset] = it }
    }

    @Synchronized
    internal fun retireUploadAllocation(allocation: D3D12UploadAllocation) {
        check(uploadAllocations.remove(allocation.byteOffset, allocation))
        allocation.close()
    }

    @Synchronized
    internal fun retainUploadRead(offset: Long, length: Long, recording: D3D12UploadRecording): D3D12UploadRead {
        if (closed) return D3D12UploadRead.Unavailable(D3D12UploadRead.Reason.BUFFER_CLOSED)
        if (usageFlags and GpuBuffer.USAGE_MAP_WRITE == 0) {
            return D3D12UploadRead.Unavailable(D3D12UploadRead.Reason.NOT_UPLOAD)
        }
        if (uploadRoot?.hasOpenWrites == true) return D3D12UploadRead.Unavailable(D3D12UploadRead.Reason.WRITE_OPEN)
        val selected = uploadAllocations.floorEntry(offset)?.value
        val allocation = if (selected != null && offset <= selected.byteOffset + selected.byteLength &&
            length > 0L && length <= selected.byteOffset + selected.byteLength - offset) selected
        else if (uploadAllocations.isNotEmpty()) {
            return D3D12UploadRead.Unavailable(D3D12UploadRead.Reason.RANGE_MISMATCH)
        } else uploadRoot ?: return D3D12UploadRead.Unavailable(D3D12UploadRead.Reason.OWNER_UNAVAILABLE)
        val read = allocation.readRange(offset, length)
        if (read !is D3D12UploadRead.Available) return read
        val pins = Math.incrementExact(uploadReadPins)
        val lease = D3D12UploadSubmissionLease(recording, AutoCloseable {
            synchronized(this) {
                check(uploadReadPins > 0)
                allocation.releaseSubmission()
                uploadReadPins--
                if (closed && uploadReadPins == 0 && !destroyed) {
                    destroyed = true
                    MCDR_ABI.ID3D12DestroyResource(handle)
                }
            }
        })
        val retained = read.retainSubmission(lease)
        allocation.retainSubmission()
        uploadReadPins = pins
        return retained
    }

    companion object {
        internal fun createCpuInitializedVertexPage(capacity: Long, label: String) = D3D12GpuBuffer(
            GpuBuffer.USAGE_VERTEX or GpuBuffer.USAGE_COPY_SRC or GpuBuffer.USAGE_COPY_DST, capacity, label,
            MCDR_ABI.D3D12CreateCpuInitializedVertexPage(capacity))

        internal const val MAX_UNIFORM_COPY = 64L
        internal const val USAGE_STORAGE = 1024
        internal const val USAGE_TERRAIN_RAW_SRV = 0x10000

        /**
         * `Map` 失败最常见的原因是设备已被移除（`0x887A0005`）：那一刻起每个 GPU 调用都会失败，
         * 崩溃点只是恰好落在第一个 `Map` 上。单独识别它，避免被误读成"某个 buffer 有问题"。
         */
        private const val HRESULT_DEVICE_REMOVED: String = "887A0005"

        private const val HRESULT_DEVICE_HUNG: String = "887A0006"

        private const val HRESULT_DEVICE_RESET: String = "887A0007"

        /** 设备已移除的 ERROR 只打一次：之后每帧都会失败，重复打印只会淹没日志。 */
        @Volatile
        private var deviceLostReported: Boolean = false

        /** 原文里是否带「设备已移除/挂起/重置」这类致命 HRESULT。 */
        fun isDeviceLost(native: String): Boolean {
            val upper = native.uppercase()
            return upper.contains(HRESULT_DEVICE_REMOVED) ||
                upper.contains(HRESULT_DEVICE_HUNG) ||
                upper.contains(HRESULT_DEVICE_RESET) ||
                upper.contains("DEVICE_REMOVED") ||
                upper.contains("DEVICE_HUNG") ||
                upper.contains("DEVICE_RESET")
        }

        /** 只在第一次看到"设备已移除"时打一行 ERROR，返回是否是第一次。 */
        fun reportDeviceLostOnce(detail: String): Boolean {
            if (deviceLostReported) {
                return false
            }
            deviceLostReported = true
            System.err.println(
                "the D3D12 device was removed (DXGI_ERROR_DEVICE_REMOVED / 0x887A0005); "
                    + "every GPU call fails from here on, so the buffer that called Map() first is "
                    + "not the cause. Check the last GPU work submitted before this line. detail: $detail")
            System.err.flush()
            return true
        }
    }

    /**
     * `mcdr_dx12MapBuffer` 返回 null 的完整报错：native 对五种情况都返回 0（句柄无效 / 缺 `MAP_WRITE` /
     * 偏移越界 / 堆不可映射 / Map 失败），具体哪一种在 `mcdrLastError` 里，必须带上。
     */
    private fun mapFailureMessage(offset: Long, length: Long, read: Boolean, write: Boolean): String {
        val handleHex = this.handle.toULong().toString(16)
        val native = try {
            MCDR_ABI.D3D12LastError().ifEmpty { "(mcdrLastError is empty)" }
        } catch (t: Throwable) {
            "(could not read mcdrLastError: $t)"
        }
        val base = "dx12MapBuffer returned null (handle=0x$handleHex, size=$bufferSize, " +
            "closed=$closed, offset=$offset, length=$length, read=$read, write=$write, " +
            "native: $native)"
        if (!isDeviceLost(native)) {
            return base
        }
        reportDeviceLostOnce(base)
        return base + " — this is NOT a problem with this buffer: the D3D12 device has been " +
            "REMOVED (DXGI_ERROR_DEVICE_REMOVED / 0x887A0005), so every GPU call fails from here " +
            "on. Check the last GPU work submitted before this line (for 2026-10-17: the DLSS " +
            "evaluate that first used a real depth snapshot)."
    }

    @Synchronized
    override fun close() {
        if (this.closed) {
            return
        }
        this.closed = true
        mappedUpload = null
        uploadRoot?.close()
        for (allocation in uploadAllocations.values) allocation.close()
        if (uploadReadPins == 0) {
            destroyed = true
            MCDR_ABI.ID3D12DestroyResource(this.handle)
        }
    }

    override fun isClosed(): Boolean {
        return this.closed
    }
}

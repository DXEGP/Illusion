package io.github.dxegp.d3d12.backend

internal class D3D12BindingLayout(
    entries: List<D3D12BindGroupEntry>,
    overrideSlots: IntArray? = null,
) {
    val entries: List<D3D12BindGroupEntry> = java.util.List.copyOf(entries)
    private val overrideSlots = overrideSlots?.copyOf()
    fun copyOverrideSlots(): IntArray? = overrideSlots?.copyOf()
}

internal class D3D12BindingPacket(layout: D3D12BindingLayout) {
    val entries = layout.entries
    val overrideSlots: IntArray? = layout.copyOverrideSlots()
    val types = IntArray(entries.size) { entries[it].type.ordinal }
    val buffers = LongArray(entries.size)
    val offsets = LongArray(entries.size)
    val lengths = LongArray(entries.size)
    val texelFormats = IntArray(entries.size) {
        val entry = entries[it]
        when {
            entry.rawBuffer -> -1
            entry.type == D3D12BindGroupEntry.Type.TEXEL_BUFFER -> requireNotNull(entry.texelBufferFormat).ordinal
            else -> 0
        }
    }
    val views = LongArray(entries.size)
    val samplers = LongArray(entries.size)
}

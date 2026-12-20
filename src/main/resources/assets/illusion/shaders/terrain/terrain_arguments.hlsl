#ifdef TERRAIN_LAYER_INDIRECT
cbuffer TerrainLayerGlobals : register(b9) {
    uint terrainPageCount;
    uint terrainCommandCapacity;
};
RWByteAddressBuffer terrainArguments : register(u1);

[numthreads(64, 1, 1)]
void InitializeTerrainLayer(uint3 thread : SV_DispatchThreadID) {
    uint pageIndex = thread.x;
    if (pageIndex == 0u) terrainArguments.Store(0u, 0u);
    if (pageIndex >= terrainPageCount) return;
    TerrainPageMeta page = loadTerrainPageMeta(pageIndex);
    RWByteAddressBuffer visible = ResourceDescriptorHeap[NonUniformResourceIndex(page.indices.w)];
    visible.Store4(page.offsets.w, uint4(0u, 0u, page.sectionCount, page.meshletCapacity));
    visible.Store4(page.offsets.w + 16u, uint4(0u, 0u, 0u, 0u));
}

[numthreads(64, 1, 1)]
void FinalizeTerrainLayerArguments(uint3 thread : SV_DispatchThreadID) {
    uint pageIndex = thread.x;
    uint total = 0u;
    if (pageIndex < terrainPageCount) {
        TerrainPageMeta page = loadTerrainPageMeta(pageIndex);
        RWByteAddressBuffer visible = ResourceDescriptorHeap[NonUniformResourceIndex(page.indices.w)];
        uint2 header = visible.Load2(page.offsets.w);
        if (header.y == 0u) total = min(header.x, page.meshletCapacity);
    }
    uint slots = (total + terrainMeshletsPerCommand - 1u) / terrainMeshletsPerCommand;
    uint waveSlots = WaveActiveSum(slots);
    uint first = 0u;
    if (WaveIsFirstLane() && waveSlots != 0u) terrainArguments.InterlockedAdd(0u, waveSlots, first);
    uint command = WaveReadLaneFirst(first) + WavePrefixSum(slots);
    for (uint slice = 0u; slice < slots && command + slice < terrainCommandCapacity; ++slice) {
        uint count = min(total - slice * terrainMeshletsPerCommand, terrainMeshletsPerCommand);
        uint sliceAndCount = (slice << terrainSliceShift) | count;
        uint offset = 4u + (command + slice) * 20u;
        terrainArguments.Store4(offset, uint4(pageIndex, sliceAndCount, min(count, 256u), (count + 255u) / 256u));
        terrainArguments.Store(offset + 16u, 1u);
    }
}
#else
cbuffer TerrainGlobals : register(b8) {
    uint terrainCapacity;
    uint terrainCullEnabled;
    uint terrainSectionCount;
    uint terrainReserved;
    float4 terrainVrsBand;
};
RWByteAddressBuffer terrainVisible : register(u0);
RWByteAddressBuffer terrainArguments : register(u1);

[numthreads(1, 1, 1)]
void InitializeTerrain(uint3 thread : SV_DispatchThreadID) {
    terrainVisible.Store4(0u, uint4(0u, 0u, terrainSectionCount, terrainCapacity));
    terrainVisible.Store4(16u, uint4(0u, 0u, 0u, 0u));
}

[numthreads(64, 1, 1)]
void FinalizeTerrainArguments(uint3 thread : SV_DispatchThreadID) {
    uint slice = thread.x;
    uint slots = (terrainCapacity + 4194303u) / 4194304u;
    if (slice >= slots) return;
    uint total = terrainVisible.Load(0u);
    uint errors = terrainVisible.Load(4u);
    if (total > terrainCapacity) {
        uint ignored;
        terrainVisible.InterlockedOr(4u, 2u, ignored);
        errors |= 2u;
    }
    uint base = slice * 4194304u;
    uint count = errors == 0u && total > base ? min(total - base, 4194304u) : 0u;
    uint width = min(count, 256u);
    uint height = count == 0u ? 1u : (count + 255u) / 256u;
    terrainArguments.Store4(slice * 16u, uint4(base, width, height, 1u));
}
#endif

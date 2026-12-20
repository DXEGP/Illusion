RWByteAddressBuffer pyramid : register(u0);
cbuffer Level : register(b0) {
    uint2 sourceSize;
    uint sourcePitch;
    uint sourceOffset;
    uint destOffset;
    uint2 imageSize;
    uint imagePitch;
    uint levelCount;
};

// The copy footprint reserves the first 512 bytes. Only the first reduction writes the mip directory.
void writeTerrainDepthHeader() {
    pyramid.Store4(0u, uint4(imageSize, imagePitch, 0u));
    uint2 size = imageSize;
    uint pitch = imagePitch;
    uint offset = 512u;
    for (uint level = 0u; ; ++level) {
        pyramid.Store2(16u + level * 8u, uint2(offset, pitch));
        if (all(size == 1u)) break;
        offset += pitch * size.y;
        size = (size + 1u) / 2u;
        pitch = size.x * 4u;
    }
}

float loadFarthestTerrainDepth(uint2 p) {
    float farthest = 1.0;
    [unroll] for (uint y = 0; y < 2; ++y) [unroll] for (uint x = 0; x < 2; ++x) {
        uint2 coord = min(p + uint2(x,y), sourceSize - 1u);
        float depth = asfloat(pyramid.Load(sourceOffset + coord.y * sourcePitch + coord.x * 4u));
        farthest = min(farthest, isfinite(depth) && depth >= 0 && depth <= 1 ? depth : 0.0);
    }
    return farthest;
}

[numthreads(8, 8, 1)]
void ReduceTerrainDepth(uint3 id : SV_DispatchThreadID) {
    uint2 size = (sourceSize + 1u) / 2u;
    if (any(id.xy >= size)) return;
    if (all(id.xy == 0u) && sourceOffset == 512u)
        writeTerrainDepthHeader();
    pyramid.Store(destOffset + (id.y * size.x + id.x) * 4u, asuint(loadFarthestTerrainDepth(id.xy * 2u)));
}

groupshared float tileDepth[64];

[numthreads(8, 8, 1)]
void ReduceTerrainDepthMips(uint3 id : SV_DispatchThreadID, uint3 lane : SV_GroupThreadID, uint index : SV_GroupIndex) {
    if (levelCount == 1u) {
        ReduceTerrainDepth(id);
        return;
    }
    uint2 size = (sourceSize + 1u) / 2u;
    uint offset = destOffset;
    if (all(id.xy == 0u) && sourceOffset == 512u)
        writeTerrainDepthHeader();
    float farthest = loadFarthestTerrainDepth(id.xy * 2u);
    tileDepth[index] = farthest;
    if (all(id.xy < size))
        pyramid.Store(offset + (id.y * size.x + id.x) * 4u, asuint(farthest));

    for (uint level = 1u; level < levelCount; ++level) {
        GroupMemoryBarrierWithGroupSync();
        offset += size.x * size.y * 4u;
        size = (size + 1u) / 2u;
        uint stride = 1u << level;
        if (all((lane.xy & (stride - 1u)) == 0u)) {
            uint halfStride = stride / 2u;
            uint right = index + halfStride;
            uint bottom = index + halfStride * 8u;
            farthest = min(min(farthest, tileDepth[right]),
                min(tileDepth[bottom], tileDepth[bottom + halfStride]));
            tileDepth[index] = farthest;
            uint2 destination = id.xy >> level;
            if (all(destination < size))
                pyramid.Store(offset + (destination.y * size.x + destination.x) * 4u, asuint(farthest));
        }
    }
}

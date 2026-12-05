#ifdef TERRAIN_PAGE_TABLE
ByteAddressBuffer terrainPageInputs[] : register(t15, space1);
RWByteAddressBuffer terrainPageVisibility[] : register(u0, space1);
#else
ByteAddressBuffer terrainCandidates : register(t15);
ByteAddressBuffer terrainAtlas : register(t16);
RWByteAddressBuffer terrainVisible : register(u0);
#if TERRAIN_BATCH_SLOTS > 1
ByteAddressBuffer terrainCandidates1 : register(t15, space1);
ByteAddressBuffer terrainAtlas1 : register(t16, space1);
RWByteAddressBuffer terrainVisible1 : register(u0, space1);
#endif
#if TERRAIN_BATCH_SLOTS > 2
ByteAddressBuffer terrainCandidates2 : register(t15, space2);
ByteAddressBuffer terrainAtlas2 : register(t16, space2);
RWByteAddressBuffer terrainVisible2 : register(u0, space2);
#endif
#if TERRAIN_BATCH_SLOTS > 3
ByteAddressBuffer terrainCandidates3 : register(t15, space3);
ByteAddressBuffer terrainAtlas3 : register(t16, space3);
RWByteAddressBuffer terrainVisible3 : register(u0, space3);
#endif
#endif
cbuffer TerrainGlobals : register(b8) {
    uint terrainCapacity;
    uint terrainCullEnabled;
    uint terrainSectionCount;
    uint terrainReserved;
    float4 terrainVrsBand;
};

struct TerrainEntryRecord {
    uint3 grid : SV_DispatchGrid;
    uint sectionCount;
#if defined(TERRAIN_PAGE_TABLE) || defined(TERRAIN_BATCH_SLOTS)
    uint meshletCapacity;
    uint pageIndex;
    uint2 reserved;
#endif
};
struct TerrainRangeRecord {
    uint3 grid : SV_DispatchGrid;
    uint section;
#if defined(TERRAIN_PAGE_TABLE) || defined(TERRAIN_BATCH_SLOTS)
    uint sectionCount;
    uint meshletCapacity;
    uint pageIndex;
#endif
};
struct TerrainMeshletRecord {
    uint section;
    uint descriptor;
};

float3 terrainSectionBase(uint3 block) {
    return float3(asint(block) - TERRAIN_CAMERA_BLOCK) + TERRAIN_CAMERA_OFFSET;
}

// Each plane uses the same row-vector transform as the generated terrain vertex shader.
bool terrainOutsidePlane(float4 plane, float3 center, float3 extent) {
    float signedDistance = dot(plane.xyz, center) + plane.w;
    float support = dot(abs(plane.xyz), extent);
    float error = 1e-4 + 1e-5 * (dot(abs(plane.xyz), abs(center) + extent) + abs(plane.w));
    return signedDistance + support < -error;
}

bool terrainFrustum(float3 minimum, float3 maximum) {
    float3 center = (minimum + maximum) * 0.5;
    float3 extent = (maximum - minimum) * 0.5;
    float4x4 columns = transpose(mul(TERRAIN_MODEL_VIEW, TERRAIN_PROJECTION));
    float4 w = columns[3];
    return !(terrainOutsidePlane(w + columns[0], center, extent)
        || terrainOutsidePlane(w - columns[0], center, extent)
        || terrainOutsidePlane(w + columns[1], center, extent)
        || terrainOutsidePlane(w - columns[1], center, extent)
        || terrainOutsidePlane(w, center, extent));
}

#ifdef TERRAIN_HIZ
ByteAddressBuffer terrainDepth : register(t17);

bool terrainOccluded(float3 lo, float3 hi) {
    uint width = terrainDepth.Load(0);
    if (width == 0u) return false;
    uint2 size = uint2(width, terrainDepth.Load(4));
    uint pitch = terrainDepth.Load(8);
    float2 uvMin = 1.0, uvMax = 0.0;
    float nearest = 0.0;
    float4x4 transform = mul(TERRAIN_MODEL_VIEW, TERRAIN_PROJECTION);
    [unroll] for (uint i = 0; i < 8; ++i) {
        float3 p = float3(i & 1u ? hi.x : lo.x, i & 2u ? hi.y : lo.y, i & 4u ? hi.z : lo.z);
        float4 clip = mul(float4(p,1), transform);
        if (!all(isfinite(clip)) || clip.w <= 0.0001 || clip.z <= 0 || clip.z >= clip.w) return false;
        float3 ndc = clip.xyz / clip.w;
        float2 uv = ndc.xy * float2(0.5,-0.5) + 0.5;
        uvMin = min(uvMin, uv); uvMax = max(uvMax, uv);
        nearest = max(nearest, ndc.z);
    }
    if (any(uvMin < 0) || any(uvMax > 1)) return false;
    uint2 first = uint2(max(floor(uvMin * size) - 1.0, 0.0));
    uint2 last = min(uint2(ceil(uvMax * size) + 1.0), size - 1u);
    uint offset = 512u;
    while (any(last - first > 1u)) {
        offset += pitch * size.y;
        size = (size + 1u) / 2u;
        pitch = size.x * 4u;
        first >>= 1u; last >>= 1u;
    }
    float farthest = 1.0;
    [unroll] for (uint y = 0; y < 2; ++y) [unroll] for (uint x = 0; x < 2; ++x) {
        uint2 p = uint2(x ? last.x : first.x, y ? last.y : first.y);
        float z = asfloat(terrainDepth.Load(offset + p.y * pitch + p.x * 4u));
        if (!isfinite(z) || z < 0 || z > 1) return false;
        farthest = min(farthest, z);
    }
    return nearest + 0.00002 < farthest;
}
#else
bool terrainOccluded(float3 lo, float3 hi) { return false; }
#endif

uint prepareTerrainSection(uint section, ByteAddressBuffer candidates, RWByteAddressBuffer visibleWork) {
    uint candidate = section * 40u;
    uint4 stream = candidates.Load4(candidate);
    uint4 sectionData = candidates.Load4(candidate + 16u);
    visibleWork.Store4(32u + section * 32u, stream);
    visibleWork.Store4(48u + section * 32u, sectionData);
    if (stream.w != 0u && terrainCullEnabled != 0u && candidates.Load(candidate + 36u) != 0u) {
        float3 base = terrainSectionBase(sectionData.xyz);
        if (!terrainFrustum(base, base + 16.0) || terrainOccluded(base, base + 16.0)) return 0u;
    }
    return stream.w;
}

[Shader("node")]
[NodeLaunch("broadcasting")]
[NodeIsProgramEntry]
[NodeMaxDispatchGrid(65535, 1, 1)]
[NumThreads(64, 1, 1)]
void SectionEntry(DispatchNodeInputRecord<TerrainEntryRecord> input,
    uint section : SV_DispatchThreadID,
    [MaxRecords(64)] [NodeID("MeshletRange")] NodeOutput<TerrainRangeRecord> output) {
    uint count = 0u;
    TerrainEntryRecord entry = input.Get();
    if (section < entry.sectionCount) {
#ifdef TERRAIN_PAGE_TABLE
        uint pageIndex = entry.pageIndex;
        count = prepareTerrainSection(section, terrainPageInputs[NonUniformResourceIndex(pageIndex * 2u)],
            terrainPageVisibility[NonUniformResourceIndex(pageIndex)]);
#elif TERRAIN_BATCH_SLOTS > 1
        switch (entry.pageIndex) {
        case 1u: count = prepareTerrainSection(section, terrainCandidates1, terrainVisible1); break;
#if TERRAIN_BATCH_SLOTS > 2
        case 2u: count = prepareTerrainSection(section, terrainCandidates2, terrainVisible2); break;
#endif
#if TERRAIN_BATCH_SLOTS > 3
        case 3u: count = prepareTerrainSection(section, terrainCandidates3, terrainVisible3); break;
#endif
        default: count = prepareTerrainSection(section, terrainCandidates, terrainVisible); break;
        }
#else
        count = prepareTerrainSection(section, terrainCandidates, terrainVisible);
#endif
    }
    ThreadNodeOutputRecords<TerrainRangeRecord> records = output.GetThreadNodeOutputRecords(count != 0u ? 1 : 0);
    if (count != 0u) {
        records.Get().grid = uint3((count + 63u) / 64u, 1u, 1u);
        records.Get().section = section;
#if defined(TERRAIN_PAGE_TABLE) || defined(TERRAIN_BATCH_SLOTS)
        records.Get().sectionCount = entry.sectionCount;
        records.Get().meshletCapacity = entry.meshletCapacity;
        records.Get().pageIndex = entry.pageIndex;
#endif
    }
    records.OutputComplete();
}

bool terrainMeshletVisible(TerrainMeshletRecord meshlet, ByteAddressBuffer candidates, ByteAddressBuffer atlas) {
    uint2 bounds = atlas.Load2(meshlet.descriptor * 16u);
    uint directions = bounds.y >> 24u;
    bool bounded = (directions & 128u) == 0u;
    bool visible = true;
    if (terrainCullEnabled != 0u && bounded) {
        float3 base = terrainSectionBase(candidates.Load3(meshlet.section * 40u + 16u));
        float3 minimum = base + float3(bounds.x & 255u, (bounds.x >> 8u) & 255u,
            (bounds.x >> 16u) & 255u) / 15.9375;
        float3 maximum = base + float3(bounds.y & 255u, (bounds.y >> 8u) & 255u,
            (bounds.y >> 16u) & 255u) / 15.9375;
        uint visibleDirections = 0u;
        if (minimum.x < 1.0) visibleDirections |= 1u;
        if (maximum.x > -1.0) visibleDirections |= 2u;
        if (minimum.y < 1.0) visibleDirections |= 4u;
        if (maximum.y > -1.0) visibleDirections |= 8u;
        if (minimum.z < 1.0) visibleDirections |= 16u;
        if (maximum.z > -1.0) visibleDirections |= 32u;
        visible = TERRAIN_BACKFACE_CULL == 0 || (directions & 64u) != 0u
            || (directions & visibleDirections) != 0u;
        if (visible) visible = terrainFrustum(minimum, maximum) && !terrainOccluded(minimum, maximum);
    }
    return visible;
}

void appendTerrainMeshlets(TerrainRangeRecord page, uint dispatchThread, ByteAddressBuffer candidates,
    ByteAddressBuffer atlas, RWByteAddressBuffer visibleWork) {
    uint section = page.section;
#if defined(TERRAIN_PAGE_TABLE) || defined(TERRAIN_BATCH_SLOTS)
    uint capacity = page.meshletCapacity;
    uint sectionCount = page.sectionCount;
#else
    uint capacity = terrainCapacity;
    uint sectionCount = terrainSectionCount;
#endif
    uint2 range = candidates.Load2(section * 40u + 8u);
    TerrainMeshletRecord meshlet = {section, range.x + dispatchThread};
    bool visible = false;
    if (dispatchThread < range.y) visible = terrainMeshletVisible(meshlet, candidates, atlas);
    uint count = WaveActiveCountBits(visible);
    uint prefix = WavePrefixCountBits(visible);
    uint base = 0u;
    if (WaveIsFirstLane() && count != 0u) {
        visibleWork.InterlockedAdd(0u, count, base);
        if (base >= capacity || count > capacity - base) {
            uint ignored;
            visibleWork.InterlockedOr(4u, 1u, ignored);
        }
    }
    base = WaveReadLaneFirst(base);
    if (visible && base < capacity && prefix < capacity - base)
        visibleWork.Store2(32u + sectionCount * 32u + (base + prefix) * 8u,
            uint2(meshlet.descriptor, section));
}

[Shader("node")]
[NodeLaunch("broadcasting")]
[NodeMaxDispatchGrid(65535, 1, 1)]
[NumThreads(64, 1, 1)]
void MeshletRange(DispatchNodeInputRecord<TerrainRangeRecord> input, uint dispatchThread : SV_DispatchThreadID) {
    TerrainRangeRecord page = input.Get();
#ifdef TERRAIN_PAGE_TABLE
    uint pageIndex = page.pageIndex;
    appendTerrainMeshlets(page, dispatchThread, terrainPageInputs[NonUniformResourceIndex(pageIndex * 2u)],
        terrainPageInputs[NonUniformResourceIndex(pageIndex * 2u + 1u)],
        terrainPageVisibility[NonUniformResourceIndex(pageIndex)]);
#elif TERRAIN_BATCH_SLOTS > 1
    // The slot is common to the whole group, including every lane in the visibility prefix sum.
    switch (page.pageIndex) {
    case 1u: appendTerrainMeshlets(page, dispatchThread, terrainCandidates1, terrainAtlas1, terrainVisible1); break;
#if TERRAIN_BATCH_SLOTS > 2
    case 2u: appendTerrainMeshlets(page, dispatchThread, terrainCandidates2, terrainAtlas2, terrainVisible2); break;
#endif
#if TERRAIN_BATCH_SLOTS > 3
    case 3u: appendTerrainMeshlets(page, dispatchThread, terrainCandidates3, terrainAtlas3, terrainVisible3); break;
#endif
    default: appendTerrainMeshlets(page, dispatchThread, terrainCandidates, terrainAtlas, terrainVisible); break;
    }
#else
    appendTerrainMeshlets(page, dispatchThread, terrainCandidates, terrainAtlas, terrainVisible);
#endif
}

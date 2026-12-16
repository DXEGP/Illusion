#ifdef TERRAIN_PAGE_TABLE
#ifdef TERRAIN_DIRECT_HEAP
#ifndef TERRAIN_LAYER_INDIRECT
ByteAddressBuffer terrainPageMetadata : register(t18);

struct TerrainPageMeta {
    uint4 indices;
    uint4 offsets;
    uint4 lengths;
    uint sectionCount;
    uint meshletCapacity;
};

TerrainPageMeta loadTerrainPageMeta(uint pageIndex) {
    uint address = pageIndex * 56u;
    TerrainPageMeta page;
    page.indices = terrainPageMetadata.Load4(address);
    page.offsets = terrainPageMetadata.Load4(address + 16u);
    page.lengths = terrainPageMetadata.Load4(address + 32u);
    uint2 counts = terrainPageMetadata.Load2(address + 48u);
    page.sectionCount = counts.x;
    page.meshletCapacity = counts.y;
    return page;
}
#endif
#else
ByteAddressBuffer terrainPageInputs[] : register(t15, space1);
RWByteAddressBuffer terrainPageVisibility[] : register(u0, space1);
#ifdef TERRAIN_RESIDENT_REGIONS
static const uint terrainPageInputCount = 3u;
#else
static const uint terrainPageInputCount = 2u;
#endif
#endif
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
    uint firstSection;
    uint regionCount;
#endif
};
#ifdef TERRAIN_RESIDENT_REGIONS
struct TerrainRegionRecord {
    uint3 grid : SV_DispatchGrid;
    uint firstSection;
    uint sectionCount;
    uint meshletCapacity;
    uint pageIndex;
    uint groupCount;
    uint2 mask;
    uint fadeByteOffset;
};
#endif
struct TerrainRangeRecord {
    uint3 grid : SV_DispatchGrid;
    uint section;
    uint2 meshlets;
    float3 sectionBase;
#ifdef TERRAIN_LAYER_INDIRECT
    uint vertexBase;
#endif
#if defined(TERRAIN_PAGE_TABLE) || defined(TERRAIN_BATCH_SLOTS)
    uint sectionCount;
    uint meshletCapacity;
    uint pageIndex;
#endif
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
    // At floor(log2(span)) an unaligned interval may still touch three texels.
    uint2 span = last - first;
    uint level = firstbithigh(max(1u, max(span.x, span.y)));
    first >>= level;
    last >>= level;
    if (any(last - first > 1u)) {
        ++level;
        first >>= 1u;
        last >>= 1u;
    }
    uint2 mip = terrainDepth.Load2(16u + level * 8u);
    uint offset = mip.x;
    uint pitch = mip.y;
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

#ifndef TERRAIN_LAYER_INDIRECT
static const uint terrainInstanceStride = 32u;
#endif

uint prepareTerrainSection(out TerrainRangeRecord range, uint section, ByteAddressBuffer candidates, RWByteAddressBuffer visibleWork,
    uint visibility = 0u, uint candidateStart = 0u, uint visibleStart = 0u) {
    range = (TerrainRangeRecord)0;
    uint candidate = candidateStart + section * 40u;
    uint4 stream = candidates.Load4(candidate);
    uint4 sectionData = candidates.Load4(candidate + 16u);
#ifdef TERRAIN_RESIDENT_REGIONS
    sectionData.w = visibility;
#endif
    range.section = section;
    range.meshlets = stream.zw;
    range.sectionBase = terrainSectionBase(sectionData.xyz);
#ifdef TERRAIN_LAYER_INDIRECT
    range.vertexBase = stream.x;
#else
    visibleWork.Store4(visibleStart + 32u + section * 32u, stream);
    visibleWork.Store4(visibleStart + 48u + section * 32u, sectionData);
#endif
    if (stream.w != 0u && terrainCullEnabled != 0u && candidates.Load(candidate + 36u) != 0u) {
        float3 base = range.sectionBase;
        if (!terrainFrustum(base, base + 16.0) || terrainOccluded(base, base + 16.0)) return 0u;
    }
#ifdef TERRAIN_LAYER_INDIRECT
    if (stream.w != 0u)
        visibleWork.Store4(visibleStart + 32u + section * terrainInstanceStride, sectionData);
#endif
    return stream.w;
}

#ifdef TERRAIN_RESIDENT_REGIONS
[Shader("node")]
[NodeLaunch("broadcasting")]
[NodeIsProgramEntry]
[NodeMaxDispatchGrid(65535, 1, 1)]
[NumThreads(64, 1, 1)]
void SectionEntry(DispatchNodeInputRecord<TerrainEntryRecord> input, uint region : SV_DispatchThreadID,
    [MaxRecords(64)] [NodeID("SectionRange")] NodeOutput<TerrainRegionRecord> output) {
    TerrainEntryRecord entry = input.Get();
#ifdef TERRAIN_DIRECT_HEAP
    TerrainPageMeta slices = loadTerrainPageMeta(entry.pageIndex);
    entry.sectionCount = slices.sectionCount;
    entry.meshletCapacity = slices.meshletCapacity;
    const uint candidateStart = slices.offsets.x;
    const uint membershipStart = slices.offsets.z;
    const uint membershipBytes = slices.lengths.z;
#else
    const uint candidateStart = 0u;
    const uint membershipStart = 0u;
#endif
    TerrainRegionRecord work = {uint3(1u, 1u, 1u), 0u, entry.sectionCount, entry.meshletCapacity,
        entry.pageIndex, 0u, uint2(0u, 0u), 0u};
    bool visible = false;
    const uint fadeHeaderBytes = entry.regionCount * 12u;
    if (region < entry.regionCount
#ifdef TERRAIN_DIRECT_HEAP
        && fadeHeaderBytes <= membershipBytes
        && entry.sectionCount * 40u + (region + 1u) * 32u <= slices.lengths.x
        && 32u + entry.sectionCount * terrainInstanceStride + entry.meshletCapacity * 8u <= slices.lengths.w
#endif
    ) {
#ifdef TERRAIN_DIRECT_HEAP
        ByteAddressBuffer membership = ResourceDescriptorHeap[slices.indices.z];
#else
        const uint pageInput = entry.pageIndex * terrainPageInputCount;
        ByteAddressBuffer membership = terrainPageInputs[NonUniformResourceIndex(pageInput + 2u)];
#endif
        uint3 members = membership.Load3(membershipStart + region * 12u);
        if (any(members.xy != 0u)) {
#ifdef TERRAIN_DIRECT_HEAP
            ByteAddressBuffer candidates = ResourceDescriptorHeap[slices.indices.x];
#else
            ByteAddressBuffer candidates = terrainPageInputs[NonUniformResourceIndex(pageInput)];
#endif
            const uint regionOffset = candidateStart + entry.sectionCount * 40u + region * 32u;
            uint4 minimum = candidates.Load4(regionOffset);
            uint4 maximum = candidates.Load4(regionOffset + 16u);
            work.firstSection = minimum.w;
            work.groupCount = maximum.w & 0x7FFFFFFFu;
            work.mask = members.xy;
#ifndef TERRAIN_DIRECT_HEAP
            uint membershipBytes;
            membership.GetDimensions(membershipBytes);
#endif
            const uint fadeCount = (membershipBytes - fadeHeaderBytes) / 4u;
            const uint memberCount = countbits(work.mask.x) + countbits(work.mask.y);
            visible = work.firstSection < entry.sectionCount && work.groupCount <= 64u &&
                work.groupCount <= entry.sectionCount - work.firstSection && memberCount <= work.groupCount &&
                members.z <= fadeCount && memberCount <= fadeCount - members.z;
            if (visible) {
                work.fadeByteOffset = fadeHeaderBytes + members.z * 4u;
                if (terrainCullEnabled != 0u && (maximum.w & 0x80000000u) != 0u) {
                    float3 lo = terrainSectionBase(minimum.xyz);
                    float3 hi = terrainSectionBase(maximum.xyz) + 16.0;
                    visible = terrainFrustum(lo, hi) && !terrainOccluded(lo, hi);
                }
            }
        }
    }
    ThreadNodeOutputRecords<TerrainRegionRecord> records = output.GetThreadNodeOutputRecords(visible ? 1u : 0u);
    if (visible) records.Get() = work;
    records.OutputComplete();
}

[Shader("node")]
[NodeLaunch("broadcasting")]
[NodeMaxDispatchGrid(1, 1, 1)]
[NumThreads(64, 1, 1)]
void SectionRange(DispatchNodeInputRecord<TerrainRegionRecord> input, uint lane : SV_GroupIndex,
    [MaxRecords(64)] [NodeID("MeshletRange")] NodeOutput<TerrainRangeRecord> output) {
    TerrainRegionRecord entry = input.Get();
    uint section = entry.firstSection + lane;
#elif defined(TERRAIN_SPATIAL_REGIONS)
bool terrainRegionVisible(uint region, uint sectionCount, ByteAddressBuffer candidates) {
    uint offset = sectionCount * 40u + region * 32u;
    uint4 minimum = candidates.Load4(offset);
    if (minimum.w == 0u) return true;
    uint3 maximum = candidates.Load3(offset + 16u);
    return !terrainOccluded(terrainSectionBase(minimum.xyz), terrainSectionBase(maximum) + 16.0);
}

[Shader("node")]
[NodeLaunch("broadcasting")]
[NodeIsProgramEntry]
[NodeMaxDispatchGrid(1024, 1, 1)]
[NumThreads(64, 1, 1)]
void SectionEntry(DispatchNodeInputRecord<TerrainEntryRecord> input, uint region : SV_DispatchThreadID,
    [MaxRecords(64)] [NodeID("SectionRange")] NodeOutput<TerrainEntryRecord> output) {
    TerrainEntryRecord entry = input.Get();
    bool visible = false;
    if (region < (entry.sectionCount + 63u) / 64u) {
        visible = true;
        if (terrainCullEnabled != 0u) {
#ifdef TERRAIN_PAGE_TABLE
            visible = terrainRegionVisible(region, entry.sectionCount,
                terrainPageInputs[NonUniformResourceIndex(entry.pageIndex * terrainPageInputCount)]);
#elif TERRAIN_BATCH_SLOTS > 1
            switch (entry.pageIndex) {
            case 1u: visible = terrainRegionVisible(region, entry.sectionCount, terrainCandidates1); break;
#if TERRAIN_BATCH_SLOTS > 2
            case 2u: visible = terrainRegionVisible(region, entry.sectionCount, terrainCandidates2); break;
#endif
#if TERRAIN_BATCH_SLOTS > 3
            case 3u: visible = terrainRegionVisible(region, entry.sectionCount, terrainCandidates3); break;
#endif
            default: visible = terrainRegionVisible(region, entry.sectionCount, terrainCandidates); break;
            }
#else
            visible = terrainRegionVisible(region, entry.sectionCount, terrainCandidates);
#endif
        }
    }
    ThreadNodeOutputRecords<TerrainEntryRecord> records = output.GetThreadNodeOutputRecords(visible ? 1 : 0);
    if (visible) {
        entry.grid = uint3(1, 1, 1);
        entry.firstSection = region * 64u;
        records.Get() = entry;
    }
    records.OutputComplete();
}

[Shader("node")]
[NodeLaunch("broadcasting")]
[NodeMaxDispatchGrid(1, 1, 1)]
[NumThreads(64, 1, 1)]
void SectionRange(DispatchNodeInputRecord<TerrainEntryRecord> input, uint lane : SV_GroupIndex,
    [MaxRecords(64)] [NodeID("MeshletRange")] NodeOutput<TerrainRangeRecord> output) {
    TerrainEntryRecord entry = input.Get();
    uint section = entry.firstSection + lane;
#else
[Shader("node")]
[NodeLaunch("broadcasting")]
[NodeIsProgramEntry]
[NodeMaxDispatchGrid(65535, 1, 1)]
[NumThreads(64, 1, 1)]
void SectionEntry(DispatchNodeInputRecord<TerrainEntryRecord> input,
    uint section : SV_DispatchThreadID,
    [MaxRecords(64)] [NodeID("MeshletRange")] NodeOutput<TerrainRangeRecord> output) {
    TerrainEntryRecord entry = input.Get();
#endif
    TerrainRangeRecord range = (TerrainRangeRecord)0;
    uint count = 0u;
#ifdef TERRAIN_RESIDENT_REGIONS
    uint mask = lane < 32u ? entry.mask.x : entry.mask.y;
    uint bit = 1u << (lane & 31u);
    if (lane < entry.groupCount && (mask & bit) != 0u) {
#ifdef TERRAIN_DIRECT_HEAP
        TerrainPageMeta slices = loadTerrainPageMeta(entry.pageIndex);
        ByteAddressBuffer membership = ResourceDescriptorHeap[slices.indices.z];
        ByteAddressBuffer candidates = ResourceDescriptorHeap[slices.indices.x];
        RWByteAddressBuffer visibleWork = ResourceDescriptorHeap[slices.indices.w];
        const uint candidateStart = slices.offsets.x;
        const uint membershipStart = slices.offsets.z;
        const uint visibleStart = slices.offsets.w;
#else
        const uint pageInput = entry.pageIndex * terrainPageInputCount;
        ByteAddressBuffer membership = terrainPageInputs[NonUniformResourceIndex(pageInput + 2u)];
        ByteAddressBuffer candidates = terrainPageInputs[NonUniformResourceIndex(pageInput)];
        RWByteAddressBuffer visibleWork = terrainPageVisibility[NonUniformResourceIndex(entry.pageIndex)];
        const uint candidateStart = 0u;
        const uint membershipStart = 0u;
        const uint visibleStart = 0u;
#endif
        uint rank = countbits(mask & (bit - 1u)) + (lane < 32u ? 0u : countbits(entry.mask.x));
        uint fade = membership.Load(membershipStart + entry.fadeByteOffset + rank * 4u);
        count = prepareTerrainSection(range, section, candidates, visibleWork, fade, candidateStart, visibleStart);
    }
#else
    if (section < entry.sectionCount) {
#ifdef TERRAIN_PAGE_TABLE
        uint pageIndex = entry.pageIndex;
        count = prepareTerrainSection(range, section, terrainPageInputs[NonUniformResourceIndex(pageIndex * terrainPageInputCount)],
            terrainPageVisibility[NonUniformResourceIndex(pageIndex)]);
#elif TERRAIN_BATCH_SLOTS > 1
        switch (entry.pageIndex) {
        case 1u: count = prepareTerrainSection(range, section, terrainCandidates1, terrainVisible1); break;
#if TERRAIN_BATCH_SLOTS > 2
        case 2u: count = prepareTerrainSection(range, section, terrainCandidates2, terrainVisible2); break;
#endif
#if TERRAIN_BATCH_SLOTS > 3
        case 3u: count = prepareTerrainSection(range, section, terrainCandidates3, terrainVisible3); break;
#endif
        default: count = prepareTerrainSection(range, section, terrainCandidates, terrainVisible); break;
        }
#else
        count = prepareTerrainSection(range, section, terrainCandidates, terrainVisible);
#endif
    }
#endif
    ThreadNodeOutputRecords<TerrainRangeRecord> records = output.GetThreadNodeOutputRecords(count != 0u ? 1 : 0);
    if (count != 0u) {
        range.grid = uint3((count + 63u) / 64u, 1u, 1u);
#if defined(TERRAIN_PAGE_TABLE) || defined(TERRAIN_BATCH_SLOTS)
        range.sectionCount = entry.sectionCount;
        range.meshletCapacity = entry.meshletCapacity;
        range.pageIndex = entry.pageIndex;
#endif
        records.Get() = range;
    }
    records.OutputComplete();
}

bool terrainMeshletVisible(float3 base, uint2 bounds) {
    uint directions = bounds.y >> 24u;
    bool bounded = (directions & 128u) == 0u;
    bool visible = true;
    if (terrainCullEnabled != 0u && bounded) {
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

void appendTerrainMeshlets(TerrainRangeRecord page, uint dispatchThread,
    ByteAddressBuffer atlas, RWByteAddressBuffer visibleWork, uint atlasStart = 0u,
    uint visibleStart = 0u, uint atlasCount = 0xFFFFFFFFu) {
    uint section = page.section;
#if defined(TERRAIN_PAGE_TABLE) || defined(TERRAIN_BATCH_SLOTS)
    uint capacity = page.meshletCapacity;
    uint sectionCount = page.sectionCount;
#else
    uint capacity = terrainCapacity;
    uint sectionCount = terrainSectionCount;
#endif
    uint2 range = page.meshlets;
    uint2 work = uint2(range.x + dispatchThread, section);
    bool visible = false;
    if (dispatchThread < range.y && range.x < atlasCount && dispatchThread < atlasCount - range.x) {
        uint address = atlasStart + work.x * 16u;
#ifdef TERRAIN_LAYER_INDIRECT
        uint3 descriptor = atlas.Load3(address);
        visible = terrainMeshletVisible(page.sectionBase, descriptor.xy) &&
            descriptor.z <= 0xffffffffu - page.vertexBase && section <= terrainSectionMask;
        work = uint2(page.vertexBase + descriptor.z, section | (descriptor.x & ~terrainSectionMask));
#else
        visible = terrainMeshletVisible(page.sectionBase, atlas.Load2(address));
#endif
    }
    uint count = WaveActiveCountBits(visible);
    uint prefix = WavePrefixCountBits(visible);
    uint base = 0u;
    if (WaveIsFirstLane() && count != 0u) {
        visibleWork.InterlockedAdd(visibleStart, count, base);
        if (base >= capacity || count > capacity - base) {
            uint ignored;
            visibleWork.InterlockedOr(visibleStart + 4u, 1u, ignored);
        }
    }
    base = WaveReadLaneFirst(base);
    if (visible && base < capacity && prefix < capacity - base)
        visibleWork.Store2(visibleStart + 32u + sectionCount * terrainInstanceStride + (base + prefix) * 8u, work);
}

[Shader("node")]
[NodeLaunch("broadcasting")]
[NodeMaxDispatchGrid(65535, 1, 1)]
[NumThreads(64, 1, 1)]
void MeshletRange(DispatchNodeInputRecord<TerrainRangeRecord> input, uint dispatchThread : SV_DispatchThreadID) {
    TerrainRangeRecord page = input.Get();
#ifdef TERRAIN_DIRECT_HEAP
    TerrainPageMeta slices = loadTerrainPageMeta(page.pageIndex);
    ByteAddressBuffer atlas = ResourceDescriptorHeap[slices.indices.y];
    RWByteAddressBuffer visibleWork = ResourceDescriptorHeap[slices.indices.w];
    appendTerrainMeshlets(page, dispatchThread, atlas, visibleWork, slices.offsets.y,
        slices.offsets.w, slices.lengths.y / 16u);
#elif defined(TERRAIN_PAGE_TABLE)
    uint pageIndex = page.pageIndex;
    uint pageInput = pageIndex * terrainPageInputCount;
    appendTerrainMeshlets(page, dispatchThread, terrainPageInputs[NonUniformResourceIndex(pageInput + 1u)],
        terrainPageVisibility[NonUniformResourceIndex(pageIndex)]);
#elif TERRAIN_BATCH_SLOTS > 1
    // The slot is common to the whole group, including every lane in the visibility prefix sum.
    switch (page.pageIndex) {
    case 1u: appendTerrainMeshlets(page, dispatchThread, terrainAtlas1, terrainVisible1); break;
#if TERRAIN_BATCH_SLOTS > 2
    case 2u: appendTerrainMeshlets(page, dispatchThread, terrainAtlas2, terrainVisible2); break;
#endif
#if TERRAIN_BATCH_SLOTS > 3
    case 3u: appendTerrainMeshlets(page, dispatchThread, terrainAtlas3, terrainVisible3); break;
#endif
    default: appendTerrainMeshlets(page, dispatchThread, terrainAtlas, terrainVisible); break;
    }
#else
    appendTerrainMeshlets(page, dispatchThread, terrainAtlas, terrainVisible);
#endif
}

ByteAddressBuffer terrainPageMetadata : register(t18);

struct TerrainPageMeta {
    uint4 indices;
    uint4 offsets;
    uint4 lengths;
    uint sectionCount;
    uint meshletCapacity;
    uint vertexSrv;
    uint vertexOffset;
    uint vertexBytes;
    uint visibleSrv;
};

TerrainPageMeta loadTerrainPageMeta(uint pageIndex) {
    uint address = pageIndex * 72u;
    TerrainPageMeta page;
    page.indices = terrainPageMetadata.Load4(address);
    page.offsets = terrainPageMetadata.Load4(address + 16u);
    page.lengths = terrainPageMetadata.Load4(address + 32u);
    uint4 geometry = terrainPageMetadata.Load4(address + 48u);
    page.sectionCount = geometry.x;
    page.meshletCapacity = geometry.y;
    page.vertexSrv = geometry.z;
    page.vertexOffset = geometry.w;
    uint2 buffers = terrainPageMetadata.Load2(address + 64u);
    page.vertexBytes = buffers.x;
    page.visibleSrv = buffers.y;
    return page;
}

// Each page has at most 65535 * 64 sections. Keep the work item at eight bytes.
static const uint terrainSectionMask = 0x00ffffffu;
static const uint terrainInstanceStride = 16u;
static const uint terrainQuadShift = 24u;

// One dispatch covers at most 16383 rows of 256 groups. The 2 GiB page limit needs at most 65 slices.
static const uint terrainMeshletsPerCommand = 4194048u;
static const uint terrainSliceShift = 22u;
static const uint terrainSliceCountMask = (1u << terrainSliceShift) - 1u;

uint terrainVisibleBase(uint sliceAndCount) {
    return (sliceAndCount >> terrainSliceShift) * terrainMeshletsPerCommand;
}

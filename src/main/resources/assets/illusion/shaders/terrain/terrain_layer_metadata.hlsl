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

cbuffer Slice : register(b9) { uint pageId; uint sliceAndCount; };
struct Vertex { float4 position : SV_Position; };
[numthreads(1,1,1)] [outputtopology("triangle")]
void main(out vertices Vertex verticesOut[3], out indices uint3 triangles[1]) {
    TerrainPageMeta meta = loadTerrainPageMeta(pageId);
    ByteAddressBuffer vertices = ResourceDescriptorHeap[meta.vertexSrv];
    uint position = vertices.Load(meta.vertexOffset);
    float left = float(position) * 0.5 - 1.0;
    bool occluded = position == 3u;
    ByteAddressBuffer visible = ResourceDescriptorHeap[meta.visibleSrv];
    uint count = visible.Load(meta.offsets.w);
    uint sections = meta.offsets.w + 32u;
    uint expectedCount = occluded ? 6u : (pageId == 0u ? 8u : 3u);
    bool valid = count == expectedCount && count <= meta.meshletCapacity &&
        terrainVisibleBase(sliceAndCount) == 0u && (sliceAndCount & terrainSliceCountMask) == count;
    uint3 seen = 0u;
    for (uint i = 0u; i < min(count, 8u); ++i) {
        uint2 work = visible.Load2(sections + meta.sectionCount * terrainInstanceStride + i * 8u);
        uint section = work.y & terrainSectionMask;
        if (section >= meta.sectionCount || section >= 70u) {
            valid = false;
            break;
        }
        seen[section / 32u] |= 1u << (section % 32u);
        uint fade = visible.Load(sections + section * terrainInstanceStride + 12u);
        valid = valid && work.x == 100u + 5u * section && (work.y >> terrainQuadShift) == 1u + section % 64u &&
            fade == asuint(0.125 + float(section) / 128.0 + float(pageId) * 0.125);
    }
    uint3 expected = pageId == 0u ? uint3(0x108u, 0xcu, occluded ? 0x24u : 0x3cu) : uint3(0x4002u, 0x100u, 0u);
    valid = valid && all(seen == expected);
    SetMeshOutputCounts(valid ? 3u : 0u, valid ? 1u : 0u);
    if (!valid) return;
    verticesOut[0].position = float4(left,-1,0.5,1);
    verticesOut[1].position = float4(left,1,0.5,1);
    verticesOut[2].position = float4(left+0.5,0,0.5,1);
    triangles[0] = uint3(0,1,2);
}

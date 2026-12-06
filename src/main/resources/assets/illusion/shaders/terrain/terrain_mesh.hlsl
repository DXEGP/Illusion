#define MESHLET_AMPLIFICATION @AMPLIFICATION@
#define MESHLET_VISIBLE_WORK @VISIBLE_WORK@
#define MESHLET_LAYER_INDIRECT @LAYER_INDIRECT@
#define MESHLET_VRS @VRS@
#define MESHLET_ROW_WIDTH @ROW_WIDTH@u

// ===== meshlet 包装：静态表 16 B/条，动态 work 表 8 B/条 =====
struct MeshletDesc {
    uint packedMin;          // R8 minXYZ + quadCount<<24
    uint packedMax;          // R8 maxXYZ + directionMask<<24（AS 用，MS 不读）
    uint sectionId;
    uint localVertexOffset;  // 段内顶点号（= firstQuad * 4）
};
// 26.3 的逐段数据（slot1 CHUNK_DATA_INSTANCED 的内容）由 CPU 抄进段表，MS 不必再绑 slot1。
struct SectionDesc {
    uint vertexBase;         // 该段在全局顶点池里的起始顶点号
    uint quadBase;           // 保留：全局 quad 起始（调试/分桶用）
    uint meshletBase;        // 该段在 meshlet 表里的起始下标
    uint meshletCount;
    int  chunkX;
    int  chunkY;
    int  chunkZ;
    float visibility;
};
#if MESHLET_LAYER_INDIRECT
@LAYER_METADATA@
cbuffer TerrainDrawSlice : register(b9) { uint gPageIndex; uint gVisibleBase; };
#else
ByteAddressBuffer gSections : register(t15, space0);
ByteAddressBuffer gMeshlets : register(t16, space0);
ByteAddressBuffer meshVertices : register(t14, space0);
#if MESHLET_VISIBLE_WORK
cbuffer TerrainDrawSlice : register(b9) { uint gVisibleBase; };
#endif
#endif
cbuffer MeshletGlobals : register(b8, space0) {
    uint gMeshletCount;
    uint gCullEnabled;
    uint gSectionCount;
    uint gMeshletGlobalsPad2;
    // 逐图元着色率的三档距离带（相机相对、单位方块）：x = 近带外沿（d < x ⇒ 1X1），
    // y = 中带外沿（x <= d < y ⇒ 1X2），更远 ⇒ 2X2；w = 1 启用（0 时恒 1X1，等价于不写语义）。
    float4 gVrsBand;
};

SectionDesc loadSection(ByteAddressBuffer sections, uint base, uint id) {
    uint b = base + id * 32u;
    uint4 stream = sections.Load4(b);
    uint4 instance = sections.Load4(b + 16u);
    SectionDesc s;
    s.vertexBase = stream.x;
    s.quadBase = stream.y;
    s.meshletBase = stream.z;
    s.meshletCount = stream.w;
    s.chunkX = asint(instance.x);
    s.chunkY = asint(instance.y);
    s.chunkZ = asint(instance.z);
    s.visibility = asfloat(instance.w);
    return s;
}
MeshletDesc loadMeshletDescriptor(ByteAddressBuffer atlas, uint base, uint descriptor, uint section) {
    uint3 words = atlas.Load3(base + descriptor * 16u);
    MeshletDesc m;
    m.packedMin = words.x;
    m.packedMax = words.y;
    m.sectionId = section;
    m.localVertexOffset = words.z;
    return m;
}
#if !MESHLET_LAYER_INDIRECT
MeshletDesc loadMeshlet(uint id) {
    uint2 work = gSections.Load2(gSectionCount * 32u + id * 8u + MESHLET_VISIBLE_WORK * 32u);
    return loadMeshletDescriptor(gMeshlets, 0u, work.x, work.y);
}
#endif
float4 meshReadUNorm8(uint w) {
    return float4(w & 255u, (w >> 8) & 255u, (w >> 16) & 255u, (w >> 24) & 255u) / 255.0;
}
uint4 meshReadUInt8(uint w) {
    return uint4(w & 255u, (w >> 8) & 255u, (w >> 16) & 255u, (w >> 24) & 255u);
}
float3 compactPosition(ByteAddressBuffer vertices, uint address) {
    uint2 bits = vertices.Load2(address);
    uint3 shifts = uint3(0, 10, 20);
    uint3 high = (bits.x >> shifts) & 1023u;
    uint3 low = (bits.y >> shifts) & 1023u;
    return float3((high << 10) | low) / 32768.0 - 8.0;
}
float2 compactUV(uint bits) {
    uint2 packed = uint2(bits, bits >> 16);
    int2 bias = 1 - 2 * int2((packed >> 15) & 1u);
    return float2(int2(packed & 32767u) - bias) / 32768.0;
}
#define TERRAIN_INPUT_Position compactPosition(vertices, address)
#define TERRAIN_INPUT_Color meshReadUNorm8(vertices.Load(address + 8u))
#define TERRAIN_INPUT_UV0 compactUV(vertices.Load(address + 12u))
#define TERRAIN_INPUT_UV2 (int2(meshReadUInt8(vertices.Load(address + 16u)).xy) - 8)
#define TERRAIN_INPUT_ChunkPosition int3(s.chunkX, s.chunkY, s.chunkZ)
#define TERRAIN_INPUT_ChunkVisibility s.visibility

D3D12VertexInput loadTerrainVertex(ByteAddressBuffer vertices, SectionDesc s, uint address) {
    D3D12VertexInput vin = (D3D12VertexInput)0;
@DECODE_FIELDS@
    return vin;
}

#if MESHLET_AMPLIFICATION
// ===== amplification shader（6 向背面 + 视锥）：见 docs/mesh&vrs/README.md §2.5 =====
// 一个线程看一个 meshlet；存活的组号压缩进 128 B payload（32 槽 = 组大小），再整组 DispatchMesh。
// 两个 Array 用 groupshared 汇总，DispatchMesh 只由 0 号线程以外也必须同值调用 —— 这里在
// GroupMemoryBarrierWithGroupSync 之后所有线程读同一个 gPayloadCount，控制流统一。
struct MeshPayload { uint slot[32]; };
groupshared MeshPayload gPayload;
groupshared uint gPayloadCount;

[numthreads(32, 1, 1)]
void as_main(uint3 gid : SV_GroupID, uint3 tid : SV_GroupThreadID)
{
    if (tid.x == 0u) { gPayloadCount = 0u; }
    GroupMemoryBarrierWithGroupSync();

    uint local = (gid.x + gid.y * MESHLET_ROW_WIDTH) * 32u + tid.x;
    bool visible = false;
    // gCullEnabled=0 时全放行（仍走 payload 压缩，只跳过两级剔除）。
    bool cullOn = gCullEnabled != 0u;
    if (local < gMeshletCount) {
        MeshletDesc m = loadMeshlet(local);
        SectionDesc s = loadSection(gSections, 0u, m.sectionId);
        uint dirMask = (m.packedMax >> 24) & 0xFFu;
        bool bounded = (dirMask & 128u) == 0u;
        float3 localMin = float3(m.packedMin & 0xFFu, (m.packedMin >> 8) & 0xFFu,
                                 (m.packedMin >> 16) & 0xFFu) / 15.9375;
        float3 localMax = float3(m.packedMax & 0xFFu, (m.packedMax >> 8) & 0xFFu,
                                 (m.packedMax >> 16) & 0xFFu) / 15.9375;
        // 相机相对坐标：段的方块坐标 - CameraBlockPos + 局部 AABB + CameraOffset。
        float3 base = (float3(s.chunkX, s.chunkY, s.chunkZ) - float3(@CAMERA_BLOCK@))
                    + @CAMERA_OFFSET@;
        float3 mn = base + localMin;
        float3 mx = base + localMax;

        // 1) 6 向背面：相机在原点附近，AABB 落在哪个半空间就只可能看到对应朝向的面；留 1 方块
        //    余量抵消 CameraOffset 的小数部分。**bit 6（DIR_NON_AXIS）必须单独放行**：交叉模型
        //    （矮草、花）与斜面只置 DIR_NON_AXIS；不放行则平原草/花整片消失。
        const uint DIR_NON_AXIS = 64u;  // = D3D12MeshletBuilder.DIR_NON_AXIS (1 shl 6)
        uint visibleDirs = 0u;
        if (mn.x < 1.0) { visibleDirs |= 1u; }
        if (mx.x > -1.0) { visibleDirs |= 2u; }
        if (mn.y < 1.0) { visibleDirs |= 4u; }
        if (mx.y > -1.0) { visibleDirs |= 8u; }
        if (mn.z < 1.0) { visibleDirs |= 16u; }
        if (mx.z > -1.0) { visibleDirs |= 32u; }
        visible = !cullOn || !@BACKFACE_CULL@ || !bounded || ((dirMask & DIR_NON_AXIS) != 0u) || ((dirMask & visibleDirs) != 0u);

        // 2) 视锥：中心点进视空间再进裁剪空间，半径按投影的**列向量**换算。reversed-Z（近=1、远=0），
        //    JOML 的 m23 恒为 -1 ⇒ `clip.w = -z_view`，相机前方为**正**：W 只能取 clip.w，写成
        //    -clip.w 会把 64 格以外全部剔掉（§2.5.4）。
        if (visible && cullOn && bounded) {
            float3 centerRel = (mn + mx) * 0.5f;
            float radius = length((mx - mn) * 0.5f);
            float4 viewPos = mul(float4(centerRel, 1.0), @MODEL_VIEW@);
            float4 clip = mul(viewPos, @PROJECTION@);
            float4 p0 = @PROJECTION@[0];
            float4 p1 = @PROJECTION@[1];
            float4 p3 = @PROJECTION@[3];
            float W = clip.w;
            // 平面函数与它的梯度必须配对：`clip.x + W` 的梯度是 col0 + col3，`W - clip.x` 是 col3 - col0。
            // 透视下 col0.xyz ⟂ col3.xyz，两者模长相同，但按对应关系写死才不会被将来的投影改动坑到。
            float rL = radius * length(p0.xyz + p3.xyz);
            float rR = radius * length(p0.xyz - p3.xyz);
            float rB = radius * length(p1.xyz + p3.xyz);
            float rT = radius * length(p1.xyz - p3.xyz);
            float rN = radius * length(p3.xyz);
            // 余量 64：允许相机后方 64 格以内（meshlet 半径 ≤ ~14）；调到 8 会剔掉地平线远 meshlet。
            const float slack = 64.0;
            visible = (clip.x + W >= -rL - slack) && (W - clip.x >= -rR - slack)
                   && (clip.y + W >= -rB - slack) && (W - clip.y >= -rT - slack)
                   && (W >= -rN - slack);
        }
    }
    if (visible) {
        uint at;
        InterlockedAdd(gPayloadCount, 1u, at);
        gPayload.slot[at] = local;
    }
    GroupMemoryBarrierWithGroupSync();
    DispatchMesh(gPayloadCount, 1u, 1u, gPayload);
}
#endif
#if MESHLET_VRS
struct D3D12MeshPrimitive { uint shadingRate : SV_ShadingRate; };
#endif
// 线程组 = 一个 meshlet：前 quadCount*4 线程各解一个顶点，前 quadCount 线程算术写出一个 quad 的两个三角形；不读索引，带 AS 时 meshlet 号来自 payload。
[numthreads(@THREADS@, 1, 1)]
[outputtopology("triangle")]
void ms_main(uint3 gid : SV_GroupID, uint3 tid : SV_GroupThreadID,
#if MESHLET_AMPLIFICATION
             in payload MeshPayload payload,
#endif
             out vertices D3D12VertexOutput verts[@MAX_VERTICES@],
#if MESHLET_VRS
             out primitives D3D12MeshPrimitive prims[@MAX_PRIMITIVES@],
#endif
             out indices uint3 tris[@MAX_PRIMITIVES@])
{
#if MESHLET_VISIBLE_WORK
    uint meshletId = gVisibleBase + gid.x + gid.y * MESHLET_ROW_WIDTH;
#elif MESHLET_AMPLIFICATION
    uint meshletId = payload.slot[gid.x];
#else
    uint meshletId = gid.x + gid.y * MESHLET_ROW_WIDTH;
#endif
    MeshletDesc m = (MeshletDesc)0;
    SectionDesc s = (SectionDesc)0;
    uint quadCount = 0u;
#if MESHLET_LAYER_INDIRECT
    TerrainPageMeta page = loadTerrainPageMeta(gPageIndex);
    ByteAddressBuffer visible = ResourceDescriptorHeap[page.visibleSrv];
    ByteAddressBuffer atlas = ResourceDescriptorHeap[page.indices.y];
    ByteAddressBuffer vertices = ResourceDescriptorHeap[page.vertexSrv];
    uint vertexBase = page.vertexOffset;
    if (meshletId < min(visible.Load(page.offsets.w), page.meshletCapacity)) {
        uint sectionBase = page.offsets.w + 32u;
        uint2 work = visible.Load2(sectionBase + page.sectionCount * 32u + meshletId * 8u);
        if (work.y < page.sectionCount && work.x < page.lengths.y / 16u) {
            m = loadMeshletDescriptor(atlas, page.offsets.y, work.x, work.y);
            s = loadSection(visible, sectionBase, m.sectionId);
            uint vertexCapacity = page.vertexBytes / @STRIDE@u;
            if (s.vertexBase <= vertexCapacity && m.localVertexOffset <= vertexCapacity - s.vertexBase) {
                uint available = vertexCapacity - s.vertexBase - m.localVertexOffset;
                uint candidateQuads = m.packedMin >> 24u;
                if (candidateQuads <= @QUADS@u && candidateQuads <= available / 4u)
                    quadCount = candidateQuads;
            }
        }
    }
#else
    ByteAddressBuffer vertices = meshVertices;
    uint vertexBase = 0u;
#if MESHLET_VISIBLE_WORK
    uint meshletCount = gSections.Load(0u);
#else
    uint meshletCount = gMeshletCount;
#endif
    if (meshletId < meshletCount) {
        m = loadMeshlet(meshletId);
        s = loadSection(gSections, MESHLET_VISIBLE_WORK * 32u, m.sectionId);
        quadCount = m.packedMin >> 24u;
    }
#endif
    uint vertexCount = quadCount * 4u;
    uint primCount = quadCount * 2u;
    // 必须在统一控制流里调用（所有线程同一个值）。
    SetMeshOutputCounts(vertexCount, primCount);
    if (quadCount == 0u) return;
#if MESHLET_VRS
    // 按"段的盒子"而不是"meshlet 的盒子"定档：同段跨阈值会同屏出现 1X2/2X2，TAA 夹紧后细碎闪烁。
    float3 vrsBase = (float3(s.chunkX, s.chunkY, s.chunkZ) - float3(@CAMERA_BLOCK@))
                   + @CAMERA_OFFSET@;
    float3 vrsMin = vrsBase;
    float3 vrsMax = vrsBase + float3(16.0, 16.0, 16.0);
    // 用 AABB 的"近点"而不是中心：大块近处地形的中心可能很远，但它就在脚边。
    float vrsDistance = max(0.0, length((vrsMin + vrsMax) * 0.5) - length((vrsMax - vrsMin) * 0.5));
    uint primRate = 0u;  // 1X1
    if (gVrsBand.w > 0.5) {
        // 远带速率由 CPU 给（gVrsBand.z）：1 = 1X2，5 = 2X2；"关掉 2X2"只需把这里换成 1。
        uint farRate = (uint)(gVrsBand.z + 0.5);
        primRate = vrsDistance < gVrsBand.x ? 0u : (vrsDistance < gVrsBand.y ? 1u : farRate);
    }
#endif
    uint vid = tid.x;
    for (uint outputVertex = vid; outputVertex < vertexCount; outputVertex += @THREADS@u) {
        uint vertexIndex = s.vertexBase + m.localVertexOffset + outputVertex;
        D3D12VertexInput vin = loadTerrainVertex(vertices, s,
             vertexBase + vertexIndex * @STRIDE@u);
        verts[outputVertex] = vs_main(vin);
    }

    // 算术索引：MC 的每个 quad 固定 4 个顶点、绕序 (0,1,2) / (0,2,3)。
    if (vid < quadCount) {
        uint baseV = vid * 4u;
        tris[vid * 2u] = uint3(baseV, baseV + 1u, baseV + 2u);
        tris[vid * 2u + 1u] = uint3(baseV, baseV + 2u, baseV + 3u);
#if MESHLET_VRS
        prims[vid * 2u].shadingRate = primRate;
        prims[vid * 2u + 1u].shadingRate = primRate;
#endif
    }
}

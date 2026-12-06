cbuffer Slice : register(b9) { uint pageId; uint visibleBase; };
struct Vertex { float4 position : SV_Position; };
[numthreads(1,1,1)] [outputtopology("triangle")]
void main(out vertices Vertex verticesOut[3], out indices uint3 triangles[1]) {
    TerrainPageMeta meta = loadTerrainPageMeta(pageId);
    ByteAddressBuffer vertices = ResourceDescriptorHeap[meta.vertexSrv];
    float left = float(vertices.Load(meta.vertexOffset)) * 0.5 - 1.0;
    SetMeshOutputCounts(3,1);
    verticesOut[0].position = float4(left,-1,0.5,1);
    verticesOut[1].position = float4(left,1,0.5,1);
    verticesOut[2].position = float4(left+0.5,0,0.5,1);
    triangles[0] = uint3(0,1,2);
}

struct VsOut {
    float4 position : SV_Position;
};

VsOut main(uint vertexId : SV_VertexID) {
    VsOut output;
    float2 uv = float2((vertexId << 1) & 2, vertexId & 2);
    output.position = float4(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0, 0.0, 1.0);
    return output;
}

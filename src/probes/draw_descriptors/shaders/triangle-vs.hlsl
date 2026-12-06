float4 main(uint vertex : SV_VertexID) : SV_Position {
    return float4(vertex == 1u ? 3.0f : -1.0f, vertex == 2u ? -3.0f : 1.0f, 0.5f, 1.0f);
}

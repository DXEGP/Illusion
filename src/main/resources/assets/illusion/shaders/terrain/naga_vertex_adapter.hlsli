struct D3D12VertexInput {
@INPUT_FIELDS@
};
typedef @OUTPUT_TYPE@ D3D12VertexOutput;
D3D12VertexOutput vs_main(D3D12VertexInput input) {
    return dxrVertexMain(@ARGUMENTS@);
}

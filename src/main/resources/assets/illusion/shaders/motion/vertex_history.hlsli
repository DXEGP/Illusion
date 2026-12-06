uint vertexId = @VERTEX_ID@;
if (DXRMRasterHistory.z != 0 && vertexId >= DXRMRasterHistory.x &&
    vertexId - DXRMRasterHistory.x < DXRMRasterHistory.y) {
    float4 previous = DXRMRasterHistoryBuffer[vertexId - DXRMRasterHistory.x];
    if (previous.w > 0.5 && all(isfinite(previous.xyz))) {
        output.DXRMRasterPreviousClip = mul(DXRMRasterPreviousViewProjection, float4(previous.xyz, 1.0));
        output.DXRMRasterPreviousClip.y *= DXRMRasterJitter.z;
        output.DXRMRasterHistoryValid = 1.0;
    }
}

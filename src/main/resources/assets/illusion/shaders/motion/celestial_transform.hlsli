if (DXRMRasterHistory.z != 0 && all(isfinite(@POSITION@))) {
    output.DXRMRasterPreviousClip = mul(DXRMRasterPreviousViewProjection, float4(@POSITION@, 1.0));
    output.DXRMRasterPreviousClip.y *= DXRMRasterJitter.z;
    output.DXRMRasterHistoryValid = 1.0;
}

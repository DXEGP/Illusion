struct DXRMRasterFragmentInput {
    @INPUT_FIELDS@
    float4 DXRMRasterPreviousClip : LOC@PREVIOUS_LOCATION@;
    noperspective float DXRMRasterHistoryValid : LOC@VALID_LOCATION@;
};
struct DXRMRasterFragmentOutput {
    @OUTPUT_FIELDS@
    float4 DXRMRasterMotion : SV_Target@MOTION_TARGET@;
};
DXRMRasterFragmentOutput main(@ARGUMENTS@) {
    @INITIALIZATION@
    @RESULT_TYPE@ original = DXRMRasterOriginalMain(@CALL_ARGUMENTS@);
    DXRMRasterFragmentOutput output = (DXRMRasterFragmentOutput)0;
    @COPIES@
    @SURFACE_MOTION@
    if (replaces && @RETAIN_INPUTS@ && DXRMRasterInput.DXRMRasterHistoryValid >= 1.0 && all(isfinite(@MOTION_INPUT@)) &&
        @MOTION_INPUT@.w > 0.0001 && isfinite(depth)) {
        float2 previousNdc = @MOTION_INPUT@.xy / @MOTION_INPUT@.w;
        float2 previousUv = float2(previousNdc.x * 0.5 + 0.5, 0.5 - previousNdc.y * 0.5);
        float2 motion = previousUv * DXRMRasterViewport.zw + DXRMRasterViewport.xy - @PIXEL_POSITION@.xy;
        motion += float2(DXRMRasterJitter.x, -DXRMRasterJitter.y);
        if (all(isfinite(motion)) && all(abs(motion) <= 65504.0)) {
            output.DXRMRasterMotion = float4(motion, @VALID_DEPTH@, 1.0);
        }
    }
    return output;
}

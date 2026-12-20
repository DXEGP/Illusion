Buffer<float4> DXRMRasterHistoryBuffer : register(t@HISTORY_BINDING@, space0);
struct DXRMRasterVertexOutput {
    @FIELDS@
    float4 DXRMRasterPreviousClip : LOC@PREVIOUS_LOCATION@;
    noperspective float DXRMRasterHistoryValid : LOC@VALID_LOCATION@;
};
DXRMRasterVertexOutput main(@ARGUMENTS@) {
    @RESULT_TYPE@ original = DXRMRasterOriginalMain(@CALL_ARGUMENTS@);
    DXRMRasterVertexOutput output = (DXRMRasterVertexOutput)0;
    @COPIES@
    @VERTEX_MOTION@
    return output;
}

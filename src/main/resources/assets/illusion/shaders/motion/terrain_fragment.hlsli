struct DXRMRasterTerrainFragmentOutput {
    @FIELDS@
    float4 DXRMRasterMotion : SV_Target@MOTION_TARGET@;
};
DXRMRasterTerrainFragmentOutput main(@ARGUMENTS@) {
    @RESULT_TYPE@ original = DXRMRasterOriginalMain(@CALL_ARGUMENTS@);
    DXRMRasterTerrainFragmentOutput output = (DXRMRasterTerrainFragmentOutput)0;
    @COPIES@
    @SURFACE_MOTION@
    return output;
}

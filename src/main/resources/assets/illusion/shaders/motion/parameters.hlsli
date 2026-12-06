cbuffer DXRMRasterMotionParams : register(b@BINDING@, space0) {
    float4x4 DXRMRasterPreviousViewProjection;
    float4 DXRMRasterViewport;
    float4 DXRMRasterJitter;
    uint4 DXRMRasterHistory;
};

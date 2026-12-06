Texture2D<float4> RasterGuide : register(t0);
Texture2D<float> ViewmodelDepth : register(t1);
struct Guides {
    float2 motion : SV_Target0;
    float coverage : SV_Target1;
};
Guides main(float4 position : SV_Position) {
    uint2 pixel = uint2(position.xy);
    float depth = ViewmodelDepth.Load(int3(pixel, 0));
    float4 raster = RasterGuide.Load(int3(pixel, 0));
    Guides output = (Guides)0;
    bool rasterCovered = all(isfinite(raster)) && raster.w > 0.5;
    bool covered = (isfinite(depth) && depth > 0.0) || rasterCovered;
    bool motionValid = rasterCovered && raster.z >= 0.0 && (depth == 0.0 || depth == raster.z) &&
        all(abs(raster.xy) <= 65504.0);
    uint coverage = covered ? 1u : 0u;
    if (motionValid) {
        output.motion = raster.xy;
        coverage |= 2u;
    }
    output.coverage = float(coverage) / 255.0;
    return output;
}

float depth = @ORIGINAL_DEPTH@;
float4 DXRMRasterOriginalColor = @COLOR@;
bool DXRMRasterFiniteColor = all(isfinite(DXRMRasterOriginalColor));
#if @REPLACE@
bool contributes = true;
bool replaces = DXRMRasterFiniteColor;
#elif @SOURCE_OVER@
bool contributes = !DXRMRasterFiniteColor || DXRMRasterOriginalColor.a != 0.0;
bool replaces = DXRMRasterFiniteColor && DXRMRasterOriginalColor.a == 1.0;
#elif @PREMULTIPLIED_OVER@
bool contributes = !DXRMRasterFiniteColor || DXRMRasterOriginalColor.a != 0.0 ||
                   any(DXRMRasterOriginalColor.rgb != 0.0);
bool replaces = DXRMRasterFiniteColor && DXRMRasterOriginalColor.a == 1.0;
#elif @ADD_ALPHA@
bool contributes = !DXRMRasterFiniteColor ||
                   any(DXRMRasterOriginalColor.rgb * DXRMRasterOriginalColor.a != 0.0);
bool replaces = false;
#else
bool contributes = !DXRMRasterFiniteColor || any(DXRMRasterOriginalColor.rgb != 0.0);
bool replaces = false;
#endif
if (!contributes) return output;
output.DXRMRasterMotion = float4(isfinite(depth) ? depth : 1.0, 0.0, @INVALID_DEPTH@, 1.0);
#if @CAMERA_REPROJECTION@
if (replaces && isfinite(depth)) {
    output.DXRMRasterMotion = float4(depth, 0.0, @CAMERA_SURFACE@, 1.0);
}
#elif @CONSERVATIVE_TRANSPARENT@
// OIT writes the closest contributing depth, including partial coverage.
if (!DXRMRasterFiniteColor || !isfinite(depth)) output.DXRMRasterMotion.z = @SURFACE_INVALID@;
#endif

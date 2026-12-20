#ifndef DXEGP_OIT_DEPTH_GLSL
#define DXEGP_OIT_DEPTH_GLSL

#include <minecraft:projection.glsl>

float oitLinearDepth(float deviceDepth) {
    return ProjMat[3][2] / max(deviceDepth + ProjMat[2][2], 1.0e-8);
}

#endif

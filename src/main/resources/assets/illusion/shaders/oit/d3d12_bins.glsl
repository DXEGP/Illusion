#ifndef DXEGP_OIT_BINS_GLSL
#define DXEGP_OIT_BINS_GLSL

#if defined(OIT_ADDITIVE) || defined(DXEGP_OIT_ADDITIVE) || defined(DXEGP_OIT_ADDITIVE_UNSCALED)
#define DXEGP_OIT_LIGHT_ONLY
#endif

#include <illusion:d3d12_oit_depth.glsl>

const float OIT_ALPHA_MIN = 0.01;
const float OIT_OPAQUE_ALPHA = 0.99;
const float OIT_OPAQUE_TRANSMITTANCE = 0.02;
const float OIT_NEAR_DEPTH = 10.0;
const float OIT_NEAR_FRACTION = 6.0 / 8.0;
const float OIT_LAST_BIN = 7.0;

float oitAbsorbance(float alpha) {
    return clamp(-log(max(1.0 - alpha, 0.0001)), 0.0, 4.0);
}

#if defined(OIT_TRANSMITTANCE) || defined(OIT_ACCUMULATE)
uniform sampler2D DepthBoundsSampler;

float oitBinPosition(float deviceDepth, ivec2 pixel) {
    vec4 bounds = texelFetch(DepthBoundsSampler, pixel, 0);
    float depthRange = max(bounds.y + bounds.x, 0.0001);
    float depthInRange = clamp(oitLinearDepth(deviceDepth) + bounds.x, 0.0, depthRange);
    if (depthRange * OIT_NEAR_FRACTION <= OIT_NEAR_DEPTH) {
        return OIT_LAST_BIN * depthInRange / depthRange;
    }
    if (depthInRange <= OIT_NEAR_DEPTH) {
        return OIT_LAST_BIN * OIT_NEAR_FRACTION * depthInRange / OIT_NEAR_DEPTH;
    }
    float farFraction = (depthInRange - OIT_NEAR_DEPTH) / (depthRange - OIT_NEAR_DEPTH);
    return OIT_LAST_BIN * mix(OIT_NEAR_FRACTION, 1.0, farFraction);
}
#endif

#if defined(OIT_DEPTH_BOUNDS)
layout(location = 0) out vec4 oitBounds;
#elif defined(OIT_TRANSMITTANCE)
layout(location = 0) out vec4 oitBinsLow;
layout(location = 1) out vec4 oitBinsHigh;
#endif

void executeAlphaOnlyPhase(float deviceDepth, float alpha) {
#if defined(OIT_DEPTH_BOUNDS)
    float opaqueDepth = 0.0;
    #if !defined(DXEGP_OIT_LIGHT_ONLY)
    if (alpha < OIT_ALPHA_MIN) discard;
    if (alpha > OIT_OPAQUE_ALPHA) opaqueDepth = deviceDepth;
    #endif
    float linearDepth = oitLinearDepth(deviceDepth);
    oitBounds = vec4(-linearDepth, linearDepth, deviceDepth, opaqueDepth);
#elif defined(OIT_TRANSMITTANCE)
    #if defined(DXEGP_OIT_LIGHT_ONLY)
    discard;
    #else
    if (alpha < OIT_ALPHA_MIN) discard;
    float depthBin = oitBinPosition(deviceDepth, ivec2(gl_FragCoord.xy));
    float absorbance = oitAbsorbance(alpha);
    oitBinsLow = clamp(vec4(1.0, 2.0, 3.0, 4.0) - depthBin, 0.0, 1.0) * absorbance;
    oitBinsHigh = clamp(vec4(5.0, 6.0, 7.0, 8.0) - depthBin, 0.0, 1.0) * absorbance;
    #endif
#endif
}

#if defined(OIT_ACCUMULATE) || defined(DXEGP_OIT_COMPOSITE)
uniform sampler2D Coeff1;
#endif

#if defined(OIT_ACCUMULATE)
uniform sampler2D Coeff0;

float oitReadBin(vec4 lowBins, vec4 highBins, int index) {
    return index < 4 ? lowBins[index] : highBins[index - 4];
}

vec4 sampleColorForAccumulation(vec4 color, float deviceDepth) {
#if defined(DXEGP_OIT_LIGHT_ONLY)
    float alpha = 0.0;
#else
    float alpha = color.a;
    if (alpha < OIT_ALPHA_MIN) discard;
#endif
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float depthBin = clamp(oitBinPosition(deviceDepth, pixel), 0.0, OIT_LAST_BIN);
    int index = int(depthBin);
    float fraction = fract(depthBin);
    vec4 lowBins = texelFetch(Coeff0, pixel, 0);
    vec4 highBins = texelFetch(Coeff1, pixel, 0);
    float previous = index > 0 ? oitReadBin(lowBins, highBins, index - 1) : 0.0;
    float current = oitReadBin(lowBins, highBins, index) - oitAbsorbance(alpha) * (1.0 - fraction);
    float visibility = exp(-max(mix(previous, current, fraction), 0.0));
#if defined(DXEGP_OIT_PREMULTIPLIED) || defined(DXEGP_OIT_ADDITIVE_UNSCALED)
    vec3 premultiplied = color.rgb;
#else
    vec3 premultiplied = color.rgb * color.a;
#endif
    return vec4(premultiplied, alpha) * visibility;
}

vec4 sampleColorForAccumulation(vec4 color) {
    return sampleColorForAccumulation(color, gl_FragCoord.z);
}
#endif

#endif

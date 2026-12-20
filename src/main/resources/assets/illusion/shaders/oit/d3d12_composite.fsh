#version 330
#extension GL_ARB_separate_shader_objects : require

#define DXEGP_OIT_COMPOSITE
#include <illusion:d3d12_oit_bins.glsl>

uniform sampler2D Sampler0;
uniform sampler2D DepthBoundsSampler;
layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    vec4 accumulation = texelFetch(Sampler0, pixel, 0);
    float totalAbsorbance = texelFetch(Coeff1, pixel, 0).w;
    float transmittance = exp(-totalAbsorbance);
    float coverage = transmittance < OIT_OPAQUE_TRANSMITTANCE ? 1.0 : 1.0 - transmittance;
    if (coverage < 0.00001 && dot(abs(accumulation.rgb), vec3(1.0)) < 0.00001) discard;

    float normalization = accumulation.a > 0.00001 ? coverage / accumulation.a : 1.0;
    fragColor = vec4(accumulation.rgb * normalization, coverage);
    gl_FragDepth = texelFetch(DepthBoundsSampler, pixel, 0).z;
}

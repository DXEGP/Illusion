#version 330
#extension GL_ARB_separate_shader_objects : require

#include <illusion:d3d12_oit_depth.glsl>

uniform sampler2D DepthBoundsSampler;
layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec4 bounds = texelFetch(DepthBoundsSampler, ivec2(gl_FragCoord.xy), 0);
    float opaqueDepth = bounds.w;
    if (opaqueDepth <= 0.0) discard;
    fragColor = vec4(bounds.x, min(bounds.y, oitLinearDepth(opaqueDepth)), bounds.zw);
    gl_FragDepth = opaqueDepth;
}

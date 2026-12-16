#version 330 core

uniform sampler2D Base;
uniform vec4 FogColor;
uniform float FogStart;
uniform float FogEnd;

in vec2 texCoord;
in float vertexDistance;
flat in uint partitionId;
flat in vec4 vertexTint;
flat in vec4 overlayColor;
flat in vec3 lightColor;
flat in vec2 faceLight;

layout(location = 0) out vec4 color;
#ifdef OIT
layout(location = 1) out float reveal;
#endif

void main() {
    if (!gl_FrontFacing && (partitionId == 0u || partitionId == 3u)) discard;

    vec4 texel = texture(Base, texCoord) * vertexTint;
    // Partitioning controls bone alpha and culling. A mixed face can still
    // contain solid texels which need to write depth in the first pass.
    const float solid = 0.99999;
#ifdef OIT
    if (texel.a <= 0.0 || texel.a >= solid) discard;
#else
    if (texel.a < solid) discard;
#endif

    vec3 lit = texel.rgb * (gl_FrontFacing ? faceLight.x : faceLight.y);
    lit = mix(overlayColor.rgb, lit, overlayColor.a) * lightColor;
    if (vertexDistance > FogStart) {
        float fog = vertexDistance < FogEnd ? smoothstep(FogStart, FogEnd, vertexDistance) : 1.0;
        lit = mix(lit, FogColor.rgb, fog * FogColor.a);
    }

#ifdef OIT
    // Bounded weights leave headroom for many overlapping layers in RGBA16F.
    float depthWeight = 1.0 - 0.9 * gl_FragCoord.z;
    float weight = max(0.01, texel.a * depthWeight * depthWeight * depthWeight);
    color = vec4(lit, 1.0) * (texel.a * weight);
    reveal = texel.a;
#else
    color = vec4(lit, 1.0);
#endif
}

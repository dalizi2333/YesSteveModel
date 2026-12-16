#version 330 core

uniform sampler2D Accum;
uniform sampler2D Reveal;
layout(location = 0) out vec4 color;

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float transmittance = texelFetch(Reveal, pixel, 0).r;
    if (transmittance >= 1.0) discard;

    vec4 sum = texelFetch(Accum, pixel, 0);
    if (sum.a <= 0.0) discard;
    // The target blends SRC_ALPHA, ONE_MINUS_SRC_ALPHA.
    color = vec4(sum.rgb / sum.a, 1.0 - transmittance);
}

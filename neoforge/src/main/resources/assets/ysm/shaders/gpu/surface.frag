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
#ifdef LAB_PBR
uniform sampler2D NormalMap;
uniform sampler2D SpecularMap;
uniform mat4 Projection;
in vec3 viewPosition;
flat in vec3 viewNormal;
flat in vec3 viewLight0;
flat in vec3 viewLight1;

// Derive tangents in view space, including mirrored UVs. The YSM vertex format stays unchanged.
vec3 mappedNormal(vec2 xy) {
    vec3 n = gl_FrontFacing ? viewNormal : -viewNormal;
    vec3 dx = dFdx(viewPosition), dy = dFdy(viewPosition);
    vec2 du = dFdx(texCoord), dv = dFdy(texCoord);
    float orientation = sign(du.x * dv.y - du.y * dv.x);
    vec3 t = (dx * dv.y - dy * du.y) * orientation;
    vec3 b = (dy * du.x - dx * dv.x) * orientation;
    if (dot(t, t) < 1e-20 || dot(b, b) < 1e-20) return n;
    float z = sqrt(max(0.0, 1.0 - dot(xy, xy)));
    return normalize(normalize(t) * xy.x + normalize(b) * xy.y + n * z);
}

// GGX with Smith visibility. Both host lights use the same material and view vector.
vec3 directLight(vec3 l, vec3 n, vec3 v, vec3 diffuse, vec3 f0, float a2) {
    float nl = max(dot(n, l), 0.0);
    if (nl == 0.0) return vec3(0.0);
    vec3 h = normalize(l + v + vec3(0.0, 0.0, 1e-5));
    float nv = max(dot(n, v), 0.001), nh = max(dot(n, h), 0.0);
    float d = nh * nh * (a2 - 1.0) + 1.0;
    float vis = 0.5 / max(1e-5, nl * sqrt(nv * nv * (1.0 - a2) + a2)
                               + nv * sqrt(nl * nl * (1.0 - a2) + a2));
    vec3 f = f0 + (1.0 - f0) * pow(1.0 - clamp(dot(v, h), 0.0, 1.0), 5.0);
    return nl * (diffuse * (1.0 - f) + f * (a2 * vis / (d * d)));
}

vec3 materialLight(vec3 rgb, vec3 n, float ao, vec2 spec) {
    vec3 v = Projection[3][3] == 0.0 ? normalize(-viewPosition) : vec3(0.0, 0.0, 1.0);
    // Approximate gamma 2.0. labPBR G encodes dielectric F0 or a metal ID (231 = gold).
    vec3 base = rgb * rgb;
    float code = round(spec.g * 255.0);
    bool metal = code >= 230.0;
    vec3 f0 = !metal ? vec3(spec.g) : (code == 231.0 ? vec3(1.0, 0.766, 0.336) : base);
    vec3 diffuse = metal ? vec3(0.0) : base;
    float rough = clamp(1.0 - spec.r, 0.2, 1.0);
    float a2 = rough * rough * rough * rough;
    vec3 direct = directLight(viewLight0, n, v, diffuse, f0, a2)
                + directLight(viewLight1, n, v, diffuse, f0, a2);
    vec3 ambient = metal ? f0 * (0.34 + 0.32 * base) : 0.16 * diffuse;
    return sqrt(clamp(ao * ambient + 0.78 * direct, 0.0, 1.0));
}
#else
flat in vec2 faceLight;
#endif

layout(location = 0) out vec4 color;
#ifdef OIT
layout(location = 1) out float reveal;
#endif

void main() {
#ifdef LAB_PBR
    // Derivatives need a full fragment quad before any discard. All three maps have one level.
    vec3 normalSample = texture(NormalMap, texCoord).rgb;
    vec3 n = mappedNormal((normalSample.rg * 255.0 - 128.0) / 128.0);
#endif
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

#ifdef LAB_PBR
    vec4 spec = textureLod(SpecularMap, texCoord, 0.0);
    vec3 lit = materialLight(texel.rgb, n, normalSample.b, spec.rg);
    // Alpha 255 is the labPBR no-emission sentinel. Preserve overlays and distance fog.
    float emission = spec.a == 1.0 ? 0.0 : spec.a * (255.0 / 254.0);
    lit = mix(lit * lightColor, texel.rgb, emission);
    lit = mix(overlayColor.rgb * lightColor, lit, overlayColor.a);
#else
    vec3 lit = texel.rgb * (gl_FrontFacing ? faceLight.x : faceLight.y);
    lit = mix(overlayColor.rgb, lit, overlayColor.a) * lightColor;
#endif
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

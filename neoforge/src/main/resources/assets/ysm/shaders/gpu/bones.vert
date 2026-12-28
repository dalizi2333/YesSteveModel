#version 330 core

layout(location = 0) in vec3 position;
layout(location = 1) in vec2 uv;
layout(location = 2) in vec3 normal;
layout(location = 3) in uint meta;

// std140 stride: 64 bytes of model, 48 of normal columns, 16 of flags.
struct Bone {
    mat4 model;
    mat3 normal;
    uvec4 info;
};
#ifdef STORAGE
layout(std140, binding = 0) readonly buffer Bones {
    Bone bones[];
};
#else
layout(std140) uniform Bones {
    Bone bones[128];
};
#endif

uniform mat4 ModelView;
uniform mat4 Projection;
uniform mat4 Pose;
uniform mat3 PoseNormal;
uniform vec3 Light0;
uniform vec3 Light1;
uniform vec4 Tint;
uniform int FogShape;
uniform int PackedLight;
uniform int PackedOverlay;
uniform sampler2D Overlay;
uniform sampler2D Lightmap;

out vec2 texCoord;
out float vertexDistance;
flat out uint partitionId;
flat out vec4 vertexTint;
flat out vec4 overlayColor;
flat out vec3 lightColor;
#ifdef LAB_PBR
out vec3 viewPosition;
flat out vec3 viewNormal;
flat out vec3 viewLight0;
flat out vec3 viewLight1;
#else
flat out vec2 faceLight;
#endif

ivec2 unpackCoords(uint coords) {
    return ivec2(coords & 65535u, coords >> 16u);
}

void main() {
    uint index = meta & 65535u;
    uvec4 info = bones[index].info;
    if (info.z == 0u) {
        // A primitive belongs to exactly one bone. Clip the entire primitive.
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        return;
    }

    vec4 posed = Pose * (bones[index].model * vec4(position, 1.0));
    vec4 view = ModelView * posed;
    gl_Position = Projection * view;
    vertexDistance = FogShape == 0 ? length(view.xyz) :
        max(length((ModelView * vec4(posed.x, 0.0, posed.z, 1.0)).xyz),
            length((ModelView * vec4(0.0, posed.y, 0.0, 1.0)).xyz));
    texCoord = uv;
    partitionId = meta >> 16u;

    vec4 channels = vec4((uvec4(info.x) >> uvec4(0u, 8u, 16u, 24u)) & 255u);
    vertexTint.rgb = floor(Tint.rgb * channels.rgb + 0.5) / 255.0;
    vertexTint.a = partitionId < 2u ? Tint.a : Tint.a * (channels.a / 255.0);
    uint light = info.y == 0xffffffffu ? uint(PackedLight) : info.y;
    lightColor = texelFetch(Lightmap, unpackCoords(light) / 16, 0).rgb;
    overlayColor = texelFetch(Overlay, unpackCoords(uint(PackedOverlay)), 0);

    vec3 n = normalize(PoseNormal * (bones[index].normal * normal));
#ifdef LAB_PBR
    viewPosition = view.xyz;
    viewNormal = normalize(mat3(ModelView) * n);
    viewLight0 = normalize(mat3(ModelView) * Light0);
    viewLight1 = normalize(mat3(ModelView) * Light1);
#else
    // Cube faces have constant normals. Compute both signs before rasterization.
    vec2 d = vec2(dot(normalize(Light0), n), dot(normalize(Light1), n));
    faceLight = min(vec2(1.0), 0.4 + 0.6 * (max(vec2(d.x, -d.x), 0.0)
                                         + max(vec2(d.y, -d.y), 0.0)));
#endif
}

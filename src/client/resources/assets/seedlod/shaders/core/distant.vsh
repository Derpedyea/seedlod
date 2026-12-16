#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

uniform usamplerBuffer Faces;
uniform sampler2D Lightmap;
layout(location = 0) out vec3 relativePosition;
layout(location = 1) out vec3 surface;
layout(location = 2) out vec2 tileUv;
layout(location = 3) flat out int material;
layout(location = 4) flat out vec4 bounds;
layout(location = 5) out vec2 handoffXZ;

const vec2 corners[4] = vec2[4](vec2(0,0), vec2(1,0), vec2(0,1), vec2(1,1));


vec2 unpackUv(uint pair) {
    return vec2(pair & 65535u, pair >> 16u) / 65535.0;
}

void main() {
    int corner = gl_VertexIndex & 3;
    int index = gl_VertexIndex >> 2;
    if (index >= int(TextureMat[2].x)) index += int(TextureMat[2].y);
    if (index >= int(TextureMat[2].z)) index += int(TextureMat[2].w);
    if (index >= int(TextureMat[3].x)) index += int(TextureMat[3].y);
    // Meshes share large texel buffers. Flag bits 7+ hold this mesh's offset in 32-texel units.
    int flags = int(TextureMat[3].z);
    int base = (flags >> 7) << 5;
    uvec2 face = texelFetch(Faces, base + index).xy;
    uint side = (face.x >> 24u) & 7u;
    int entry = base + int(face.y >> 12u);
    uvec2 style = texelFetch(Faces, entry).xy;
    material = int(style.x >> 24u);
    float stepSize = float(1 << ((flags >> 4) & 7));
    bool smoothLight = (flags & 2) != 0;
    vec3 p = vec3(float(face.x & 63u), float((face.x >> 12u) & 4095u), float((face.x >> 6u) & 63u));
    float shading = float(style.y & 255u) * 0.01;
    uint blockLight = 0u, skyLight = 15u;
    float sun = TextureMat[3].w;
    float east = 0.0;
    if (side >= 6u) {
        uvec2 vertex = texelFetch(Faces, entry + 1 + corner).xy;
        vec3 unitPos = vec3(vertex.x & 1023u, (vertex.x >> 10u) & 1023u, vertex.x >> 20u) / 256.0 - 1.0;
        uint normalId = (style.y >> 16u) & 7u;
        east = normalId == 5u ? 1.0 : normalId == 4u ? -1.0 : 0.0;
        if (side == 7u) {
            vec2 size = vec2(face.y & 63u, (face.y >> 6u) & 63u) + 1.0;
            unitPos *= normalId < 2u ? vec3(size.x, 1.0, size.y) :
                       normalId < 4u ? vec3(size, 1.0) : vec3(1.0, size.yx);
            vec2 repeats = (style.y & 2097152u) != 0u ? size.yx : size;
            vec2 a = unpackUv(texelFetch(Faces, entry + 1).y);
            vec2 b = unpackUv(texelFetch(Faces, entry + 3).y);
            bounds = vec4(min(a, b), max(a, b));
            tileUv = vec2(equal(unpackUv(vertex.y), bounds.zw)) * repeats;
        } else {
            uint occlusion = (face.y >> uint(2 * corner)) & 3u;
            if (smoothLight) shading *= 1.0 - float(occlusion) * 0.17;
            blockLight = (face.y >> 8u) & 15u;
            tileUv = unpackUv(vertex.y);
            bounds = vec4(0.0);
        }
        p += unitPos;
    } else {
        vec2 uv = corners[corner ^ (corner >> 1)];
        if (side == 0u || side == 1u || side == 4u) uv.x = 1.0 - uv.x;
        skyLight -= (style.y >> 16u) & 15u;
        float occlusionFactor = 1.0;
        // Read the local UV corner before extending a merged wall or top.
        if (smoothLight) {
            uint shift = 24u + 2u * uint(uv.x) + 4u * uint(uv.y);
            float contact = float((style.y >> shift) & 3u);
            occlusionFactor = 1.0 - contact * (stepSize <= 2.0 ? 0.15 : 0.10);
        }
        if (side == 0u || side == 5u) {
            if (side == 5u) shading = 0.5;
            p.xz += uv * (vec2(face.y & 63u, (face.y >> 6u) & 63u) + 1.0);
#ifdef NEAR_WATER
            // Cover subpixel cracks where long water rectangles meet short ones.
            p.xz += (uv - 0.5) * (0.006 / stepSize);
#endif
            tileUv = p.xz * stepSize;
        } else {
            uv.x *= 1.0 + float(face.x >> 27u);
            p.y -= uv.y * float(face.y & 4095u);
            if (side <= 2u) {
                p.xz += vec2(float(side - 1u), uv.x);
                tileUv = vec2(p.z * stepSize, -p.y);
                east = side == 2u ? 1.0 : -1.0;
                shading = 0.60;
            } else {
                p.xz += vec2(uv.x, float(side - 3u));
                tileUv = vec2(p.x * stepSize, -p.y);
                shading = 0.80;
            }
        }
        shading *= occlusionFactor;
        p.xz *= stepSize;
        uvec2 rect = texelFetch(Faces, entry + 1).xy;
        bounds = vec4(unpackUv(rect.x), unpackUv(rect.y));
    }
    if (material == 1) {
        material = 16 + int(face.x >> 27u);
        p.y -= 0.111111;
    } else {
        uint extra = face.x >> 27u;
        if (side == 0u) {
            skyLight -= extra & 7u;
            // Give terraces facing away from the sun a broad, continuous shadow.
            float slope = float((extra >> 3u) == 1u) - float((extra >> 3u) == 2u);
            shading *= 1.0 + min(0.0, slope * sun) * 0.23;
        } else if (side >= 6u) {
            skyLight -= extra & 15u;
        }
        shading *= 1.0 + east * sun * 0.15;
    }
    vec3 albedo = vec3((style.x >> 16u) & 255u, (style.x >> 8u) & 255u, style.x & 255u) / 255.0;
    // Match vanilla's block and sky light levels, brightness, weather and effects.
    vec3 light = texelFetch(Lightmap, ivec2(blockLight, skyLight), 0).rgb;
    surface = albedo * shading * light;
    relativePosition = p + ModelOffset;
    // Node origin modulo the handoff mask, in blocks.
    handoffXZ = p.xz + vec2(TextureMat[0].x, TextureMat[0].w);
    gl_Position = ProjMat * ModelViewMat * vec4(relativePosition, 1.0);
    gl_Position.xy *= TextureMat[1].zw;
    // Reverse Z. Reserve a thin band behind the vanilla world, with no finite far clipping plane.
    float farDepth = (flags & 8) != 0 ? -1.0 : 0.0;
    gl_Position.z = farDepth * gl_Position.w + (1.0 - farDepth) * 0.025;
}

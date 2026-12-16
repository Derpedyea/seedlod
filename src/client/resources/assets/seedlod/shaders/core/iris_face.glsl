// Replacement for Iris's DH vertex decoder. The pack still owns main(), projection,
// jitter, normals, lighting, fog, reflections and the render target outputs.
uniform usamplerBuffer seedFaces;
uniform int uSkyLight;
uniform int uBlockLight;

void _vert_init() {
    int corner = gl_VertexID & 3;
    int index = gl_VertexID >> 2;
    float scale = float(uSkyLight & 31);
    bool smoothLight = (uSkyLight & 32) != 0;
    // Bits 6+ hold this mesh's offset in its shared buffer, in 32-texel units.
    int base = (uSkyLight >> 6) << 5;
    uvec2 face = texelFetch(seedFaces, base + index).xy;
    int entry = base + int(face.y >> 12u);
    uvec2 style = texelFetch(seedFaces, entry).xy;
    uint side = (face.x >> 24u) & 7u;
    uint tag = style.x >> 24u;
    uint extra = face.x >> 27u;
    vec3 p = vec3(face.x & 63u, (face.x >> 12u) & 4095u, (face.x >> 6u) & 63u);
    vec2 seedCenter;
    float ao = 1.0;
    float block = 0.0, sky = 15.0;
    if (side >= 6u) {
        uvec2 vertex = texelFetch(seedFaces, entry + 1 + corner).xy;
        vec3 unitPos = vec3(vertex.x & 1023u, (vertex.x >> 10u) & 1023u, vertex.x >> 20u) / 256.0 - 1.0;
        uint normalId = (style.y >> 16u) & 7u;
        uint midA = texelFetch(seedFaces, entry + 1).y;
        uint midB = texelFetch(seedFaces, entry + 3).y;
        seedCenter = vec2((midA & 65535u) + (midB & 65535u), (midA >> 16u) + (midB >> 16u)) / 131070.0;
        _vert_normal = irisNormals[normalId];
        if (side == 7u) {
            vec2 size = vec2(face.y & 63u, (face.y >> 6u) & 63u) + 1.0;
            unitPos *= normalId < 2u ? vec3(size.x, 1.0, size.y) :
                       normalId < 4u ? vec3(size, 1.0) : vec3(1.0, size.yx);
            vec2 repeats = (style.y & 2097152u) != 0u ? size.yx : size;
            iris_TexId = uvec2(midA, midB);
            iris_UsesModelUv = 0u;
            iris_ModelUv = vec2((vertex.y & 65535u) != (midA & 65535u), (vertex.y >> 16u) != (midA >> 16u)) * repeats;
        } else {
            iris_ModelUv = vec2(vertex.y & 65535u, vertex.y >> 16u) / 65535.0;
            iris_TexId = uvec2(1u, 0u);
            iris_UsesModelUv = 1u;
            if (smoothLight) ao -= 0.17 * float((face.y >> uint(corner * 2)) & 3u);
            block = float((face.y >> 8u) & 15u);
        }
        sky -= float(extra & 15u);
        p += unitPos;
    } else {
        sky -= float((style.y >> 16u) & 15u);
        int c = corner ^ (corner >> 1);
        vec2 uv = vec2(c & 1, c >> 1);
        if (side == 0u || side == 1u || side == 4u) uv.x = 1.0 - uv.x;
        // Read the local UV corner before extending a merged wall or top.
        if (smoothLight) {
            uint shift = 24u + 2u * uint(uv.x) + 4u * uint(uv.y);
            float contact = float((style.y >> shift) & 3u);
            ao *= 1.0 - contact * (scale <= 2.0 ? 0.15 : 0.10);
        }
        if (side == 0u || side == 5u) {
            p.xz += uv * (vec2(face.y & 63u, (face.y >> 6u) & 63u) + 1.0);
            iris_ModelUv = p.xz * scale;
            _vert_normal = vec3(0, side == 0u ? 1 : -1, 0);
        } else {
            uv.x *= 1.0 + float(face.x >> 27u);
            p.y -= uv.y * float(face.y & 4095u);
            if (side <= 2u) {
                p.xz += vec2(float(side - 1u), uv.x);
                iris_ModelUv = vec2(p.z * scale, -p.y);
                _vert_normal = vec3(side == 1u ? -1 : 1, 0, 0);
            } else {
                p.xz += vec2(uv.x, float(side - 3u));
                iris_ModelUv = vec2(p.x * scale, -p.y);
                _vert_normal = vec3(0, 0, side == 3u ? -1 : 1);
            }
        }
        p.xz *= scale;
        iris_TexId = texelFetch(seedFaces, entry + 1).xy;
        seedCenter = vec2((iris_TexId.x & 65535u) + (iris_TexId.y & 65535u),
                          (iris_TexId.x >> 16u) + (iris_TexId.y >> 16u)) / 131070.0;
        iris_UsesModelUv = 0u;
        if (tag != 1u && side == 0u) sky -= float(extra & 7u);
    }
    // Bit 2 preserves opaque leaf coverage for fast leaves and simplified crowns.
    if (tag == 2u) iris_UsesModelUv |= 4u;
    if (tag == 3u) iris_UsesModelUv |= 8u;
    dhMaterialId = int((style.y >> 8u) & 255u);
    vec3 tint = vec3((style.x >> 16u) & 255u, (style.x >> 8u) & 255u, style.x & 255u) / 255.0;
    _vert_color = vec4(tint * ao * 0.5, 1.0);
    if (tag == 1u) {
        if (uBlockLight == 0) {
            // A separate opaque floor gives refraction and absorption a finite depth.
            p.y -= max(1.0, float(extra));
            dhMaterialId = 2;
            _vert_color = vec4(0.24, 0.28, 0.31, 1.0);
            sky = 15.0 - min(float(extra) * 0.22, 4.0);
            iris_UsesModelUv = 2u;
        } else {
            p.y -= 0.111111;
            _vert_color = vec4(tint, 0.75);
        }
    }
    _vert_tex_light_coord = (vec2(block, sky) + 0.5) / 16.0;
    _vert_position = p;
    iris_vBlockPos = p + modelOffset;
}

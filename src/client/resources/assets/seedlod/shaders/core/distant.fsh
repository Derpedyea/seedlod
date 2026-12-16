#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:dynamictransforms.glsl>
#include <minecraft:texture_sampling.glsl>

layout(location = 0) in vec3 relativePosition;
layout(location = 1) in vec3 surface;
layout(location = 2) in vec2 tileUv;
layout(location = 3) flat in int material;
layout(location = 4) flat in vec4 bounds;
layout(location = 5) in vec2 handoffXZ;
layout(location = 0) out vec4 fragColor;
uniform sampler2D Atlas;
uniform sampler2D Handoff;

#ifdef PACK_SKY
uniform sampler2D Sky;
#endif

void main() {
    // Derivatives before wrapping keep the mip continuous across repeated blocks.
    vec2 span = bounds.zw - bounds.xy;
    bool repeatSprite = span.x > 0.0;
    vec2 uv = repeatSprite ? bounds.xy + fract(tileUv) * span : tileUv;
    vec2 gradients = repeatSprite ? tileUv * span : tileUv;
    vec2 dx = dFdx(gradients), dy = dFdy(gradients);
    vec2 pixel = 1.0 / vec2(textureSize(Atlas, 0));
    // RGSS takes its own gradients. Do not let a wrap across a merged block
    // boundary select an atlas-wide mip.
    vec4 texel = sampleNearest(Atlas, uv, pixel, dx, dy, sqrt(dx * dx + dy * dy));
    if ((int(TextureMat[3].z) & 4) != 0) {
        vec4 filtered = sampleRGSS(Atlas, uv, pixel);
        if (!repeatSprite || all(lessThan(abs(dFdx(uv) - dx) + abs(dFdy(uv) - dy), pixel))) texel = filtered;
    }
    float distanceXZ = length(relativePosition.xz);
    // Vanilla's render distance, and the handoff band inside it that haze starts from.
    float edge = TextureMat[0].y;
    float nearEdge = max(16.0, edge - min(80.0, edge * 0.5));
    float radius = TextureMat[0].z;
    // Yield to every vanilla column whose sections are built, out to vanilla's render distance.
    // The boundary follows the real chunks instead of a fixed circle. Unbuilt columns keep the
    // distant mesh instead of exposing the sky. Past the mask range it wraps, so stop sampling.
    float dist = length(relativePosition);
    // 1 means every visible section is built, 0.5 only the water surface. Under a built
    // surface the distant water becomes an opaque stand-in for the missing seabed.
    float built = distanceXZ < edge + 8.0 ? texelFetch(Handoff, ivec2(floor(handoffXZ / 16.0)) & 127, 0).r : 0.0;
    if (built > 0.75 || distanceXZ > radius) discard;
    bool bedOnly = built > 0.25 && material >= 16;
    if (material < 16 && material != 2 && texel.a < 0.5) discard;
    vec3 color = texel.rgb * surface;
    float coverage = 1.0;
    if (material >= 16) {
        float depth = float(max(material - 16, 1));
        vec3 water = color;
        float shallow = exp2(-depth * 0.30);
        vec3 bed = mix(vec3(0.39, 0.45, 0.49), vec3(0.76, 0.77, 0.69), shallow);
        color = mix(color * vec3(0.88, 0.85, 0.77), bed * ColorModulator.a, 0.58 * shallow);
        // Match vanilla water where the cached layer meets the loaded chunks.
        float offshore = smoothstep(edge, edge + 180.0, distanceXZ);
        color *= mix(vec3(0.75, 0.79, 0.93), vec3(1.0), offshore);
        color = mix(color, ColorModulator.rgb, offshore * 0.24 * pow(1.0 - abs(relativePosition.y) / dist, 4.0));
        if (bedOnly) color = water * vec3(0.28, 0.3, 0.34);
#ifndef PACK_SKY
        else if (material > 16 && (int(TextureMat[3].z) & 1) != 0) {
            // Match translucent vanilla water across unbuilt columns and the vanilla edge,
            // then turn opaque further out.
            float fade = smoothstep(edge, edge + min(96.0, edge * 0.5), distanceXZ);
            float opacity = mix(texel.a, 1.0, fade);
            color = mix(water * texel.a, color, fade) / max(opacity, 0.001);
            // Alpha 1 identifies ordinary terrain. Water stores half its desired opacity.
            coverage = 0.5 * opacity;
        }
#endif
    }
    float end = TextureMat[1].y;
    // Keep weather, blindness and other short-range fog. Clear air should
    // still have visible distance haze without swallowing the whole horizon.
    float fog = clamp((dist - TextureMat[1].x) / max(end - TextureMat[1].x, 0.01), 0.0, 1.0);
    if (end >= 480.0) {
        float haze = smoothstep(nearEdge + 48.0, nearEdge + 720.0, dist);
        fog = max(0.36 * fog, 0.27 * haze);
    }
    fog = max(fog, smoothstep(0.60 * radius, radius, distanceXZ));
#ifdef PACK_SKY
    vec3 sky = texelFetch(Sky, ivec2(gl_FragCoord.xy), 0).rgb;
    color = mix(color, ColorModulator.rgb, 0.35 * fog);
    fragColor = vec4(mix(color, sky, smoothstep(0.12, 1.0, fog)), 1.0);
#else
    fragColor = vec4(mix(color, ColorModulator.rgb, fog), coverage);
#endif
}

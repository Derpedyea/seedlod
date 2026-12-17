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

#ifdef NEAR_WATER
uniform sampler2D OpaqueColor;
uniform sampler2D OpaqueDepth;

vec3 throughWater(vec3 fallback, vec3 water, float alpha, float dist, float distanceXZ) {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float bottom = texelFetch(OpaqueDepth, pixel, 0).r;
    if (bottom <= 0.0 || bottom >= gl_FragCoord.z) return fallback;
    // Both passes store reverse Z = 0.025 / clip.w. The ratio measures the
    // path along this ray, including oblique views and submerged objects.
    float thickness = dist * (gl_FragCoord.z / bottom - 1.0);
    vec3 bed = texelFetch(OpaqueColor, pixel, 0).rgb;
    vec3 transmission = exp2(-thickness * vec3(0.080, 0.045, 0.030));
    float end = TextureMat[3].w;
    float range = 1.0 - smoothstep(0.5 * end, end, distanceXZ);
    return mix(fallback, mix(bed, water, alpha), transmission * range);
}
#endif

#ifdef PACK_SKY
uniform sampler2D Sky;
#endif

#ifndef PACK_SKY
// A ray through a loaded surface can reach the bottom in another chunk.
// Use a common depth so individual steps in the seabed cannot imprint
// block edges on the fade. Limit the lookahead at grazing angles.
float bedVisibility(float distanceXZ, float edge) {
    float band = min(32.0, edge * 0.5);
    float reach = min(12.0 / max(-relativePosition.y, 1.0), min(32.0, edge * 0.25) / max(distanceXZ, 1.0));
    float bedDistance = distanceXZ * (1.0 + reach);
    if (bedDistance >= edge) return 0.0;
    vec2 bed = handoffXZ + relativePosition.xz * reach;
    // Green is centred on chunk corners and interpolates across mask wrap.
    vec2 uv = (bed / 16.0 + 0.5) / vec2(textureSize(Handoff, 0));
    float loaded = smoothstep(0.0, 1.0, textureLod(Handoff, uv, 0.0).g);
    return loaded * (1.0 - smoothstep(edge - band, edge, bedDistance));
}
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
    float built = distanceXZ < edge + 8.0 ? texelFetch(Handoff, ivec2(floor(handoffXZ / 16.0)) & 127, 0).r : 0.0;
    if (distanceXZ > radius) discard;
    // Cached water and ice take over during the fade. Direct draws
    // and pack composites retain their opaque fallback below vanilla water.
    int flags = int(TextureMat[3].z);
    bool ice = material == 4;
    bool blendSurface = false;
    bool iceBacking = false;
#ifndef PACK_SKY
    float fade = 0.0;
    if ((flags & 1) != 0 && relativePosition.y < 0.0) {
        if (ice) {
            // A ready ice surface can draw immediately. Looking ahead to other
            // chunks' beds kept whole rectangles of LOD ice over vanilla ice.
            float band = min(32.0, edge * 0.5);
            fade = built > 0.25 ? smoothstep(edge - band, edge, distanceXZ) : 1.0;
            // Keep a dark floor at terrain depth where the real bed is missing.
            // Only the outer fade and unbuilt columns take over surface depth.
            iceBacking = fade == 0.0;
            blendSurface = !iceBacking;
        } else if (material > 16) {
            fade = (1.0 - bedVisibility(distanceXZ, edge)) * smoothstep(8.0, 24.0, dist);
            if (built > 0.75 && fade == 0.0) discard;
            blendSurface = true;
        }
    }
#endif
    // Keep the opaque samples under the vanilla transition for the second
    // pass. Zero alpha prevents these hidden samples from resolving alone.
    bool hidden = built > 0.75 && !blendSurface && !iceBacking;
    if (hidden && (ice || material >= 16 || (flags & 1) == 0 || ((flags >> 4) & 7) > 1)) discard;
    bool bedOnly = built > 0.25 && !blendSurface;
    if (!ice && material < 16 && material != 2 && texel.a < 0.5) discard;
    vec3 color = texel.rgb * surface;
    float coverage = hidden ? 0.0 : 1.0;
    vec3 layer = color;
    float alpha = texel.a;
    if (ice) {
        // Vanilla also draws water under the ice. Fold its approximate 70%
        // opacity into this layer so the bed doesn't brighten as we take over.
        vec3 underIce = vec3(0.16, 0.18, 0.24) * surface;
        color = bedOnly ? underIce : mix(underIce, layer, alpha);
        alpha = mix(alpha, 1.0, 0.70);
        layer = mix(underIce, layer, texel.a / alpha);
    } else if (material >= 16) {
        float depth = float(max(material - 16, 1));
        float shallow = exp2(-depth * 0.30);
        vec3 bed = mix(vec3(0.39, 0.45, 0.49), vec3(0.76, 0.77, 0.69), shallow);
        color = mix(color * vec3(0.88, 0.85, 0.77), bed * ColorModulator.a, 0.58 * shallow);
        // Match vanilla water where the cached layer meets the loaded chunks.
        float offshore = smoothstep(edge, edge + 180.0, distanceXZ);
        color *= mix(vec3(0.75, 0.79, 0.93), vec3(1.0), offshore);
        color = mix(color, ColorModulator.rgb, offshore * 0.24 * pow(1.0 - abs(relativePosition.y) / dist, 4.0));
        if (bedOnly) color = layer * vec3(0.28, 0.3, 0.34);
    }
#ifndef PACK_SKY
    if (blendSurface) {
#ifdef NEAR_WATER
        color = throughWater(color, layer, alpha, dist, distanceXZ);
#endif
        // Blend from the vanilla floor, applying the surface opacity only once.
        float opacity = mix(alpha, 1.0, fade);
        color = mix(layer * alpha, color, fade) / max(opacity, 0.001);
        // Alpha 1 identifies ordinary terrain. Surfaces store half their desired opacity.
        coverage = 0.5 * opacity;
    }
#endif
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

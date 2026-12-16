#version 330
#extension GL_ARB_separate_shader_objects : require
#include <minecraft:dynamictransforms.glsl>

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;
uniform sampler2D Scene;
uniform sampler2D Depth;

void main() {
    // Each current view ray, transformed back into the previous clip space, is
    // ray * currentW + offset. The cached reverse depth gives us previousW.
    vec4 ray = ModelViewMat * vec4(texCoord * 2.0 - 1.0, 0.0, 1.0);
    vec2 uv = 0.5 + 0.5 * ModelOffset.xy * ray.xy / ray.w;
    float d = texture(Depth, uv).r;
    if (ColorModulator.w != 0.0 || any(notEqual(ColorModulator.xy, vec2(0.0)))) {
        vec2 slope = 0.5 * ModelOffset.xy * (ColorModulator.xy - ray.xy * ColorModulator.w / ray.w);
        uv += slope * (d / 0.025);
        d = texture(Depth, uv).r;
    }
    fragColor = texture(Scene, uv);
#ifdef MISSING_BED
    if (fragColor.a == 0.0 || fragColor.a >= 0.5) discard;
    fragColor = vec4(fragColor.rgb * vec3(0.28, 0.3, 0.34), 1.0);
#else
    if (d == 0.0 || fragColor.a == 0.0) discard;
    float depth = d * ray.w / (1.0 - ColorModulator.w * (d / 0.025));
    if (fragColor.a < 0.75) {
        // Preserve the terrain depth convention in the cache. Only the final composite
        // owns the water surface, just ahead of the translucent mesh at the same height.
        float waterDepth = TextureMat[0].x * (depth / 0.025) * 1.005 + TextureMat[0].y;
        depth = max(depth, waterDepth);
        fragColor.a = min(1.0, fragColor.a * 2.0);
    }
    gl_FragDepth = depth;
#endif
}

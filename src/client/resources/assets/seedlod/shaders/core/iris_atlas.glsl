bool dh_hasTexture() { return iris_UsesModelUv != 2u; }

vec4 dh_sampleTexture() {
    vec2 lo = vec2(iris_TexId.x & 65535u, iris_TexId.x >> 16u) / 65535.0;
    vec2 hi = vec2(iris_TexId.y & 65535u, iris_TexId.y >> 16u) / 65535.0;
    vec2 span = hi - lo;
    bool model = (iris_UsesModelUv & 1u) != 0u;
    vec2 uv = model ? iris_ModelUv : lo + fract(iris_ModelUv) * span;
    vec2 gradient = model ? iris_ModelUv : iris_ModelUv * span;
    vec4 tile = textureGrad(dhBlockAtlas, uv, dFdx(gradient), dFdy(gradient));
    if ((iris_UsesModelUv & 4u) != 0u) tile.a = 1.0;
    else if (tile.a < ((iris_UsesModelUv & 8u) != 0u ? 0.5 : 0.1)) discard;
    return tile;
}

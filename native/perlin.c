// Four float lanes on baseline x86-64 (SSE2) and ARM64 (NEON).
// Compile without reassociation or contraction to match Java's rounding.
typedef float Vec __attribute__((ext_vector_type(4)));

static inline Vec load4(const float *src) {
    Vec v;
    __builtin_memcpy(&v, src, sizeof v);
    return v;
}

static inline Vec fade(Vec t) {
    return t * t * t * (t * (t * 6.f - 15.f) + 10.f);
}

#ifdef _WIN32
int _fltused = 0; // No CRT.
__declspec(dllexport)
#endif
void seedlod_span(float *out, const float *dx, const float *dz,
                  const float *cx, const float *cy, const float *cz,
                  int start, int offset, int count, float amp, int k00, int k10, int k01, int k11) {
    for (int i = 0; i < count; i += 4) {
        Vec x = load4(dx + offset + i), z = load4(dz + offset + i);
        Vec x1 = x - 1.f, z1 = z - 1.f;
        Vec a = cx[k00] * x  + cz[k00] * z  + cy[k00];
        Vec b = cx[k10] * x1 + cz[k10] * z  + cy[k10];
        Vec c = cx[k01] * x  + cz[k01] * z1 + cy[k01];
        Vec d = cx[k11] * x1 + cz[k11] * z1 + cy[k11];
        Vec fx = fade(x);
        Vec lo = a + fx * (b - a), hi = c + fx * (d - c);
        Vec value = load4(out + start + i) + amp * (lo + fade(z) * (hi - lo));
        __builtin_memcpy(out + start + i, &value, sizeof value);
    }
}

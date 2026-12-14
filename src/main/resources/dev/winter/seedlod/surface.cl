// Keep the operation order of FastBlendedNoise, including at the density zero crossing.
#pragma OPENCL FP_CONTRACT OFF

typedef struct {
    float amp, remaining;
    float perm[512];
} Octave;

typedef struct {
    global const Octave *octaves;
    global const float4 *axes;
    int nx, nz, ny, x, z, mainCount, limitCount;
} Column;

float gradient(int h, float x, float y, float z) {
    h &= 15;
    float u = h < 8 ? x : y;
    float v = h < 4 ? y : z;
    // Gradients 12 and 14 use the sign on X, with positive Y.
    if (h == 12 || h == 14) return y + (h == 12 ? x : -x);
    return ((h & 1) ? -u : u) + ((h & 2) ? -v : v);
}

float blend(float a, float b, float t) { return a + t * (b - a); }

float octave(Column c, int i, int y) {
    global const Octave *o = c.octaves + i;
    global const float4 *a = c.axes + i * (c.nx + c.nz + c.ny);
    float4 X = a[c.x], Z = a[c.nx + c.z], Y = a[c.nx + c.nz + y];
    global const float *p = o->perm;
    int u = (int)X.x + (int)Y.x, v = (int)X.y + (int)Y.x;
    int a00 = (int)p[u] + (int)Z.x, a10 = (int)p[v] + (int)Z.x;
    int a01 = (int)p[u+1] + (int)Z.x, a11 = (int)p[v+1] + (int)Z.x;
    float dx = X.z, dy = Y.z, dz = Z.z;
    float x00 = blend(gradient((int)p[a00], dx, dy, dz), gradient((int)p[a10], dx-1, dy, dz), X.w);
    float x10 = blend(gradient((int)p[a01], dx, dy-1, dz), gradient((int)p[a11], dx-1, dy-1, dz), X.w);
    float x01 = blend(gradient((int)p[a00+1], dx, dy, dz-1), gradient((int)p[a10+1], dx-1, dy, dz-1), X.w);
    float x11 = blend(gradient((int)p[a01+1], dx, dy-1, dz-1), gradient((int)p[a11+1], dx-1, dy-1, dz-1), X.w);
    return o->amp * blend(blend(x00, x10, Y.w), blend(x01, x11, Y.w), Z.w);
}

float alpha(Column c, int y) {
    float sum = 0.5f;
    for (int i = 0; i < c.mainCount; i++) {
        sum += octave(c, i, y);
        float rem = i+1 == c.mainCount ? 0 : c.octaves[i+1].remaining;
        if (sum + rem <= 0) return 0;
        if (sum - rem >= 1) return 1;
    }
    return clamp(sum, 0.0f, 1.0f);
}

// Fine cells need density for trilinear interpolation. Coarse columns only need the sign.
float density(Column c, int y, float s, float tol, float relative, bool coarse) {
    if (coarse && fabs(s) > c.octaves[c.mainCount].remaining) return s;
    float t = alpha(c, y);
    bool single = t <= 0 || t >= 1;
    float lo = coarse && single ? s : 0.0f, hi = 0.0f;
    float value = s;
    for (int i = c.mainCount; i < c.mainCount + c.limitCount; i++) {
        float rem = c.octaves[i].remaining;
        if (rem <= tol + fabs(value) * relative) break;
        if (coarse && (value + rem <= 0 || value - rem > 0)) break;
        if (single) {
            lo += octave(c, t <= 0 ? i : i + c.limitCount, y);
            value = coarse ? lo : s + lo;
        } else {
            lo += octave(c, i, y);
            hi += octave(c, i + c.limitCount, y);
            value = coarse ? (s + lo) + t * (hi - lo) : s + blend(lo, hi, t);
        }
    }
    return value;
}

float shape(float grad, float2 params) {
    float d = (grad + params.x) * params.y;
    return d < 0 ? d : d * 4;
}

kernel void surface(global const Octave *octaves, global const float *input, global float *output) {
    int id = get_global_id(0);
    int nx = (int)input[0], nz = (int)input[1], ny = (int)input[2], level = (int)input[3];
    int col = level < 2 ? id / ny : id;
    float4 params = vload4(col, input + 8);
    global const float *grad = input + 8 + 4 * nx * nz;
    Column c = {octaves, (global const float4 *)(grad + ((ny+3)&~3)),
                nx, nz, ny, col % nx, col / nx, (int)input[4], (int)input[5]};
    if (level < 2) {
        int y = id % ny;
        float s = shape(grad[y], params.xy);
        float margin = level == 0 ? 0.88f : 0.72f;
        output[id] = fabs(s) > margin ? s : density(c, y, s, level == 0 ? 0.003f : 0.012f,
                                                     level == 0 ? 0.03f : 0.07f, false);
        return;
    }

    // Walk from the estimated surface toward the first change of sign. For rare gaps or
    // clamped samples let the CPU evaluate the original column, including its overhang mask.
    int low = (int)params.w & 255, high = (int)params.w >> 8;
    int est = (int)params.z, top = -1, checked = est;
    float tol = level == 2 ? 0.008f : 0.015f;
    output[id] = -2;
    for (int y = est; y >= low && y <= high; ) {
        if (isnan(grad[y])) return;
        bool solid = density(c, y, shape(grad[y], params.xy), tol, 0, true) > 0;
        if (solid) {
            top = y;
            if (y < est) { checked = y; break; }
            y++;
        } else {
            if (y > est) break;
            y--;
        }
    }
    if (top < 0) { output[id] = low - 1; return; }
    for (int y = checked - 1; y >= low && y >= top - (int)input[6]; y--) {
        if (isnan(grad[y]) || density(c, y, shape(grad[y], params.xy), tol, 0, true) <= 0) return;
    }
    output[id] = top;
}

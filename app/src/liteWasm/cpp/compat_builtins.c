// 少量 compiler-rt 64 位除法辅助函数及 libm 取整函数，保证 x86/ARM 32 位共享库
// 只依赖 bionic libc.so，不依赖 libm.so / 额外运行时。
#include <stddef.h>
#include <stdint.h>
#include <string.h>

typedef unsigned long long u64;
typedef long long i64;

int bcmp(const void* a, const void* b, size_t n) {
    const unsigned char* pa = (const unsigned char*)a;
    const unsigned char* pb = (const unsigned char*)b;
    for (size_t i = 0; i < n; i++) {
        if (pa[i] != pb[i]) return 1;
    }
    return 0;
}

double trunc(double x) {
    uint64_t u;
    memcpy(&u, &x, 8);
    uint64_t sign = u & 0x8000000000000000ULL;
    int exp = (int)((u >> 52) & 0x7ff);
    if (exp == 0x7ff) return x;
    int e = exp - 1023;
    if (e < 0) {
        u = sign;
        memcpy(&x, &u, 8);
        return x;
    }
    if (e >= 52) return x;
    uint64_t mask = (1ULL << (52 - e)) - 1ULL;
    u = sign | (u & ~mask);
    memcpy(&x, &u, 8);
    return x;
}

double floor(double x) {
    double t = trunc(x);
    if (t == x || x >= 0.0) return t;
    return t - 1.0;
}

double ceil(double x) {
    double t = trunc(x);
    if (t == x || x <= 0.0) return t;
    return t + 1.0;
}

double rint(double x) {
    if (!(x == x)) return x;
    double t = trunc(x);
    if (t == x) return x;
    double ax = x < 0.0 ? -x : x;
    if (ax >= 4503599627370496.0) return x;
    double diff = x - t;
    if (diff > 0.5) return t + 1.0;
    if (diff < -0.5) return t - 1.0;
    uint64_t u;
    memcpy(&u, &t, 8);
    int exp = (int)((u >> 52) & 0x7ff);
    int e = exp - 1023;
    int bit = 0;
    if (e >= 0 && e < 52) {
        uint64_t frac = u & 0xfffffffffffffULL;
        bit = (int)(((frac | (1ULL << 52)) >> (52 - e)) & 1ULL);
    }
    if (bit) return diff > 0.0 ? t + 1.0 : t - 1.0;
    return t;
}

float truncf(float x) {
    uint32_t u;
    memcpy(&u, &x, 4);
    uint32_t sign = u & 0x80000000u;
    int exp = (int)((u >> 23) & 0xff);
    if (exp == 0xff) return x;
    int e = exp - 127;
    if (e < 0) {
        u = sign;
        memcpy(&x, &u, 4);
        return x;
    }
    if (e >= 23) return x;
    uint32_t mask = (1u << (23 - e)) - 1u;
    u = sign | (u & ~mask);
    memcpy(&x, &u, 4);
    return x;
}

float floorf(float x) {
    float t = truncf(x);
    if (t == x || x >= 0.0f) return t;
    return t - 1.0f;
}

float ceilf(float x) {
    float t = truncf(x);
    if (t == x || x <= 0.0f) return t;
    return t + 1.0f;
}

float rintf(float x) {
    if (!(x == x)) return x;
    float t = truncf(x);
    if (t == x) return x;
    float ax = x < 0.0f ? -x : x;
    if (ax >= 8388608.0f) return x;
    float diff = x - t;
    if (diff > 0.5f) return t + 1.0f;
    if (diff < -0.5f) return t - 1.0f;
    uint32_t u;
    memcpy(&u, &t, 4);
    int exp = (int)((u >> 23) & 0xff);
    int e = exp - 127;
    int bit = 0;
    if (e >= 0 && e < 23) {
        uint32_t frac = u & 0x7fffffu;
        bit = (int)(((frac | (1u << 23)) >> (23 - e)) & 1u);
    }
    if (bit) return diff > 0.0f ? t + 1.0f : t - 1.0f;
    return t;
}

u64 __udivmoddi4(u64 a, u64 b, u64* rem) {
    if (b == 0) {
        if (rem) *rem = 0;
        return 0;
    }
    u64 q = 0;
    u64 r = 0;
    for (int i = 63; i >= 0; i--) {
        r = (r << 1) | ((a >> i) & 1ULL);
        if (r >= b) {
            r -= b;
            q |= (1ULL << i);
        }
    }
    if (rem) *rem = r;
    return q;
}

u64 __udivdi3(u64 a, u64 b) {
    return __udivmoddi4(a, b, (u64*)0);
}

u64 __umoddi3(u64 a, u64 b) {
    u64 r = 0;
    __udivmoddi4(a, b, &r);
    return r;
}

i64 __divdi3(i64 a, i64 b) {
    int neg = 0;
    u64 ua, ub;
    if (a < 0) { ua = (u64)(-(a + 1)) + 1; neg = !neg; } else { ua = (u64)a; }
    if (b < 0) { ub = (u64)(-(b + 1)) + 1; neg = !neg; } else { ub = (u64)b; }
    u64 q = __udivmoddi4(ua, ub, (u64*)0);
    return neg ? -(i64)q : (i64)q;
}

i64 __moddi3(i64 a, i64 b) {
    int neg = 0;
    u64 ua, ub;
    if (a < 0) { ua = (u64)(-(a + 1)) + 1; neg = 1; } else { ua = (u64)a; }
    if (b < 0) { ub = (u64)(-(b + 1)) + 1; } else { ub = (u64)b; }
    u64 r = 0;
    __udivmoddi4(ua, ub, &r);
    return neg ? -(i64)r : (i64)r;
}

i64 __divmoddi4(i64 a, i64 b, i64* rem) {
    i64 q = __divdi3(a, b);
    if (rem) *rem = __moddi3(a, b);
    return q;
}

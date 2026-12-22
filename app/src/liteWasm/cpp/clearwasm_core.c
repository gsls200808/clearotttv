// lite-wasm 包的原生 WASM 运行时核心（wasm3）。
// 每次调用都重新实例化 wasm 模块，与网页端 migu.js / ysp.js 的行为保持一致。
#include "clearwasm_core.h"
#include "wasm3.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#if defined(_WIN32) || defined(_WIN64)
#include <time.h>
#else
// 直接用 bionic 的 time 符号，避免 musl 头文件把 time 重定向为 Android 旧版本不存在的 __time64
extern long time(long*);
#endif

#define CW_MAX_HANDLES 512
#define CW_KG_HANDLE_BASE 132

typedef struct {
    int is_string;
    const uint8_t* ptr;
    size_t len;
} KgHandle;

typedef struct {
    const uint8_t* vals[5];
    size_t lens[5];
    KgHandle handles[CW_MAX_HANDLES];
    uint32_t next;
    IM3Function fnMalloc;
} KgState;

typedef struct Inst {
    struct ClearWasm* holder;
    IM3Environment env;
    IM3Runtime runtime;
    IM3Module module;
    KgState kg;
} Inst;

typedef struct ClearWasm {
    int kind;
    uint8_t* wasm;
    size_t wasm_len;
    uint8_t* patches;
    size_t patches_len;
} ClearWasm;

static char g_last_error[512];
static int64_t g_test_time_ms = 0;

static void set_err(const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(g_last_error, sizeof(g_last_error), fmt, ap);
    va_end(ap);
}

const char* cw_last_error(void) {
    return g_last_error;
}

void cw_set_test_time_ms(int64_t ms) {
    g_test_time_ms = ms;
}

void cw_free_buf(uint8_t* buf) {
    free(buf);
}

static uint32_t rd32(const uint8_t* p) {
    uint32_t v;
    memcpy(&v, p, sizeof(v));
    return v;
}

static void wr32(uint8_t* p, uint32_t v) {
    memcpy(p, &v, sizeof(v));
}

static uint8_t* dup_bytes(const uint8_t* src, size_t len) {
    uint8_t* out = (uint8_t*)malloc(len ? len : 1);
    if (!out) {
        set_err("out of memory");
        return NULL;
    }
    if (len) memcpy(out, src, len);
    return out;
}

static uint8_t* get_mem(Inst* in, size_t* size) {
    size_t s = 0;
    uint8_t* p = m3_GetMemory(in->module, &s, 0);
    if (!p || s == 0) {
        set_err("wasm memory unavailable");
        return NULL;
    }
    if (size) *size = s;
    return p;
}

static uint8_t* read_cstr(Inst* in, uint32_t ptr, size_t* out_len) {
    size_t sz = 0;
    uint8_t* mem = get_mem(in, &sz);
    if (!mem) return NULL;
    if ((size_t)ptr >= sz) {
        set_err("string pointer out of range");
        return NULL;
    }
    size_t n = 0;
    while ((size_t)ptr + n < sz && mem[ptr + n]) n++;
    uint8_t* out = dup_bytes(mem + ptr, n);
    if (out) *out_len = n;
    return out;
}

static void inst_close(Inst* in) {
    if (in->runtime) m3_FreeRuntime(in->runtime);
    if (in->env) m3_FreeEnvironment(in->env);
    in->runtime = NULL;
    in->env = NULL;
    in->module = NULL;
}

static int inst_open(Inst* in, ClearWasm* h) {
    memset(in, 0, sizeof(*in));
    in->holder = h;
    in->env = m3_NewEnvironment();
    if (!in->env) {
        set_err("m3_NewEnvironment failed");
        return 0;
    }
    in->runtime = m3_NewRuntime(in->env, 512 * 1024, in);
    if (!in->runtime) {
        set_err("m3_NewRuntime failed");
        inst_close(in);
        return 0;
    }
    M3Result r = m3_ParseModule(in->env, &in->module, h->wasm, (uint32_t)h->wasm_len);
    if (r) {
        set_err("wasm parse failed: %s", r ? r : "unknown");
        in->module = NULL;
        inst_close(in);
        return 0;
    }
    r = m3_LoadModule(in->runtime, in->module);
    if (r) {
        set_err("wasm load failed: %s", r ? r : "unknown");
        in->module = NULL;
        inst_close(in);
        return 0;
    }
    return 1;
}

static int find_fn(Inst* in, const char* name, IM3Function* out) {
    M3Result r = m3_FindFunctionIn(out, in->module, name);
    if (r) {
        set_err("export %s not found: %s", name, r ? r : "unknown");
        return 0;
    }
    return 1;
}

static int link_ex(Inst* in, const char* mod, const char* name, const char* sig, M3RawCall fn) {
    M3Result r = m3_LinkRawFunctionEx(in->module, mod, name, sig, fn, in);
    if (r) {
        set_err("link %s.%s failed: %s", mod, name, r ? r : "unknown");
        return 0;
    }
    return 1;
}

static int link_plain(Inst* in, const char* mod, const char* name, const char* sig, M3RawCall fn) {
    M3Result r = m3_LinkRawFunction(in->module, mod, name, sig, fn);
    if (r) {
        set_err("link %s.%s failed: %s", mod, name, r ? r : "unknown");
        return 0;
    }
    return 1;
}

static int call_i32(Inst* in, IM3Function f, uint32_t argc, const uint32_t* args, uint32_t* out) {
    uint32_t vals[8];
    const void* ptrs[8];
    if (argc > 8) {
        set_err("too many args");
        return 0;
    }
    for (uint32_t i = 0; i < argc; i++) {
        vals[i] = args[i];
        ptrs[i] = &vals[i];
    }
    M3Result r = m3_Call(f, argc, argc ? ptrs : NULL);
    if (r) {
        set_err("wasm call failed: %s", r);
        return 0;
    }
    if (m3_GetRetCount(f) != 1) {
        set_err("wasm function has no i32 result");
        return 0;
    }
    uint32_t v = 0;
    const void* rp[1] = {&v};
    r = m3_GetResults(f, 1, rp);
    if (r) {
        set_err("wasm result failed: %s", r);
        return 0;
    }
    if (out) *out = v;
    return 1;
}

static int call_void(Inst* in, IM3Function f, uint32_t argc, const uint32_t* args) {
    uint32_t vals[8];
    const void* ptrs[8];
    if (argc > 8) {
        set_err("too many args");
        return 0;
    }
    for (uint32_t i = 0; i < argc; i++) {
        vals[i] = args[i];
        ptrs[i] = &vals[i];
    }
    M3Result r = m3_Call(f, argc, argc ? ptrs : NULL);
    if (r) {
        set_err("wasm call failed: %s", r);
        return 0;
    }
    return 1;
}

// ---------------- p83 ----------------

static uint32_t current_unix_seconds(void) {
    if (g_test_time_ms > 0) return (uint32_t)(g_test_time_ms / 1000);
    long t = time(NULL);
    return (uint32_t)t;
}

m3ApiRawFunction(cw_p83_time) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, ptr)
    uint32_t t = current_unix_seconds();
    size_t sz = m3_GetMemorySizeAt(_mem);
    if ((size_t)ptr + 8 <= sz) {
        wr32((uint8_t*)_mem + ptr, t);
        wr32((uint8_t*)_mem + ptr + 4, 0);
    }
    m3ApiReturn(t)
}

m3ApiRawFunction(cw_p83_assert_fail) {
    (void)_sp;
    (void)_mem;
    m3ApiTrap("p83 wasm assert_fail")
}

m3ApiRawFunction(cw_p83_resize_heap) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, size)
    Inst* in = (Inst*)_ctx->userdata;
    size_t cur = m3_GetMemorySize(in->module, 0);
    m3ApiReturn((size_t)size <= cur ? 1 : 0)
}

m3ApiRawFunction(cw_p83_memcpy_big) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, dest)
    m3ApiGetArg(uint32_t, src)
    m3ApiGetArg(uint32_t, num)
    size_t sz = m3_GetMemorySizeAt(_mem);
    if ((size_t)dest > sz || (size_t)src > sz ||
        (size_t)num > sz - dest || (size_t)num > sz - src) {
        m3ApiTrap("p83 memcpy out of bounds")
    }
    if (num) memmove((uint8_t*)_mem + dest, (uint8_t*)_mem + src, num);
    m3ApiReturn(dest)
}

m3ApiRawFunction(cw_p83_set_temp_ret0) {
    (void)_sp;
    (void)_mem;
    m3ApiSuccess()
}

m3ApiRawFunction(cw_p83_fd_write) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, a)
    m3ApiGetArg(uint32_t, b)
    m3ApiGetArg(uint32_t, c)
    m3ApiGetArg(uint32_t, d)
    (void)a; (void)b; (void)c;
    size_t sz = m3_GetMemorySizeAt(_mem);
    if ((size_t)d + 4 <= sz) wr32((uint8_t*)_mem + d, 0);
    m3ApiReturn(0)
}

static int p83_link(Inst* in) {
    if (!link_ex(in, "env", "time", "i(i)", cw_p83_time)) return 0;
    if (!link_ex(in, "env", "__assert_fail", "v(iiii)", cw_p83_assert_fail)) return 0;
    if (!link_ex(in, "env", "emscripten_resize_heap", "i(i)", cw_p83_resize_heap)) return 0;
    if (!link_ex(in, "env", "emscripten_memcpy_big", "i(iii)", cw_p83_memcpy_big)) return 0;
    if (!link_ex(in, "env", "setTempRet0", "v(i)", cw_p83_set_temp_ret0)) return 0;
    if (!link_ex(in, "wasi_snapshot_preview1", "fd_write", "i(iiii)", cw_p83_fd_write)) return 0;
    return 1;
}

uint8_t* cw_p83_call(void* handle, const uint8_t* func_name, size_t func_name_len,
                     const uint8_t** args, const size_t* arg_lens, int argc,
                     size_t* out_len) {
    ClearWasm* h = (ClearWasm*)handle;
    if (!h || h->kind != CW_KIND_P83 || !func_name || func_name_len == 0 || func_name_len > 60 || argc < 0 || argc > 8) {
        set_err("invalid p83 call");
        return NULL;
    }
    char name[64];
    memcpy(name, func_name, func_name_len);
    name[func_name_len] = 0;

    Inst in;
    if (!inst_open(&in, h)) return NULL;
    if (!p83_link(&in)) {
        inst_close(&in);
        return NULL;
    }
    IM3Function fnMalloc = NULL;
    if (!find_fn(&in, "malloc", &fnMalloc)) {
        inst_close(&in);
        return NULL;
    }
    IM3Function target = NULL;
    if (!find_fn(&in, name, &target)) {
        inst_close(&in);
        return NULL;
    }
    if ((int)m3_GetArgCount(target) != argc) {
        set_err("p83 %s expects %u args, got %d", name, m3_GetArgCount(target), argc);
        inst_close(&in);
        return NULL;
    }

    uint32_t ptrs[8];
    for (int i = 0; i < argc; i++) {
        if (arg_lens[i] > 0x7fffffff) {
            set_err("p83 arg too large");
            inst_close(&in);
            return NULL;
        }
        uint32_t alloc = (uint32_t)(arg_lens[i] + 1);
        uint32_t ptr = 0;
        if (!call_i32(&in, fnMalloc, 1, &alloc, &ptr)) {
            inst_close(&in);
            return NULL;
        }
        size_t sz = 0;
        uint8_t* mem = get_mem(&in, &sz);
        if (!mem || ptr == 0 || (size_t)ptr + alloc > sz) {
            set_err("p83 malloc failed");
            inst_close(&in);
            return NULL;
        }
        if (arg_lens[i]) memcpy(mem + ptr, args[i], arg_lens[i]);
        mem[ptr + arg_lens[i]] = 0;
        ptrs[i] = ptr;
    }

    uint32_t ret = 0;
    if (!call_i32(&in, target, (uint32_t)argc, ptrs, &ret)) {
        inst_close(&in);
        return NULL;
    }
    uint8_t* out = NULL;
    size_t outLen = 0;
    if (ret != 0) {
        out = read_cstr(&in, ret, &outLen);
    } else {
        out = dup_bytes((const uint8_t*)"", 0);
    }
    inst_close(&in);
    if (!out) return NULL;
    *out_len = outLen;
    return out;
}

// ---------------- gateway-crypto ----------------

m3ApiRawFunction(cw_wbg_drop_ref) {
#ifdef CW_TRACE
    fprintf(stderr, "[gw] drop_ref\n");
#endif
    (void)_sp;
    (void)_mem;
    m3ApiSuccess()
}

m3ApiRawFunction(cw_wbg_string_new) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, p)
    m3ApiGetArg(uint32_t, l)
#ifdef CW_TRACE
    fprintf(stderr, "[gw] string_new p=%u l=%u\n", p, l);
#endif
    (void)p; (void)l;
    m3ApiReturn(0)
}

m3ApiRawFunction(cw_wbg_debug_string) {
    m3ApiGetArg(uint32_t, n)
    m3ApiGetArg(uint32_t, p)
#ifdef CW_TRACE
    fprintf(stderr, "[gw] debug_string n=%u p=%u\n", n, p);
#endif
    (void)p;
    size_t sz = m3_GetMemorySizeAt(_mem);
    if ((size_t)n + 8 <= sz) memset((uint8_t*)_mem + n, 0, 8);
    m3ApiSuccess()
}

static int gateway_link(Inst* in) {
    if (!link_plain(in, "wbg", "__wbindgen_object_drop_ref", "v(i)", cw_wbg_drop_ref)) return 0;
    if (!link_plain(in, "wbg", "__wbindgen_string_new", "i(ii)", cw_wbg_string_new)) return 0;
    if (!link_plain(in, "wbg", "__wbindgen_debug_string", "v(ii)", cw_wbg_debug_string)) return 0;
    return 1;
}

uint8_t* cw_gateway_decrypt(void* handle, const uint8_t* input, size_t input_len,
                            size_t* out_len) {
    ClearWasm* h = (ClearWasm*)handle;
    if (!h || h->kind != CW_KIND_GATEWAY || input_len > 0x7fffffff) {
        set_err("invalid gateway call");
        return NULL;
    }
    Inst in;
    if (!inst_open(&in, h)) return NULL;
    if (!gateway_link(&in)) {
        inst_close(&in);
        return NULL;
    }
    IM3Function fnMalloc = NULL, fnAddStack = NULL, fnDecrypt = NULL;
    if (!find_fn(&in, "__wbindgen_malloc", &fnMalloc) ||
        !find_fn(&in, "__wbindgen_add_to_stack_pointer", &fnAddStack) ||
        !find_fn(&in, "gateway_decrypt", &fnDecrypt)) {
        inst_close(&in);
        return NULL;
    }

    uint8_t* result = NULL;
    size_t result_len = 0;
    uint32_t mArgs[2] = {(uint32_t)input_len, 1};
    uint32_t p = 0;
    if (!call_i32(&in, fnMalloc, 2, mArgs, &p)) goto done;
    {
        size_t sz = 0;
        uint8_t* mem = get_mem(&in, &sz);
        if (!mem || (size_t)p + input_len > sz) {
            set_err("gateway malloc failed");
            goto done;
        }
        if (input_len) memcpy(mem + p, input, input_len);

        uint32_t sp = 0;
        uint32_t neg = (uint32_t)(int32_t)-16;
        if (!call_i32(&in, fnAddStack, 1, &neg, &sp)) goto done;
        uint32_t dArgs[5] = {sp, p, (uint32_t)input_len, 0, 0};
        if (!call_void(&in, fnDecrypt, 5, dArgs)) goto done;

        mem = get_mem(&in, &sz);
        if (!mem || (size_t)sp + 12 > sz) {
            set_err("gateway result pointer invalid");
            goto done;
        }
        uint32_t op = rd32(mem + sp);
        uint32_t ol = rd32(mem + sp + 4);
        uint32_t err = rd32(mem + sp + 8);
#ifdef CW_TRACE
        fprintf(stderr, "[gw] p=%u sp=%u op=%u ol=%u err=%u inlen=%zu\n", p, sp, op, ol, err, input_len);
#endif
        uint32_t pos = 16;
        uint32_t ignored = 0;
        call_i32(&in, fnAddStack, 1, &pos, &ignored);
        if (err != 0) {
            set_err("gateway_decrypt error %u", err);
            goto done;
        }
        if (op != 0 && ol != 0) {
            if ((size_t)op + ol > sz) {
                set_err("gateway result out of range");
                goto done;
            }
            result = dup_bytes(mem + op, ol);
            if (!result) goto done;
            result_len = ol;
        } else {
            result = dup_bytes((const uint8_t*)"", 0);
            result_len = 0;
        }
    }

done:
    inst_close(&in);
    if (result) *out_len = result_len;
    return result;
}

// ---------------- mgprtcl ----------------

// 显式编写 12 个宿主回调
m3ApiRawFunction(cw_mg_a_a) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_b) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_c) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_d) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(1) }
m3ApiRawFunction(cw_mg_a_e) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_f) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_g) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_h) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_i) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_j) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_k) { m3ApiReturnType(uint32_t) (void)_sp; (void)_mem; m3ApiReturn(0) }
m3ApiRawFunction(cw_mg_a_l) { (void)_sp; (void)_mem; m3ApiSuccess() }

static int mg_link(Inst* in) {
    if (!link_plain(in, "a", "a", "i(i)", cw_mg_a_a)) return 0;
    if (!link_plain(in, "a", "b", "i(iiii)", cw_mg_a_b)) return 0;
    if (!link_plain(in, "a", "c", "i(iii)", cw_mg_a_c)) return 0;
    if (!link_plain(in, "a", "d", "i()", cw_mg_a_d)) return 0;
    if (!link_plain(in, "a", "e", "i(iii)", cw_mg_a_e)) return 0;
    if (!link_plain(in, "a", "f", "i()", cw_mg_a_f)) return 0;
    if (!link_plain(in, "a", "g", "i(iiii)", cw_mg_a_g)) return 0;
    if (!link_plain(in, "a", "h", "i(iii)", cw_mg_a_h)) return 0;
    if (!link_plain(in, "a", "i", "i(iiii)", cw_mg_a_i)) return 0;
    if (!link_plain(in, "a", "j", "i(i)", cw_mg_a_j)) return 0;
    if (!link_plain(in, "a", "k", "i(iIii)", cw_mg_a_k)) return 0;
    if (!link_plain(in, "a", "l", "v(iiii)", cw_mg_a_l)) return 0;
    return 1;
}

typedef struct {
    uint32_t ptr;
    uint32_t len;
} MgBuf;

static int mg_apply_patches(Inst* in, const ClearWasm* h) {
    if (!h->patches || h->patches_len < 4) return 1;
    const uint8_t* p = h->patches;
    size_t n = h->patches_len;
    uint32_t count = rd32(p);
    size_t off = 4;
    size_t sz = 0;
    uint8_t* mem = get_mem(in, &sz);
    if (!mem) return 0;
    for (uint32_t i = 0; i < count; i++) {
        if (off + 8 > n) {
            set_err("mg patch blob truncated");
            return 0;
        }
        uint32_t start = rd32(p + off);
        uint32_t len = rd32(p + off + 4);
        off += 8;
        if (off + len > n) {
            set_err("mg patch data truncated");
            return 0;
        }
        if ((size_t)start + len > sz) {
            set_err("mg patch out of memory bounds");
            return 0;
        }
        if (len) memcpy(mem + start, p + off, len);
        off += len;
    }
    return 1;
}

static int mg_write_buf(Inst* in, IM3Function fnP, const uint8_t* data, size_t len, MgBuf* out) {
    if (len > 0x7fffffff) {
        set_err("mg arg too large");
        return 0;
    }
    uint32_t alloc = (uint32_t)(len + 1);
    uint32_t ptr = 0;
    if (!call_i32(in, fnP, 1, &alloc, &ptr)) return 0;
    size_t sz = 0;
    uint8_t* mem = get_mem(in, &sz);
    if (!mem || ptr == 0 || (size_t)ptr + alloc > sz) {
        set_err("mg malloc failed");
        return 0;
    }
    if (len) memcpy(mem + ptr, data, len);
    mem[ptr + len] = 0;
    out->ptr = ptr;
    out->len = (uint32_t)len;
    return 1;
}

uint8_t* cw_mg_replay(void* handle, const uint8_t** args, const size_t* arg_lens, size_t* out_len) {
    ClearWasm* h = (ClearWasm*)handle;
    if (!h || h->kind != CW_KIND_MGPRTCL) {
        set_err("invalid mgprtcl call");
        return NULL;
    }
    Inst in;
    if (!inst_open(&in, h)) return NULL;
    if (!mg_link(&in) || !mg_apply_patches(&in, h)) {
        inst_close(&in);
        return NULL;
    }
    IM3Function fnP = NULL, fnT = NULL, fnC = NULL, fnB = NULL, fnV = NULL, fnD = NULL;
    IM3Function fnA = NULL, fnU = NULL, fnF = NULL, fnZ = NULL, fnW = NULL, fnE = NULL;
    if (!find_fn(&in, "p", &fnP) || !find_fn(&in, "t", &fnT) || !find_fn(&in, "C", &fnC) ||
        !find_fn(&in, "B", &fnB) || !find_fn(&in, "v", &fnV) || !find_fn(&in, "D", &fnD) ||
        !find_fn(&in, "A", &fnA) || !find_fn(&in, "u", &fnU) || !find_fn(&in, "F", &fnF) ||
        !find_fn(&in, "z", &fnZ) || !find_fn(&in, "w", &fnW) || !find_fn(&in, "E", &fnE)) {
        inst_close(&in);
        return NULL;
    }

    uint8_t* result = NULL;
    size_t result_len = 0;
    uint32_t o = 84216;
    MgBuf bPid = {0}, bTs = {0}, bUid = {0}, bPu = {0}, bCh = {0}, bFac = {0}, bMode = {0};
    uint32_t pN = 0, pDd = 0;

    if (!mg_write_buf(&in, fnP, args[0], arg_lens[0], &bPid)) goto done;
    if (!mg_write_buf(&in, fnP, args[1], arg_lens[1], &bTs)) goto done;
    if (!mg_write_buf(&in, fnP, args[2], arg_lens[2], &bUid)) goto done;
    if (!mg_write_buf(&in, fnP, args[3], arg_lens[3], &bPu)) goto done;
    if (!mg_write_buf(&in, fnP, args[4], arg_lens[4], &bCh)) goto done;
    if (!mg_write_buf(&in, fnP, args[5], arg_lens[5], &bFac)) goto done;
    if (!mg_write_buf(&in, fnP, args[6], arg_lens[6], &bMode)) goto done;

    {
        uint32_t a128 = 128;
        if (!call_i32(&in, fnP, 1, &a128, &pN)) goto done;
        if (!call_i32(&in, fnP, 1, &a128, &pDd)) goto done;
    }

    {
        uint32_t a[5];
        a[0] = o; a[1] = bPid.ptr; a[2] = bPid.len;
        if (!call_i32(&in, fnT, 3, a, NULL)) goto done;
        a[0] = o; a[1] = bTs.ptr; a[2] = bTs.len;
        if (!call_i32(&in, fnC, 3, a, NULL)) goto done;
        a[0] = o; a[1] = bUid.ptr; a[2] = bUid.len;
        if (!call_i32(&in, fnB, 3, a, NULL)) goto done;
        a[0] = o; a[1] = 0; a[2] = 0;
        if (!call_i32(&in, fnV, 3, a, NULL)) goto done;
        if (!call_i32(&in, fnD, 3, a, NULL)) goto done;
        a[0] = o; a[1] = bPu.ptr; a[2] = bPu.len;
        if (!call_i32(&in, fnA, 3, a, NULL)) goto done;
        a[0] = o; a[1] = bCh.ptr; a[2] = bCh.len;
        if (!call_i32(&in, fnU, 3, a, NULL)) goto done;
        a[0] = o; a[1] = bFac.ptr; a[2] = bFac.len; a[3] = pN; a[4] = 128;
        if (!call_i32(&in, fnF, 5, a, NULL)) goto done;
    }

    {
        size_t nLen = 0;
        uint8_t* n = read_cstr(&in, pN, &nLen);
        if (!n) goto done;
        MgBuf vN = {0};
        int ok = mg_write_buf(&in, fnP, n, nLen, &vN);
        free(n);
        if (!ok) goto done;
        uint32_t a[3] = {o, vN.ptr, vN.len};
        if (!call_i32(&in, fnZ, 3, a, NULL)) goto done;
    }

    {
        uint32_t rc = 1;
        for (int k = 0; k < 20; k++) {
            uint32_t a[3] = {o, pDd, bMode.ptr};
            if (!call_i32(&in, fnW, 3, a, &rc)) goto done;
            if (rc == 0) break;
        }
        if (rc != 0) {
            set_err("mgReplay failed rc=%u", rc);
            goto done;
        }
    }

    result = read_cstr(&in, pDd, &result_len);
    if (result) {
        uint32_t a[3] = {o, pDd, 64};
        call_i32(&in, fnE, 3, a, NULL);
    }

done:
    inst_close(&in);
    if (result) *out_len = result_len;
    return result;
}

// ---------------- ysp keygen ----------------

static int bytes_eq(const uint8_t* p, size_t n, const char* s) {
    size_t sl = strlen(s);
    return n == sl && memcmp(p, s, n) == 0;
}

m3ApiRawFunction(cw_kg_get) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, p)
    m3ApiGetArg(uint32_t, l)
    Inst* in = (Inst*)_ctx->userdata;
    size_t sz = m3_GetMemorySizeAt(_mem);
    const uint8_t* base = (const uint8_t*)_mem;
    const uint8_t* val = NULL;
    size_t vlen = 0;
    int isString = 0;

    if ((size_t)p <= sz && (size_t)l <= sz - p) {
        const uint8_t* key = base + p;
        if (bytes_eq(key, l, "window.location.host")) {
            val = (const uint8_t*)"www.yangshipin.cn";
            vlen = 17;
            isString = 1;
        } else if (bytes_eq(key, l, "window.location.protocol")) {
            val = (const uint8_t*)"https:";
            vlen = 6;
            isString = 1;
        } else {
            size_t start = 0;
            for (size_t i = 0; i < l; i++) {
                if (key[i] == '.') start = i + 1;
            }
            const uint8_t* suf = key + start;
            size_t sl = l - start;
            if (bytes_eq(suf, sl, "yspappid")) {
                val = in->kg.vals[0]; vlen = in->kg.lens[0]; isString = 1;
            } else if (bytes_eq(suf, sl, "guid")) {
                val = in->kg.vals[1]; vlen = in->kg.lens[1]; isString = 1;
            } else if (bytes_eq(suf, sl, "token")) {
                val = in->kg.vals[2]; vlen = in->kg.lens[2]; isString = 1;
            } else if (bytes_eq(suf, sl, "input")) {
                val = in->kg.vals[3]; vlen = in->kg.lens[3]; isString = 1;
            } else if (bytes_eq(suf, sl, "ts")) {
                val = in->kg.vals[4]; vlen = in->kg.lens[4]; isString = 1;
            } else if (bytes_eq(suf, sl, "version")) {
                val = (const uint8_t*)"v1"; vlen = 2; isString = 1;
            }
        }
    }

    uint32_t handle = in->kg.next;
    if (handle >= CW_MAX_HANDLES) {
        handle = CW_MAX_HANDLES - 1;
    } else {
        in->kg.next++;
    }
    if (handle >= CW_KG_HANDLE_BASE) {
        KgHandle* h = &in->kg.handles[handle];
        h->is_string = isString;
        h->ptr = isString ? val : NULL;
        h->len = isString ? vlen : 0;
    }
    m3ApiReturn(handle)
}

m3ApiRawFunction(cw_kg_string_get) {
    m3ApiGetArg(uint32_t, retptr)
    m3ApiGetArg(uint32_t, handle)
    Inst* in = (Inst*)_ctx->userdata;
    uint32_t ptr = 0;
    uint32_t len = 0;
    if (handle >= CW_KG_HANDLE_BASE && handle < CW_MAX_HANDLES) {
        KgHandle* h = &in->kg.handles[handle];
        if (h->is_string) {
            if (h->len > 0) {
                if (h->len > 0x7fffffff) m3ApiTrap("kg string too long")
                uint32_t mArgs[2] = {(uint32_t)h->len, 1};
                uint32_t mp = 0;
                if (!call_i32(in, in->kg.fnMalloc, 2, mArgs, &mp)) {
                    m3ApiTrap("kg string malloc failed")
                }
                size_t sz = 0;
                uint8_t* mem = get_mem(in, &sz);
                if (!mem || (size_t)mp + h->len > sz) m3ApiTrap("kg string malloc bounds")
                memcpy(mem + mp, h->ptr, h->len);
                ptr = mp;
                len = (uint32_t)h->len;
            }
        }
    }
    size_t sz = 0;
    uint8_t* mem = get_mem(in, &sz);
    if (!mem || (size_t)retptr + 8 > sz) m3ApiTrap("kg retptr bounds")
    wr32(mem + retptr + 4, len);
    wr32(mem + retptr, ptr);
    m3ApiSuccess()
}

m3ApiRawFunction(cw_kg_drop_ref) {
    m3ApiGetArg(uint32_t, handle)
    Inst* in = (Inst*)_ctx->userdata;
    if (handle >= CW_KG_HANDLE_BASE && handle < CW_MAX_HANDLES) {
        in->kg.handles[handle].is_string = 0;
        in->kg.handles[handle].ptr = NULL;
        in->kg.handles[handle].len = 0;
    }
    m3ApiSuccess()
}

static int keygen_link(Inst* in) {
    if (!link_ex(in, "wbg", "__wbg_get_9c1840f7ecd81363", "i(ii)", cw_kg_get)) return 0;
    if (!link_ex(in, "wbg", "__wbindgen_string_get", "v(ii)", cw_kg_string_get)) return 0;
    if (!link_ex(in, "wbg", "__wbindgen_object_drop_ref", "v(i)", cw_kg_drop_ref)) return 0;
    return 1;
}

uint8_t* cw_keygen_sign(void* handle, const uint8_t** args, const size_t* arg_lens, size_t* out_len) {
    ClearWasm* h = (ClearWasm*)handle;
    if (!h || h->kind != CW_KIND_KEYGEN) {
        set_err("invalid keygen call");
        return NULL;
    }
    Inst in;
    if (!inst_open(&in, h)) return NULL;
    for (int i = 0; i < 5; i++) {
        in.kg.vals[i] = args[i];
        in.kg.lens[i] = arg_lens[i];
    }
    in.kg.next = CW_KG_HANDLE_BASE;
    if (!keygen_link(&in)) {
        inst_close(&in);
        return NULL;
    }
    IM3Function fnAddStack = NULL, fnSig = NULL;
    if (!find_fn(&in, "__wbindgen_add_to_stack_pointer", &fnAddStack) ||
        !find_fn(&in, "get_signature", &fnSig) ||
        !find_fn(&in, "__wbindgen_malloc", &in.kg.fnMalloc)) {
        inst_close(&in);
        return NULL;
    }

    uint8_t* result = NULL;
    size_t result_len = 0;
    uint32_t sp = 0;
    uint32_t neg = (uint32_t)(int32_t)-16;
    if (!call_i32(&in, fnAddStack, 1, &neg, &sp)) goto done;
    if (!call_void(&in, fnSig, 1, &sp)) goto done;
    {
        size_t sz = 0;
        uint8_t* mem = get_mem(&in, &sz);
        if (!mem || (size_t)sp + 8 > sz) {
            set_err("keygen result pointer invalid");
            goto done;
        }
        uint32_t ptr = rd32(mem + sp);
        uint32_t len = rd32(mem + sp + 4);
        if (ptr != 0 && len != 0) {
            if ((size_t)ptr + len > sz) {
                set_err("keygen result out of range");
                goto done;
            }
            result = dup_bytes(mem + ptr, len);
            if (!result) goto done;
            result_len = len;
        } else {
            result = dup_bytes((const uint8_t*)"", 0);
            result_len = 0;
        }
    }
    {
        uint32_t pos = 16;
        uint32_t ignored = 0;
        call_i32(&in, fnAddStack, 1, &pos, &ignored);
    }

done:
    inst_close(&in);
    if (result) *out_len = result_len;
    return result;
}

// ---------------- 生命周期 ----------------

void* cw_load(int kind, const uint8_t* wasm, size_t wasm_len,
              const uint8_t* patches, size_t patches_len) {
    if (kind < CW_KIND_P83 || kind > CW_KIND_KEYGEN || !wasm || wasm_len < 8) {
        set_err("invalid module");
        return NULL;
    }
    ClearWasm* h = (ClearWasm*)calloc(1, sizeof(ClearWasm));
    if (!h) {
        set_err("out of memory");
        return NULL;
    }
    h->kind = kind;
    h->wasm = dup_bytes(wasm, wasm_len);
    if (!h->wasm) {
        free(h);
        return NULL;
    }
    h->wasm_len = wasm_len;
    if (patches && patches_len) {
        h->patches = dup_bytes(patches, patches_len);
        if (!h->patches) {
            free(h->wasm);
            free(h);
            return NULL;
        }
        h->patches_len = patches_len;
    }
    return h;
}

void cw_free(void* handle) {
    ClearWasm* h = (ClearWasm*)handle;
    if (!h) return;
    free(h->wasm);
    free(h->patches);
    free(h);
}

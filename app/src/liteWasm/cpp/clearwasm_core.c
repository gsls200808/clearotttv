// lite-wasm 包的原生 WASM 运行时核心（wasm3）。
// 每次调用都重新实例化 wasm 模块，与网页端 migu.js / ysp.js 的行为保持一致。
#include "clearwasm_core.h"
#include "wasm3.h"
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#if defined(_WIN32) || defined(_WIN64)
#include <windows.h>
#include <time.h>
#else
#include <sys/time.h>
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
    void* cmg;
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

static void wr16(uint8_t* p, uint16_t v) {
    memcpy(p, &v, sizeof(v));
}

static void wr64(uint8_t* p, uint64_t v) {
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

static int cmg_bind_globals(Inst* in);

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
    if (h->kind == CW_KIND_CMG && !cmg_bind_globals(in)) {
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

// ---------------- CMG 解密 (ysp_cmg_decrypt) ----------------

#define CMG_MEDIA_TAG "1797697800024"
#define CMG_MEDIA_TAG_LEN 13
#define CMG_ACTIVE_URL "https://www.yangshipin.cn"
#define CMG_ACTIVE_URL_LEN 25
#define CMG_TAG_EXTEND 2048
#define CMG_EMVAL_MAX 512

typedef struct {
    int type;
    uint8_t* str;
    size_t len;
    uint32_t wire;
} CmgVal;

typedef struct {
    Inst inst;
    CmgVal vals[CMG_EMVAL_MAX];
    uint32_t next_handle;
    uint32_t temp_ret0;
    int inited;
    const uint8_t* json;
    size_t json_len;
    char vmp_tag[9];
    IM3Function fnMalloc;
    IM3Function fnFree;
    IM3Function fnJsmalloc;
    IM3Function fnJsfree;
    IM3Function fnDynCallVi;
    IM3Function fnCtors;
    IM3Function fnInit;
    IM3Function fnUpdate;
    IM3Function fnDec[9];
} CmgState;

static CmgState* cmg_of(Inst* in) {
    if (!in || !in->holder) return NULL;
    return (CmgState*)in->holder->cmg;
}

static int64_t cmg_now_ms(void) {
    if (g_test_time_ms > 0) return g_test_time_ms;
#if defined(_WIN32) || defined(_WIN64)
    FILETIME ft;
    GetSystemTimeAsFileTime(&ft);
    uint64_t t = ((uint64_t)ft.dwHighDateTime << 32) | ft.dwLowDateTime;
    return (int64_t)(t / 10000ULL) - 11644473600000LL;
#else
    struct timeval tv;
    if (gettimeofday(&tv, NULL) == 0) {
        return (int64_t)tv.tv_sec * 1000LL + (int64_t)tv.tv_usec / 1000LL;
    }
    return (int64_t)time(NULL) * 1000LL;
#endif
}

static uint8_t* cmg_mem(Inst* in, size_t* sz_out) {
    uint8_t* mem = get_mem(in, sz_out);
    return mem ? mem : NULL;
}

static CmgVal* cmg_val(CmgState* st, uint32_t h) {
    if (!st || h == 0 || h >= CMG_EMVAL_MAX) return NULL;
    if (st->vals[h].type == 0) return NULL;
    return &st->vals[h];
}

static int cmg_is_type(CmgState* st, uint32_t h, int type) {
    CmgVal* v = cmg_val(st, h);
    return v && v->type == type;
}

static int cmg_is_str(CmgState* st, uint32_t h, const char* s) {
    CmgVal* v = cmg_val(st, h);
    if (!v || v->type != 1) return 0;
    size_t n = strlen(s);
    return v->len == n && memcmp(v->str, s, n) == 0;
}

static uint32_t cmg_new_special(CmgState* st, int type) {
    for (uint32_t i = 1; i < CMG_EMVAL_MAX; i++) {
        if (st->vals[i].type == 0) {
            st->vals[i].type = type;
            return i;
        }
    }
    return 0;
}

static uint32_t cmg_new_str(CmgState* st, const uint8_t* p, size_t n) {
    for (uint32_t i = 1; i < CMG_EMVAL_MAX; i++) {
        if (st->vals[i].type == 0) {
            uint8_t* b = (uint8_t*)malloc(n + 1);
            if (!b) return 0;
            if (n) memcpy(b, p, n);
            b[n] = 0;
            st->vals[i].type = 1;
            st->vals[i].str = b;
            st->vals[i].len = n;
            return i;
        }
    }
    return 0;
}

static void cmg_free_val(CmgState* st, uint32_t h) {
    CmgVal* v = cmg_val(st, h);
    if (!v) return;
    if (v->type == 1 && v->str) {
        free(v->str);
    }
    memset(v, 0, sizeof(*v));
}

static void cmg_free_all(CmgState* st) {
    if (!st) return;
    for (uint32_t i = 1; i < CMG_EMVAL_MAX; i++) {
        if (st->vals[i].type == 1 && st->vals[i].str) free(st->vals[i].str);
    }
}

static int cmg_read_cstr(Inst* in, uint32_t ptr, const char** out, size_t* out_len) {
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    if (!mem || ptr >= sz) return 0;
    *(const uint8_t**)out = mem + ptr;
    size_t max = sz - ptr;
    void* z = memchr(mem + ptr, 0, max);
    *out_len = z ? (size_t)((uint8_t*)z - (mem + ptr)) : max;
    return 1;
}

m3ApiRawFunction(cw_cmg_get_temp_ret0) {
    m3ApiReturnType(uint32_t)
    Inst* in = (Inst*)_ctx->userdata;
    CmgState* st = cmg_of(in);
    m3ApiReturn(st ? st->temp_ret0 : 0);
}

m3ApiRawFunction(cw_cmg_set_temp_ret0) {
    m3ApiGetArg(uint32_t, v)
    Inst* in = (Inst*)_ctx->userdata;
    CmgState* st = cmg_of(in);
    if (st) st->temp_ret0 = v;
    m3ApiSuccess();
}

m3ApiRawFunction(cw_cmg_gettimeofday) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, tv)
    m3ApiGetArg(uint32_t, tz)
    (void)tz;
    Inst* in = (Inst*)_ctx->userdata;
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    int64_t ms = cmg_now_ms();
    if (mem && tv && (size_t)tv + 8 <= sz) {
        wr32(mem + tv, (uint32_t)(ms / 1000));
        wr32(mem + tv + 4, (uint32_t)((ms % 1000) * 1000));
    }
    m3ApiReturn(0);
}

m3ApiRawFunction(cw_cmg_date_now) {
    m3ApiReturnType(double)
    m3ApiReturn((double)cmg_now_ms());
}

m3ApiRawFunction(cw_cmg_is_main_thread) {
    m3ApiReturnType(uint32_t)
    m3ApiReturn(1);
}

m3ApiRawFunction(cw_cmg_get_heap_size) {
    m3ApiReturnType(uint32_t)
    Inst* in = (Inst*)_ctx->userdata;
    size_t sz = 0;
    cmg_mem(in, &sz);
    m3ApiReturn((uint32_t)sz);
}

m3ApiRawFunction(cw_cmg_memcpy_big) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, dest)
    m3ApiGetArg(uint32_t, src)
    m3ApiGetArg(uint32_t, num)
    Inst* in = (Inst*)_ctx->userdata;
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    if (!mem || (size_t)dest + num > sz || (size_t)src + num > sz) m3ApiTrap("cmg memcpy bounds");
    memmove(mem + dest, mem + src, num);
    m3ApiReturn(dest);
}

m3ApiRawFunction(cw_cmg_emval_take_value) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, type_id)
    m3ApiGetArg(uint32_t, ptr)
    Inst* in = (Inst*)_ctx->userdata;
    CmgState* st = cmg_of(in);
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    uint32_t data_ptr = 0, len = 0;
    if (mem && ptr && (size_t)ptr + 4 <= sz) data_ptr = rd32(mem + ptr);
    if (mem && data_ptr && (size_t)data_ptr + 4 <= sz) len = rd32(mem + data_ptr);
    if (mem && data_ptr && (size_t)data_ptr + 4 + len <= sz) {
        uint32_t h = cmg_new_str(st, mem + data_ptr + 4, len);
        m3ApiReturn(h);
    }
    (void)type_id;
    m3ApiReturn(cmg_new_str(st, (const uint8_t*)"", 0));
}

m3ApiRawFunction(cw_cmg_emval_get_global) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, ptr)
    Inst* in = (Inst*)_ctx->userdata;
    CmgState* st = cmg_of(in);
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    const char* name = "";
    size_t len = 0;
    if (mem && ptr && ptr < sz) {
        name = (const char*)(mem + ptr);
        void* z = memchr(mem + ptr, 0, sz - ptr);
        len = z ? (size_t)((uint8_t*)z - (mem + ptr)) : 0;
    }
    if ((len == 8 && memcmp(name, "location", 8) == 0)) {
        m3ApiReturn(cmg_new_special(st, 2));
    }
    if ((len == 8 && memcmp(name, "document", 8) == 0)) {
        m3ApiReturn(cmg_new_special(st, 3));
    }
    m3ApiReturn(cmg_new_special(st, 4));
}

m3ApiRawFunction(cw_cmg_emval_get_property) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, obj)
    m3ApiGetArg(uint32_t, key)
    Inst* in = (Inst*)_ctx->userdata;
    CmgState* st = cmg_of(in);
    CmgVal* kv = cmg_val(st, key);
    if (!st || !kv || kv->type != 1) m3ApiReturn(0);
    CmgVal* ov = cmg_val(st, obj);
    if (!ov) m3ApiReturn(0);
    if (ov->type == 2) { // location
        const char* val = "";
        if (cmg_is_str(st, key, "host") || cmg_is_str(st, key, "hostname")) val = "www.yangshipin.cn";
        else if (cmg_is_str(st, key, "protocol")) val = "https:";
        else if (cmg_is_str(st, key, "origin") || cmg_is_str(st, key, "href")) val = "https://www.yangshipin.cn/tv/home";
        else if (cmg_is_str(st, key, "pathname")) val = "/tv/home";
        else if (cmg_is_str(st, key, "port") || cmg_is_str(st, key, "search") || cmg_is_str(st, key, "hash")) val = "";
        m3ApiReturn(cmg_new_str(st, (const uint8_t*)val, strlen(val)));
    }
    if (cmg_is_str(st, key, "location")) {
        m3ApiReturn(cmg_new_special(st, 2));
    }
    if (cmg_is_str(st, key, "document")) {
        m3ApiReturn(cmg_new_special(st, 3));
    }
    m3ApiReturn(cmg_new_str(st, (const uint8_t*)"", 0));
}

m3ApiRawFunction(cw_cmg_emval_as) {
    m3ApiReturnType(double)
    m3ApiGetArg(uint32_t, h)
    m3ApiGetArg(uint32_t, type_id)
    m3ApiGetArg(uint32_t, out_ptr)
    (void)type_id;
    Inst* in = (Inst*)_ctx->userdata;
    CmgState* st = cmg_of(in);
    CmgVal* v = cmg_val(st, h);
    const uint8_t* s = (const uint8_t*)"";
    size_t len = 0;
    if (v && v->type == 1) {
        s = v->str;
        len = v->len;
    }
    uint32_t wire = 0;
    uint32_t mlen = (uint32_t)len + 5;
    if (!call_i32(in, st->fnMalloc, 1, &mlen, &wire) || !wire) {
        m3ApiReturn(0.0);
    }
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    if (!mem || (size_t)wire + len + 5 > sz) m3ApiTrap("cmg emval_as bounds");
    wr32(mem + wire, (uint32_t)len);
    if (len) memcpy(mem + wire + 4, s, len);
    mem[wire + 4 + len] = 0;
    wr32(mem + out_ptr, wire);
    uint32_t dh = cmg_new_special(st, 5);
    if (dh) st->vals[dh].wire = wire;
    m3ApiReturn((double)wire);
}

m3ApiRawFunction(cw_cmg_emval_run_destructors) {
    m3ApiGetArg(uint32_t, h)
    Inst* in = (Inst*)_ctx->userdata;
    CmgState* st = cmg_of(in);
    CmgVal* v = cmg_val(st, h);
    if (v && v->type == 5 && v->wire) {
        uint32_t p = v->wire;
        call_void(in, st->fnFree, 1, &p);
        v->wire = 0;
    }
    m3ApiSuccess();
}

m3ApiRawFunction(cw_cmg_emval_decref) {
    m3ApiGetArg(uint32_t, h)
    (void)h;
    m3ApiSuccess();
}

m3ApiRawFunction(cw_cmg_asm_const) {
    m3ApiReturnType(uint32_t)
    m3ApiGetArg(uint32_t, code)
    m3ApiGetArg(uint32_t, arg_ptr)
    (void)code;
    Inst* in = (Inst*)_ctx->userdata;
    CmgState* st = cmg_of(in);
    const char* expr = "";
    size_t len = 0;
    cmg_read_cstr(in, arg_ptr, &expr, &len);
    char name[128];
    size_t n = len < sizeof(name) - 1 ? len : sizeof(name) - 1;
    memcpy(name, expr, n);
    name[n] = 0;
    const char* loc = name;
    if (strncmp(loc, "self.", 5) == 0) loc += 5;
    else if (strncmp(loc, "window.", 7) == 0) loc += 7;
    else if (strncmp(loc, "document.", 9) == 0) loc += 9;
    const char* val = "";
    if (strncmp(loc, "location.", 9) == 0) {
        const char* prop = loc + 9;
        if (strcmp(prop, "href") == 0) val = "https://www.yangshipin.cn/tv/home";
        else if (strcmp(prop, "origin") == 0) val = "https://www.yangshipin.cn";
        else if (strcmp(prop, "host") == 0 || strcmp(prop, "hostname") == 0) val = "www.yangshipin.cn";
        else if (strcmp(prop, "protocol") == 0) val = "https:";
        else if (strcmp(prop, "pathname") == 0) val = "/tv/home";
    }
    size_t vlen = strlen(val);
    uint32_t p = 0;
    uint32_t mlen = (uint32_t)vlen + 1;
    if (!call_i32(in, st->fnMalloc, 1, &mlen, &p) || !p) m3ApiReturn(0);
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    if (mem && (size_t)p + vlen + 1 <= sz) {
        memcpy(mem + p, val, vlen + 1);
    }
    m3ApiReturn(p);
}

m3ApiRawFunction(cw_cmg_start_fetch) {
    m3ApiGetArg(uint32_t, A)
    Inst* in = (Inst*)_ctx->userdata;
    CmgState* st = cmg_of(in);
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    if (!st || !mem || (size_t)A + 120 > sz) m3ApiTrap("cmg fetch bounds");
    uint32_t flags = rd32(mem + A + 112 + 52);
    uint32_t cb_ok = rd32(mem + A + 112 + 36);
    uint32_t len = (uint32_t)st->json_len;
    uint32_t ptr = 0;
    if ((flags & 1) && st->json) {
        if (!call_i32(in, st->fnMalloc, 1, &len, &ptr) || !ptr) m3ApiTrap("cmg fetch malloc");
        mem = cmg_mem(in, &sz);
        if (!mem || (size_t)ptr + len > sz) m3ApiTrap("cmg fetch copy");
        memcpy(mem + ptr, st->json, len);
    }
    wr32(mem + A + 12, ptr);
    wr64(mem + A + 16, st->json_len);
    wr64(mem + A + 24, 0);
    wr64(mem + A + 32, st->json_len);
    wr16(mem + A + 40, 4);
    mem[A + 42] = 200;
    mem[A + 43] = 0;
    memcpy(mem + A + 44, "OK", 3);
    if (cb_ok) {
        uint32_t args[2] = { cb_ok, A };
        if (!call_void(in, st->fnDynCallVi, 2, args)) {
            m3ApiTrap("cmg fetch callback");
        }
    }
    m3ApiSuccess();
}

m3ApiRawFunction(cw_cmg_stub_v) {
    m3ApiSuccess();
}

m3ApiRawFunction(cw_cmg_stub_i) {
    m3ApiReturnType(uint32_t)
    m3ApiReturn(0);
}

m3ApiRawFunction(cw_cmg_trap) {
    m3ApiTrap("cmg trap");
}

static int cmg_link(Inst* in) {
    M3Result r;
#define CML(field, fn, sig, ptr) do { \
    r = m3_LinkRawFunctionEx(in->module, "env", field, sig, fn, in); \
    if (r) { set_err("cmg link %s: %s", field, r); return 0; } \
} while (0)
    CML("e", cw_cmg_get_temp_ret0, "i()", NULL);
    CML("f", cw_cmg_set_temp_ret0, "v(i)", NULL);
    CML("g", cw_cmg_gettimeofday, "i(ii)", NULL);
    CML("h", cw_cmg_stub_v, "v(iiiii)", NULL);
    CML("i", cw_cmg_date_now, "F()", NULL);
    CML("j", cw_cmg_stub_v, "v()", NULL);
    CML("k", cw_cmg_stub_v, "v(ii)", NULL);
    CML("l", cw_cmg_stub_v, "v(i)", NULL);
    CML("m", cw_cmg_stub_i, "i(iiiii)", NULL);
    CML("n", cw_cmg_stub_i, "i(iiii)", NULL);
    CML("o", cw_cmg_stub_i, "i(i)", NULL);
    CML("p", cw_cmg_stub_i, "i(iii)", NULL);
    CML("q", cw_cmg_stub_v, "v()", NULL);
    CML("r", cw_cmg_start_fetch, "v(i)", NULL);
    CML("s", cw_cmg_stub_i, "i(i)", NULL);
    CML("t", cw_cmg_memcpy_big, "i(iii)", NULL);
    CML("u", cw_cmg_stub_v, "v(ii)", NULL);
    CML("v", cw_cmg_is_main_thread, "i()", NULL);
    CML("w", cw_cmg_get_heap_size, "i()", NULL);
    CML("x", cw_cmg_stub_i, "i(iii)", NULL);
    CML("y", cw_cmg_stub_i, "i(iiFiiii)", NULL);
    CML("z", cw_cmg_asm_const, "i(ii)", NULL);
    CML("A", cw_cmg_trap, "v()", NULL);
    CML("B", cw_cmg_emval_take_value, "i(ii)", NULL);
    CML("C", cw_cmg_emval_run_destructors, "v(i)", NULL);
    CML("D", cw_cmg_emval_get_property, "i(ii)", NULL);
    CML("E", cw_cmg_emval_get_global, "i(i)", NULL);
    CML("F", cw_cmg_emval_decref, "v(i)", NULL);
    CML("G", cw_cmg_emval_as, "F(iii)", NULL);
    CML("H", cw_cmg_stub_v, "v(i)", NULL);
    CML("I", cw_cmg_stub_i, "i(ii)", NULL);
    CML("J", cw_cmg_stub_v, "v(ii)", NULL);
    CML("K", cw_cmg_stub_v, "v(iii)", NULL);
    CML("L", cw_cmg_stub_v, "v(ii)", NULL);
    CML("M", cw_cmg_stub_v, "v(iii)", NULL);
    CML("N", cw_cmg_stub_v, "v(iiiii)", NULL);
    CML("O", cw_cmg_stub_v, "v(iii)", NULL);
    CML("P", cw_cmg_stub_v, "v(ii)", NULL);
    CML("Q", cw_cmg_stub_v, "v(iiiii)", NULL);
    CML("R", cw_cmg_stub_i, "i(ii)", NULL);
    CML("S", cw_cmg_stub_i, "i(ii)", NULL);
    CML("T", cw_cmg_stub_i, "i(ii)", NULL);
    CML("U", cw_cmg_stub_v, "v(i)", NULL);
    CML("V", cw_cmg_stub_i, "i()", NULL);
    CML("W", cw_cmg_stub_i, "i(i)", NULL);
    CML("X", cw_cmg_stub_v, "v(iiiiiii)", NULL);
    CML("Y", cw_cmg_stub_v, "v(iiiiii)", NULL);
    CML("Z", cw_cmg_stub_v, "v(iiiii)", NULL);
    CML("_", cw_cmg_stub_v, "v(iiii)", NULL);
    CML("$", cw_cmg_stub_v, "v(iii)", NULL);
    CML("aa", cw_cmg_stub_v, "v(i)", NULL);
#undef CML
    return 1;
}

static int cmg_bind_globals(Inst* in) {
    struct { const char* name; uint32_t val; } gs[] = {
        { "__table_base", 0 },
        { "a", 17920 },
        { "b", 17904 },
        { "c", 5260816 },
        { "d", 6309392 },
    };
    for (size_t i = 0; i < sizeof(gs) / sizeof(gs[0]); i++) {
        M3TaggedValue tv;
        memset(&tv, 0, sizeof(tv));
        tv.type = c_m3Type_i32;
        tv.value.i32 = (int32_t)gs[i].val;
        M3Result r = m3_LinkGlobal(in->module, "env", gs[i].name, &tv);
        if (r) {
            set_err("cmg link global %s: %s", gs[i].name, r);
            return 0;
        }
    }
    return 1;
}

static int cmg_find_fns(CmgState* st) {
    Inst* in = &st->inst;
#define CMGF(field, name) do { \
    if (!find_fn(in, name, &st->field)) return 0; \
} while (0)
    CMGF(fnMalloc, "Ea");
    CMGF(fnFree, "Aa");
    CMGF(fnJsmalloc, "Ca");
    CMGF(fnJsfree, "Ba");
    CMGF(fnDynCallVi, "Ha");
    CMGF(fnCtors, "La");
    CMGF(fnInit, "ba");
    CMGF(fnUpdate, "da");
    CMGF(fnDec[0], "ea");
    CMGF(fnDec[1], "fa");
    CMGF(fnDec[2], "ga");
    CMGF(fnDec[3], "ha");
    CMGF(fnDec[4], "ia");
    CMGF(fnDec[5], "ja");
    CMGF(fnDec[6], "ka");
    CMGF(fnDec[7], "la");
    CMGF(fnDec[8], "ma");
#undef CMGF
    return 1;
}

static void cmg_close(ClearWasm* h) {
    CmgState* st = (CmgState*)h->cmg;
    if (!st) return;
    if (st->inited && st->inst.module) {
        // 无需显式 Uninit，直接销毁 runtime 即可
    }
    cmg_free_all(st);
    inst_close(&st->inst);
    free(st);
    h->cmg = NULL;
}

static int cmg_ensure(ClearWasm* h, CmgState** out) {
    if (h->cmg) {
        *out = (CmgState*)h->cmg;
        return 1;
    }
    if (!h->patches || h->patches_len < 4) {
        set_err("cmg patches missing");
        return 0;
    }
    uint32_t json_len = rd32(h->patches);
    if ((size_t)json_len + 4 > h->patches_len) {
        set_err("cmg patches invalid");
        return 0;
    }
    const uint8_t* data_blob = h->patches + 4 + json_len;
    size_t data_blob_len = h->patches_len - 4 - json_len;
    if (data_blob_len != 378592) {
        set_err("cmg data blob invalid: %zu", data_blob_len);
        return 0;
    }
    CmgState* st = (CmgState*)calloc(1, sizeof(CmgState));
    if (!st) {
        set_err("cmg state oom");
        return 0;
    }
    st->json = h->patches + 4;
    st->json_len = json_len;
    st->next_handle = 1;
    h->cmg = st;
    if (!inst_open(&st->inst, h)) goto fail;
    if (!cmg_link(&st->inst)) goto fail;
    {
        size_t init_sz = 0;
        uint8_t* init_mem = cmg_mem(&st->inst, &init_sz);
        if (!init_mem || init_sz < 17908) {
            set_err("cmg memory too small");
            goto fail;
        }
        // 与 Emscripten 启动时两次 dynamicAlloc 后的堆顶保持一致
        wr32(init_mem + 17904, 6687984);
        // 加载 worker preRun 重定位后的 eb 程序数据
        memcpy(init_mem + 6309392, data_blob, data_blob_len);
    }
    if (!cmg_find_fns(st)) goto fail;
    if (!call_void(&st->inst, st->fnCtors, 0, NULL)) goto fail;
    uint32_t tagp = 0;
    uint32_t tag_sz = CMG_MEDIA_TAG_LEN + CMG_TAG_EXTEND;
    if (!call_i32(&st->inst, st->fnJsmalloc, 1, &tag_sz, &tagp) || !tagp) {
        set_err("cmg jsmalloc init failed");
        goto fail;
    }
    size_t sz = 0;
    uint8_t* mem = cmg_mem(&st->inst, &sz);
    if (!mem || (size_t)tagp + tag_sz > sz) {
        set_err("cmg init buffer bounds");
        goto fail;
    }
    memset(mem + tagp, 0, tag_sz);
    memcpy(mem + tagp, CMG_MEDIA_TAG, CMG_MEDIA_TAG_LEN);
    uint32_t ret = 0;
    int ok = call_i32(&st->inst, st->fnInit, 1, &tagp, &ret);
    uint32_t free_p = tagp;
    call_void(&st->inst, st->fnJsfree, 1, &free_p);
    if (!ok) goto fail;
    st->inited = 1;
    *out = st;
    return 1;
fail:
    cmg_close(h);
    return 0;
}

static void cmg_update_player(CmgState* st) {
    Inst* in = &st->inst;
    uint32_t tagp = 0;
    uint32_t tag_sz = CMG_MEDIA_TAG_LEN + CMG_TAG_EXTEND;
    if (!call_i32(in, st->fnJsmalloc, 1, &tag_sz, &tagp) || !tagp) return;
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    if (mem && (size_t)tagp + tag_sz <= sz) {
        memset(mem + tagp, 0, tag_sz);
        memcpy(mem + tagp, CMG_MEDIA_TAG, CMG_MEDIA_TAG_LEN);
        uint32_t ret = 0;
        if (call_i32(in, st->fnUpdate, 1, &tagp, &ret) && ret != 0) {
            snprintf(st->vmp_tag, sizeof(st->vmp_tag), "%08x", ret);
        }
    }
    uint32_t free_p = tagp;
    call_void(in, st->fnJsfree, 1, &free_p);
}

static int cmg_nal_decrypt(CmgState* st, const uint8_t* data, size_t len, uint8_t** out, size_t* out_len) {
    *out = NULL;
    *out_len = 0;
    if (!st || !data || len == 0) return 0;
    if (!st->inited) return 0;
    Inst* in = &st->inst;
    uint32_t data_ptr = 0;
    uint32_t alloc_sz = (uint32_t)len + CMG_TAG_EXTEND;
    if (!call_i32(in, st->fnJsmalloc, 1, &alloc_sz, &data_ptr) || !data_ptr) return 0;
    size_t sz = 0;
    uint8_t* mem = cmg_mem(in, &sz);
    if (!mem || (size_t)data_ptr + alloc_sz > sz) return 0;
    memcpy(mem + data_ptr, data, len);
    memcpy(mem + data_ptr + len, CMG_ACTIVE_URL, CMG_ACTIVE_URL_LEN);
    uint32_t tag_ptr = 0;
    uint32_t tag_sz = CMG_MEDIA_TAG_LEN;
    if (!call_i32(in, st->fnJsmalloc, 1, &tag_sz, &tag_ptr) || !tag_ptr) {
        uint32_t p = data_ptr;
        call_void(in, st->fnJsfree, 1, &p);
        return 0;
    }
    mem = cmg_mem(in, &sz);
    if (!mem || (size_t)tag_ptr + CMG_MEDIA_TAG_LEN > sz) {
        uint32_t p = data_ptr;
        call_void(in, st->fnJsfree, 1, &p);
        return 0;
    }
    memcpy(mem + tag_ptr, CMG_MEDIA_TAG, CMG_MEDIA_TAG_LEN);
    uint32_t ulen = (uint32_t)len;
    uint32_t extra = CMG_ACTIVE_URL_LEN;
    int failed = 0;
    size_t tlen = strnlen(st->vmp_tag, 8);
    for (size_t k = 0; k < tlen && k < 8; k++) {
        char ch = st->vmp_tag[k];
        if (ch < '0' || ch > '6') continue;
        uint32_t args[4] = { tag_ptr, data_ptr, ulen, extra };
        if (!call_i32(in, st->fnDec[7 - k], 4, args, NULL)) {
            failed = 1;
            break;
        }
    }
    uint32_t outlen = 0;
    if (!failed) {
        uint32_t args[4] = { tag_ptr, data_ptr, ulen, extra };
        if (!call_i32(in, st->fnDec[8], 4, args, &outlen)) failed = 1;
    }
    if (!failed && outlen > 0 && (size_t)outlen <= (size_t)len + CMG_TAG_EXTEND) {
        mem = cmg_mem(in, &sz);
        if (mem && (size_t)data_ptr + outlen <= sz) {
            uint8_t* res = (uint8_t*)malloc(outlen);
            if (res) {
                memcpy(res, mem + data_ptr, outlen);
                *out = res;
                *out_len = outlen;
            }
        }
    }
    uint32_t p = tag_ptr;
    call_void(in, st->fnJsfree, 1, &p);
    p = data_ptr;
    call_void(in, st->fnJsfree, 1, &p);
    return 1;
}

typedef struct {
    uint32_t flat_start;
    uint32_t len;
    uint32_t ts_start;
} CmgChunk;

typedef struct {
    uint32_t start;
    uint32_t sc_pos;
} CmgNal;

static int cmg_parse_psi(const uint8_t* ts, size_t len, int* out_pid) {
    int pmt_pid = -1, video_pid = -1;
    for (size_t off = 0; off + 188 <= len; off += 188) {
        if (ts[off] != 0x47) continue;
        int pusi = (ts[off + 1] & 0x40) != 0;
        int pid = ((ts[off + 1] & 0x1f) << 8) | ts[off + 2];
        int afc = (ts[off + 3] >> 4) & 3;
        if (afc == 2 || !pusi) continue;
        size_t p = off + 4;
        if (afc == 3) {
            if (p >= off + 188) continue;
            p += 1 + ts[p];
        }
        if (p >= off + 188) continue;
        const uint8_t* payload = ts + p;
        size_t plen = off + 188 - p;
        if (pid == 0) {
            if (plen < 1) continue;
            size_t q = 1 + payload[0];
            if (q + 8 > plen) continue;
            size_t sec_len = ((payload[q + 1] & 0x0f) << 8) | payload[q + 2];
            size_t end = plen;
            if (q + 3 + sec_len >= 4) {
                size_t e2 = q + 3 + sec_len - 4;
                if (e2 < end) end = e2;
            }
            q += 8;
            while (q + 4 <= end) {
                int prog = (payload[q] << 8) | payload[q + 1];
                if (prog != 0) pmt_pid = ((payload[q + 2] & 0x1f) << 8) | payload[q + 3];
                q += 4;
            }
        } else if (pid == pmt_pid && pmt_pid >= 0) {
            if (plen < 1) continue;
            size_t q = 1 + payload[0];
            if (q + 12 > plen) continue;
            size_t sec_len = ((payload[q + 1] & 0x0f) << 8) | payload[q + 2];
            size_t prog_info_len = ((payload[q + 10] & 0x0f) << 8) | payload[q + 11];
            q += 12 + prog_info_len;
            size_t end = plen;
            if (3 + (size_t)payload[0] + sec_len >= 4) {
                size_t e2 = 3 + (size_t)payload[0] + sec_len - 4;
                if (e2 < end) end = e2;
            }
            while (q + 5 <= end) {
                int stype = payload[q];
                int epid = ((payload[q + 1] & 0x1f) << 8) | payload[q + 2];
                size_t es_len = ((payload[q + 3] & 0x0f) << 8) | payload[q + 4];
                if (stype == 0x1b || stype == 0x24) video_pid = epid;
                q += 5 + es_len;
            }
        }
    }
    if (video_pid < 0) {
        for (size_t off = 0; off + 188 <= len; off += 188) {
            if (ts[off] != 0x47) continue;
            int pusi = (ts[off + 1] & 0x40) != 0;
            if (!pusi) continue;
            int afc = (ts[off + 3] >> 4) & 3;
            if (afc == 2) continue;
            size_t p = off + 4;
            if (afc == 3) {
                if (p >= off + 188) continue;
                p += 1 + ts[p];
            }
            if (p + 4 > off + 188) continue;
            if (ts[p] == 0 && ts[p + 1] == 0 && ts[p + 2] == 1) {
                int sid = ts[p + 3];
                if (sid >= 0xe0 && sid <= 0xef) {
                    video_pid = ((ts[off + 1] & 0x1f) << 8) | ts[off + 2];
                    break;
                }
            }
        }
    }
    *out_pid = video_pid;
    return video_pid >= 0;
}

uint8_t* cw_cmg_decrypt(void* handle, const uint8_t* input, size_t input_len, size_t* out_len) {
    *out_len = 0;
    ClearWasm* h = (ClearWasm*)handle;
    if (!h || h->kind != CW_KIND_CMG || !input || input_len == 0) return NULL;
    CmgState* st = NULL;
    if (!cmg_ensure(h, &st)) return NULL;
    uint8_t* result = (uint8_t*)malloc(input_len);
    if (!result) {
        set_err("cmg output oom");
        return NULL;
    }
    memcpy(result, input, input_len);
    *out_len = input_len;
    int video_pid = -1;
    if (!cmg_parse_psi(input, input_len, &video_pid)) return result;

    size_t max_pkts = input_len / 188 + 2;
    CmgChunk* chunks = (CmgChunk*)malloc(max_pkts * sizeof(CmgChunk));
    uint8_t* flat = (uint8_t*)malloc(input_len);
    if (!chunks || !flat) {
        free(chunks);
        free(flat);
        return result;
    }
    size_t nchunks = 0;
    uint32_t flat_len = 0;
    int cur_active = 0;
    uint32_t cur_remaining = 0;
    for (size_t off = 0; off + 188 <= input_len; off += 188) {
        if (input[off] != 0x47) continue;
        int pusi = (input[off + 1] & 0x40) != 0;
        int pid = ((input[off + 1] & 0x1f) << 8) | input[off + 2];
        int afc = (input[off + 3] >> 4) & 3;
        if (pid != video_pid) continue;
        if (afc == 2) continue;
        size_t p = off + 4;
        if (afc == 3) {
            if (p >= off + 188) continue;
            p += 1 + input[p];
        }
        if (p >= off + 188) continue;
        size_t payload_start = p;
        size_t avail = off + 188 - p;
        if (pusi) {
            cur_active = 0;
            if (avail < 9) continue;
            size_t pes_len = ((size_t)input[p + 4] << 8) | input[p + 5];
            size_t hdr_len = input[p + 8];
            size_t data_start = p + 9 + hdr_len;
            if (data_start > off + 188) continue;
            cur_active = 1;
            cur_remaining = pes_len > 0 ? (uint32_t)(pes_len > 3 + hdr_len ? pes_len - 3 - hdr_len : 0) : 0xffffffffu;
            size_t max_take = off + 188 - data_start;
            size_t take = max_take;
            if (take > cur_remaining) take = cur_remaining;
            if (take > 0) {
                chunks[nchunks].flat_start = flat_len;
                chunks[nchunks].len = (uint32_t)take;
                chunks[nchunks].ts_start = (uint32_t)data_start;
                nchunks++;
                memcpy(flat + flat_len, input + data_start, take);
                flat_len += (uint32_t)take;
                cur_remaining -= (uint32_t)take;
            }
            if (cur_remaining == 0) cur_active = 0;
        } else if (cur_active) {
            size_t take = avail;
            if (take > cur_remaining) take = cur_remaining;
            if (take > 0) {
                chunks[nchunks].flat_start = flat_len;
                chunks[nchunks].len = (uint32_t)take;
                chunks[nchunks].ts_start = (uint32_t)payload_start;
                nchunks++;
                memcpy(flat + flat_len, input + payload_start, take);
                flat_len += (uint32_t)take;
                cur_remaining -= (uint32_t)take;
            }
            if (cur_remaining == 0) cur_active = 0;
        }
    }
    if (flat_len == 0) {
        free(chunks);
        free(flat);
        return result;
    }
    size_t nal_cap = flat_len / 3 + 4;
    CmgNal* nals = (CmgNal*)malloc(nal_cap * sizeof(CmgNal));
    if (!nals) {
        free(chunks);
        free(flat);
        return result;
    }
    size_t nnals = 0;
    size_t i = 0;
    while (i + 3 < flat_len) {
        if (flat[i] == 0 && flat[i + 1] == 0) {
            size_t start = 0;
            if (flat[i + 2] == 1) start = i + 3;
            else if (flat[i + 2] == 0 && flat[i + 3] == 1) start = i + 4;
            if (start) {
                if (nnals < nal_cap) {
                    nals[nnals].start = (uint32_t)start;
                    nals[nnals].sc_pos = (uint32_t)i;
                    nnals++;
                }
                i = start;
                continue;
            }
        }
        i++;
    }
    int is_live_decode = 0;
    for (size_t k = 0; k < nnals; k++) {
        uint32_t start = nals[k].start;
        uint32_t next_sc = k + 1 < nnals ? nals[k + 1].sc_pos : flat_len;
        uint32_t end = next_sc;
        while (end > start && flat[end - 1] == 0 && k + 1 < nnals) end--;
        if (end <= start) continue;
        int type = flat[start] & 0x1f;
        cmg_update_player(st);
        if (type == 7) {
            if (!is_live_decode) {
                uint8_t b2 = end - start > 2 ? flat[start + 2] : 0;
                is_live_decode = ((b2 & 3) == 1 || (b2 & 3) == 2);
            }
            uint8_t* out = NULL;
            size_t olen = 0;
            cmg_nal_decrypt(st, flat + start, end - start, &out, &olen);
            free(out);
            if (end - start > 2) flat[start + 2] = 0;
        } else if ((type == 1 || type == 5) && is_live_decode) {
            uint8_t* out = NULL;
            size_t olen = 0;
            if (!cmg_nal_decrypt(st, flat + start, end - start, &out, &olen)) {
                free(out);
                continue;
            }
            if (olen == 0) {
                free(out);
                continue;
            }
            uint32_t available = next_sc - start;
            if (olen > available) {
                free(out);
                continue;
            }
            if (start + olen > flat_len) {
                free(out);
                continue;
            }
            memcpy(flat + start, out, olen);
            if (olen < end - start) memset(flat + start + olen, 0, end - start - olen);
            free(out);
        }
    }
    for (size_t c = 0; c < nchunks; c++) {
        memcpy(result + chunks[c].ts_start, flat + chunks[c].flat_start, chunks[c].len);
    }
    free(nals);
    free(chunks);
    free(flat);
    return result;
}

// ---------------- 生命周期 ----------------

void* cw_load(int kind, const uint8_t* wasm, size_t wasm_len,
              const uint8_t* patches, size_t patches_len) {
    if (kind < CW_KIND_P83 || kind > CW_KIND_CMG || !wasm || wasm_len < 8) {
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
    cmg_close(h);
    free(h->wasm);
    free(h->patches);
    free(h);
}

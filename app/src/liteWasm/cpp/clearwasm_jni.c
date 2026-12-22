// JNI 桥：com.clearotttv.tv.provider.NativeWasm -> clearwasm_core
#include "clearwasm_core.h"
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

static void throw_state(JNIEnv* env, const char* msg) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls) (*env)->ThrowNew(env, cls, msg && msg[0] ? msg : "native wasm error");
}

static uint8_t* jbytes_to_buf(JNIEnv* env, jbyteArray arr, size_t* out_len) {
    if (!arr) {
        *out_len = 0;
        return NULL;
    }
    jsize n = (*env)->GetArrayLength(env, arr);
    uint8_t* buf = (uint8_t*)malloc((size_t)n ? (size_t)n : 1);
    if (!buf) {
        *out_len = 0;
        return NULL;
    }
    if (n > 0) (*env)->GetByteArrayRegion(env, arr, 0, n, (jbyte*)buf);
    *out_len = (size_t)n;
    return buf;
}

static jbyteArray buf_to_jbytes(JNIEnv* env, const uint8_t* data, size_t len) {
    if (len > 0x7fffffff) return NULL;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (!arr) return NULL;
    if (len > 0 && data) (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte*)data);
    return arr;
}

JNIEXPORT jstring JNICALL Java_com_clearotttv_tv_provider_NativeWasm_nativeLastError(JNIEnv* env, jobject thiz) {
    (void)thiz;
    return (*env)->NewStringUTF(env, cw_last_error());
}

JNIEXPORT jlong JNICALL Java_com_clearotttv_tv_provider_NativeWasm_nativeLoad(
    JNIEnv* env, jobject thiz, jint kind, jbyteArray wasm, jbyteArray patches) {
    (void)thiz;
    if (!wasm) {
        throw_state(env, "wasm bytes missing");
        return 0;
    }
    size_t wlen = 0, plen = 0;
    uint8_t* wbuf = jbytes_to_buf(env, wasm, &wlen);
    if (!wbuf) {
        throw_state(env, "out of memory");
        return 0;
    }
    uint8_t* pbuf = NULL;
    if (patches) {
        pbuf = jbytes_to_buf(env, patches, &plen);
        if (!pbuf) {
            free(wbuf);
            throw_state(env, "out of memory");
            return 0;
        }
    }
    void* h = cw_load((int)kind, wbuf, wlen, pbuf, plen);
    free(wbuf);
    free(pbuf);
    return (jlong)(intptr_t)h;
}

JNIEXPORT void JNICALL Java_com_clearotttv_tv_provider_NativeWasm_nativeFree(
    JNIEnv* env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    cw_free((void*)(intptr_t)handle);
}

JNIEXPORT jbyteArray JNICALL Java_com_clearotttv_tv_provider_NativeWasm_nativeP83Call(
    JNIEnv* env, jobject thiz, jlong handle, jbyteArray func_name, jobjectArray args) {
    (void)thiz;
    if (!handle || !func_name || !args) {
        throw_state(env, "invalid p83 arguments");
        return NULL;
    }
    size_t flen = 0;
    uint8_t* fbuf = jbytes_to_buf(env, func_name, &flen);
    if (!fbuf) {
        throw_state(env, "out of memory");
        return NULL;
    }
    jsize argc = (*env)->GetArrayLength(env, args);
    if (argc < 0 || argc > 8) {
        free(fbuf);
        throw_state(env, "invalid p83 arg count");
        return NULL;
    }
    const uint8_t** ptrs = (const uint8_t**)calloc((size_t)(argc ? argc : 1), sizeof(uint8_t*));
    size_t* lens = (size_t*)calloc((size_t)(argc ? argc : 1), sizeof(size_t));
    uint8_t** owned = (uint8_t**)calloc((size_t)(argc ? argc : 1), sizeof(uint8_t*));
    if (!ptrs || !lens || !owned) {
        free(fbuf); free(ptrs); free(lens); free(owned);
        throw_state(env, "out of memory");
        return NULL;
    }
    int ok = 1;
    for (jsize i = 0; i < argc; i++) {
        jbyteArray a = (jbyteArray)(*env)->GetObjectArrayElement(env, args, i);
        uint8_t* b = jbytes_to_buf(env, a, &lens[i]);
        if (a) (*env)->DeleteLocalRef(env, a);
        if (!b) { ok = 0; break; }
        owned[i] = b;
        ptrs[i] = b;
    }
    jbyteArray out = NULL;
    if (ok) {
        size_t out_len = 0;
        uint8_t* res = cw_p83_call(
            (void*)(intptr_t)handle, fbuf, flen, ptrs, lens, (int)argc, &out_len);
        if (res) {
            out = buf_to_jbytes(env, res, out_len);
            cw_free_buf(res);
        } else {
            throw_state(env, cw_last_error());
        }
    } else {
        throw_state(env, "out of memory");
    }
    for (jsize i = 0; i < argc; i++) free(owned[i]);
    free(owned); free(lens); free(ptrs); free(fbuf);
    return out;
}

JNIEXPORT jbyteArray JNICALL Java_com_clearotttv_tv_provider_NativeWasm_nativeGatewayDecrypt(
    JNIEnv* env, jobject thiz, jlong handle, jbyteArray input) {
    (void)thiz;
    if (!handle || !input) {
        throw_state(env, "invalid gateway arguments");
        return NULL;
    }
    size_t in_len = 0;
    uint8_t* in_buf = jbytes_to_buf(env, input, &in_len);
    if (!in_buf) {
        throw_state(env, "out of memory");
        return NULL;
    }
    size_t out_len = 0;
    uint8_t* res = cw_gateway_decrypt((void*)(intptr_t)handle, in_buf, in_len, &out_len);
    free(in_buf);
    if (!res) {
        throw_state(env, cw_last_error());
        return NULL;
    }
    jbyteArray out = buf_to_jbytes(env, res, out_len);
    cw_free_buf(res);
    return out;
}

JNIEXPORT jbyteArray JNICALL Java_com_clearotttv_tv_provider_NativeWasm_nativeCmgDecrypt(
    JNIEnv* env, jobject thiz, jlong handle, jbyteArray input) {
    (void)thiz;
    if (!handle || !input) {
        throw_state(env, "invalid cmg arguments");
        return NULL;
    }
    size_t in_len = 0;
    uint8_t* in_buf = jbytes_to_buf(env, input, &in_len);
    if (!in_buf) {
        throw_state(env, "out of memory");
        return NULL;
    }
    size_t out_len = 0;
    uint8_t* res = cw_cmg_decrypt((void*)(intptr_t)handle, in_buf, in_len, &out_len);
    free(in_buf);
    if (!res) {
        throw_state(env, cw_last_error());
        return NULL;
    }
    jbyteArray out = buf_to_jbytes(env, res, out_len);
    cw_free_buf(res);
    return out;
}

static jbyteArray call_fields(
    JNIEnv* env, jobject thiz, jlong handle, jobjectArray args, int expected, int kind) {
    (void)thiz;
    if (!handle || !args) {
        throw_state(env, "invalid wasm arguments");
        return NULL;
    }
    jsize argc = (*env)->GetArrayLength(env, args);
    if (argc != expected) {
        throw_state(env, kind == CW_KIND_MGPRTCL ? "mg_replay expects 7 fields" : "keygen expects 5 fields");
        return NULL;
    }
    const uint8_t** ptrs = (const uint8_t**)calloc((size_t)expected, sizeof(uint8_t*));
    size_t* lens = (size_t*)calloc((size_t)expected, sizeof(size_t));
    uint8_t** owned = (uint8_t**)calloc((size_t)expected, sizeof(uint8_t*));
    if (!ptrs || !lens || !owned) {
        free(ptrs); free(lens); free(owned);
        throw_state(env, "out of memory");
        return NULL;
    }
    int ok = 1;
    for (int i = 0; i < expected; i++) {
        jbyteArray a = (jbyteArray)(*env)->GetObjectArrayElement(env, args, i);
        uint8_t* b = jbytes_to_buf(env, a, &lens[i]);
        if (a) (*env)->DeleteLocalRef(env, a);
        if (!b) { ok = 0; break; }
        owned[i] = b;
        ptrs[i] = b;
    }
    jbyteArray out = NULL;
    if (ok) {
        size_t out_len = 0;
        uint8_t* res = (kind == CW_KIND_MGPRTCL)
            ? cw_mg_replay((void*)(intptr_t)handle, ptrs, lens, &out_len)
            : cw_keygen_sign((void*)(intptr_t)handle, ptrs, lens, &out_len);
        if (res) {
            out = buf_to_jbytes(env, res, out_len);
            cw_free_buf(res);
        } else {
            throw_state(env, cw_last_error());
        }
    } else {
        throw_state(env, "out of memory");
    }
    for (int i = 0; i < expected; i++) free(owned[i]);
    free(owned); free(lens); free(ptrs);
    return out;
}

JNIEXPORT jbyteArray JNICALL Java_com_clearotttv_tv_provider_NativeWasm_nativeMgReplay(
    JNIEnv* env, jobject thiz, jlong handle, jobjectArray args) {
    return call_fields(env, thiz, handle, args, 7, CW_KIND_MGPRTCL);
}

JNIEXPORT jbyteArray JNICALL Java_com_clearotttv_tv_provider_NativeWasm_nativeKeygenSign(
    JNIEnv* env, jobject thiz, jlong handle, jobjectArray args) {
    return call_fields(env, thiz, handle, args, 5, CW_KIND_KEYGEN);
}

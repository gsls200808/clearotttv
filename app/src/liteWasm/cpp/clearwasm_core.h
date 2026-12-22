// 原生 WASM 运行时（基于 wasm3），供 lite-wasm 包在 Android 4.x 上替代 WebView 里的
// WebAssembly 执行 migu / ysp 的少量 wasm 模块。
#ifndef CLEARWASM_CORE_H
#define CLEARWASM_CORE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

enum {
    CW_KIND_P83 = 1,
    CW_KIND_GATEWAY = 2,
    CW_KIND_MGPRTCL = 3,
    CW_KIND_KEYGEN = 4,
    CW_KIND_CMG = 5,
};

// 仅用于本地测试：>0 时 p83 的 time() 使用该毫秒时间戳
void cw_set_test_time_ms(int64_t ms);

// 最近一次错误信息（静态缓冲区，单线程使用）
const char* cw_last_error(void);

// 加载 wasm 字节（仅保存副本与补丁数据，每次调用都会重新实例化，与网页端行为一致）
// patches 仅 mgprtcl 使用，格式：u32 count，随后 count 个 [u32 start][u32 len][bytes]
void* cw_load(int kind, const uint8_t* wasm, size_t wasm_len,
              const uint8_t* patches, size_t patches_len);

void cw_free(void* handle);

// 释放结果缓冲区
void cw_free_buf(uint8_t* buf);

// migu p83：funcName + N 个 UTF-8 字符串参数，返回 C 字符串结果（UTF-8）
uint8_t* cw_p83_call(void* handle, const uint8_t* func_name, size_t func_name_len,
                     const uint8_t** args, const size_t* arg_lens, int argc,
                     size_t* out_len);

// migu gateway_decrypt：输入 UTF-8/文本字节，返回解密结果字节（可能为空）
uint8_t* cw_gateway_decrypt(void* handle, const uint8_t* input, size_t input_len,
                            size_t* out_len);

// migu mgprtcl：7 个字段 ProgramID, timestamp, userid, puData, Channel_ID, factor, mode
uint8_t* cw_mg_replay(void* handle, const uint8_t** args, const size_t* arg_lens,
                      size_t* out_len);

// ysp keygen 签名：yspappid, guid, token, input, ts（version 固定为 v1），返回签名
uint8_t* cw_keygen_sign(void* handle, const uint8_t** args, const size_t* arg_lens,
                        size_t* out_len);

// ysp CMG 直播 TS 分片解密（patches 传入 CMGPlayer.json 字节）
uint8_t* cw_cmg_decrypt(void* handle, const uint8_t* input, size_t input_len,
                        size_t* out_len);

#ifdef __cplusplus
}
#endif

#endif

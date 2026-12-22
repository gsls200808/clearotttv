package com.clearotttv.tv.provider

/** JNI 原生 WASM（wasm3）接口，对应 liteWasm 包内预编译的 libclearwasm.so。 */
object NativeWasm {
    external fun nativeLoad(kind: Int, wasm: ByteArray, patches: ByteArray?): Long
    external fun nativeFree(handle: Long)
    external fun nativeP83Call(handle: Long, funcName: ByteArray, args: Array<ByteArray>): ByteArray?
    external fun nativeGatewayDecrypt(handle: Long, input: ByteArray): ByteArray?
    external fun nativeCmgDecrypt(handle: Long, input: ByteArray): ByteArray?
    external fun nativeMgReplay(handle: Long, args: Array<ByteArray>): ByteArray?
    external fun nativeKeygenSign(handle: Long, args: Array<ByteArray>): ByteArray?
    external fun nativeLastError(): String
}

package com.clearotttv.tv.provider

/**
 * 央视频 CMG 原生 TS 解密库（libyspcmg.so）JNI 封装。
 * 由 wasm2c 生成的 C 代码编译，替换 liteWasm 版中 wasm3 解释执行的 CMG。
 */
object NativeCmg {
    init {
        System.loadLibrary("yspcmg")
    }

    external fun nativeDecrypt(input: ByteArray): ByteArray?
    external fun nativeLastError(): String
}

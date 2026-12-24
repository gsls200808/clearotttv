package com.bu.cc.tv;

/**
 * 央视网 H5E/CDRM 原生 TS 解密库（libh5estream.so）JNI 封装。
 * 对应 NativeWasmTv 项目在 Android 4.x 无 WebAssembly 环境下的央视解密方案。
 */
public final class NativeH5eDecryptor {
    static {
        System.loadLibrary("h5estream");
    }

    private NativeH5eDecryptor() {
    }

    public static native byte[] decryptTransportStream(byte[] transportStream);

    public static native boolean supportsStreamingTransportStream();

    public static native byte[] decryptTransportStreamPart(byte[] transportStream, boolean first);

    public static native void setSpsCompatibilityMode(boolean enabled);

    public static native void cancelPendingDecrypts();

    public static native void releaseThreadContext();
}

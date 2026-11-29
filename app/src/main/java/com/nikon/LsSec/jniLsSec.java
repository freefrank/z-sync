package com.nikon.LsSec;

/**
 * JNI entry points of Nikon's libLsSec-jni.so (bundled from SnapBridge for private use). The
 * package, class and method signatures must match the native exports exactly
 * (Java_com_nikon_LsSec_jniLsSec_*); call it only through com.z63.sync.ble.LsSec.
 */
public final class jniLsSec {
    static {
        System.loadLibrary("LsSec-jni");
    }

    public native int init(int seed, boolean flag);

    public native int Stage1st(byte[] nonceOut);

    public native int Stage3rd(byte[] camNonce, byte[] ourNonce, byte[] camDeviceId, byte[] out);

    /** Camera side (unused by SnapBridge; Z Sync's debug build uses it to simulate a camera). */
    public native int Stage2nd(byte[] phoneNonce, byte[] camNonceOut, byte[] macOut);

    public native int Stage4th(byte[] camNonce, byte[] phoneNonce, byte[] mac);

    public native int GenerateKey(byte[] a, byte[] b, boolean flag);

    public native int Encipher(byte[] in, byte[] out, char length, boolean flag);

    public native int Decipher(byte[] in, byte[] out, char length, boolean flag);

    public native int GetContextData(byte[] a, byte[] b, byte[] c, byte[] d, long[] e, long[] f, int[] g, boolean flag);

    public native int SetContextData(byte[] a, byte[] b, byte[] c, byte[] d, long[] e, long[] f, int g, boolean flag);
}

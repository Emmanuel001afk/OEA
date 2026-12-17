package org.oeatest.nativefixture;

public final class NativeProbe {
    public static void load() { System.loadLibrary("oea_jni_fixture"); }
    public static native int conventional();
    public static native int registered();
    public static native int missing();
}

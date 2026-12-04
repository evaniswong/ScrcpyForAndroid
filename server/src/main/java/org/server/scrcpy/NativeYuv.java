package org.server.scrcpy;

import java.nio.ByteBuffer;

/**
 * Optional native RGBA -> NV12 converter. The JNI shim resolves the platform
 * {@code libyuv.so} at runtime, so this class reports {@code false} and the Java
 * converter is used when the library or the symbol is missing.
 *
 * <p>Set {@code -Dscrcpy.yuvlib=/path/libyuvjni.so} to load the shim from an
 * explicit path (used by the on-device benchmark harness); otherwise
 * {@code System.loadLibrary("yuvjni")} is tried.
 */
public final class NativeYuv {

    private static Boolean available;
    private static String backend = "-";
    private static String error = "";

    private NativeYuv() {
    }

    public static synchronized boolean load() {
        if (available != null) {
            return available;
        }
        String explicit = System.getProperty("scrcpy.yuvlib", "");
        try {
            if (explicit != null && !explicit.isEmpty()) {
                System.load(explicit);
            } else {
                System.loadLibrary("yuvjni");
            }
            available = available();
            if (available) {
                backend = backend();
            } else {
                error = "libyuv.so / ABGRToNV12 not found";
            }
        } catch (Throwable t) {
            available = false;
            error = String.valueOf(t);
        }
        Ln.i("NativeYuv: available=" + available + " backend=" + backend
                + (error.isEmpty() ? "" : " error=" + error));
        return available;
    }

    public static boolean isAvailable() {
        return Boolean.TRUE.equals(available);
    }

    public static native boolean available();

    public static native String backend();

    /**
     * Converts {@code width x height} RGBA_8888 pixels starting at {@code srcPos} into
     * {@code dst} as NV12. Returns 0 on success, negative on failure.
     */
    public static native int rgbaToNv12(ByteBuffer src, int srcPos, int srcStride,
                                        int width, int height, byte[] dst);
}

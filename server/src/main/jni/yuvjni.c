/*
 * JNI shim that converts Android RGBA_8888 (memory order R,G,B,A == libyuv "ABGR")
 * to NV12 using the platform's libyuv (NEON accelerated).
 *
 * The platform library is not in the NDK sysroot, so it is resolved at runtime with
 * dlopen/dlsym and the whole thing degrades to the Java converter when it is missing.
 */
#include <jni.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stddef.h>

/* int ABGRToNV12(const uint8_t* src, int src_stride,
 *                uint8_t* dst_y, int dst_stride_y,
 *                uint8_t* dst_uv, int dst_stride_uv, int width, int height); */
typedef int (*abgr_to_nv12_fn)(const uint8_t *, int, uint8_t *, int, uint8_t *, int, int, int);

static void *g_lib;
static abgr_to_nv12_fn g_abgr_to_nv12;

static int ensure_loaded(void) {
    if (g_abgr_to_nv12 != NULL) {
        return 1;
    }
    if (g_lib == NULL) {
        g_lib = dlopen("libyuv.so", RTLD_NOW);
    }
    if (g_lib == NULL) {
        g_lib = dlopen("/system/lib/libyuv.so", RTLD_NOW);
    }
    if (g_lib == NULL) {
        return 0;
    }
    g_abgr_to_nv12 = (abgr_to_nv12_fn) dlsym(g_lib, "ABGRToNV12");
    return g_abgr_to_nv12 != NULL;
}

JNIEXPORT jboolean JNICALL
Java_org_server_scrcpy_NativeYuv_available(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return ensure_loaded() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_org_server_scrcpy_NativeYuv_backend(JNIEnv *env, jclass clazz) {
    (void) clazz;
    if (!ensure_loaded()) {
        return (*env)->NewStringUTF(env, "none");
    }
    const char *name = "libyuv";
    Dl_info info;
    if (dladdr((void *) g_abgr_to_nv12, &info) != 0 && info.dli_fname != NULL) {
        name = info.dli_fname;
    }
    return (*env)->NewStringUTF(env, name);
}

/*
 * Converts one RGBA_8888 buffer to NV12. Returns 0 on success, negative on failure.
 * srcPos is the ByteBuffer position (bytes) of the first pixel.
 */
JNIEXPORT jint JNICALL
Java_org_server_scrcpy_NativeYuv_rgbaToNv12(JNIEnv *env, jclass clazz, jobject src,
                                            jint srcPos, jint srcStride, jint width,
                                            jint height, jbyteArray dst) {
    (void) clazz;
    if (!ensure_loaded()) {
        return -1;
    }
    if ((width & 1) != 0 || (height & 1) != 0) {
        return -2;
    }
    uint8_t *s = (uint8_t *) (*env)->GetDirectBufferAddress(env, src);
    if (s == NULL) {
        return -3;
    }
    jbyte *d = (*env)->GetByteArrayElements(env, dst, NULL);
    if (d == NULL) {
        return -4;
    }
    uint8_t *dstY = (uint8_t *) d;
    uint8_t *dstUV = dstY + (size_t) width * (size_t) height;
    int rc = g_abgr_to_nv12(s + srcPos, srcStride, dstY, width, dstUV, width, width, height);
    (*env)->ReleaseByteArrayElements(env, dst, d, 0);
    return rc;
}

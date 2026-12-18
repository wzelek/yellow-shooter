#include <jni.h>

#include <cstdint>

#include "vest_detect.h"

// JNI bridge: com.yellowshooter.app.VestDetector.nativeDetect
// All byte arrays are crop-local, tight-packed (see VestDetector.kt).
extern "C" JNIEXPORT jint JNICALL
Java_com_yellowshooter_app_VestDetector_nativeDetect(
        JNIEnv* env, jobject /*thiz*/,
        jbyteArray yArr, jint yRowStride,
        jbyteArray uArr, jint uRowStride, jint uPixelStride,
        jbyteArray vArr, jint vRowStride, jint vPixelStride,
        jint cropW, jint cropH,
        jintArray out) {
    ys::DetectResult r;
    jbyte* y = env->GetByteArrayElements(yArr, nullptr);
    jbyte* u = env->GetByteArrayElements(uArr, nullptr);
    jbyte* v = env->GetByteArrayElements(vArr, nullptr);
    if (y && u && v) {
        ys::PlaneView yp{reinterpret_cast<const uint8_t*>(y), yRowStride, 1};
        ys::PlaneView up{reinterpret_cast<const uint8_t*>(u), uRowStride, uPixelStride};
        ys::PlaneView vp{reinterpret_cast<const uint8_t*>(v), vRowStride, vPixelStride};
        r = ys::detectVests(yp, up, vp, cropW, cropH);
    }
    if (y) env->ReleaseByteArrayElements(yArr, y, JNI_ABORT);
    if (u) env->ReleaseByteArrayElements(uArr, u, JNI_ABORT);
    if (v) env->ReleaseByteArrayElements(vArr, v, JNI_ABORT);

    jint o[7] = {
            r.hitFlag,
            r.blobPx,
            static_cast<jint>(r.cx * 1000.f),
            static_cast<jint>(r.cy * 1000.f),
            static_cast<jint>(r.areaFrac * 10000.f),
            r.yellowTotal,
            r.redTotal,
    };
    env->SetIntArrayRegion(out, 0, 7, o);
    return r.hitFlag;
}
#include <jni.h>

#include <cstdint>
#include <vector>

#include "vest_detect.h"

// JNI bridge: com.yellowshooter.app.VestDetector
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

// Multi-blob scan (ally radar).
// out layout: [count, (color, areaPx, cxN, cyN) * count]; returns blob count.
extern "C" JNIEXPORT jint JNICALL
Java_com_yellowshooter_app_VestDetector_nativeDetectBlobs(
        JNIEnv* env, jobject /*thiz*/,
        jbyteArray yArr, jint yRowStride,
        jbyteArray uArr, jint uRowStride, jint uPixelStride,
        jbyteArray vArr, jint vRowStride, jint vPixelStride,
        jint cropW, jint cropH, jint maxBlobs, jint minBlobFracX1000,
        jfloatArray out) {
    jint count = 0;
    jbyte* y = env->GetByteArrayElements(yArr, nullptr);
    jbyte* u = env->GetByteArrayElements(uArr, nullptr);
    jbyte* v = env->GetByteArrayElements(vArr, nullptr);
    if (y && u && v && maxBlobs > 0 && maxBlobs <= 32) {
        ys::DetectParams params;
        params.minBlobFracX1000 = minBlobFracX1000;
        ys::PlaneView yp{reinterpret_cast<const uint8_t*>(y), yRowStride, 1};
        ys::PlaneView up{reinterpret_cast<const uint8_t*>(u), uRowStride, uPixelStride};
        ys::PlaneView vp{reinterpret_cast<const uint8_t*>(v), vRowStride, vPixelStride};
        auto blobs = ys::detectVestBlobs(yp, up, vp, cropW, cropH, maxBlobs, params);
        if (!blobs.empty()) {
            std::vector<float> o(1 + blobs.size() * 4);
            o[0] = static_cast<float>(blobs.size());
            for (size_t i = 0; i < blobs.size(); ++i) {
                o[1 + i * 4 + 0] = static_cast<float>(blobs[i].color);
                o[1 + i * 4 + 1] = static_cast<float>(blobs[i].areaPx);
                o[1 + i * 4 + 2] = blobs[i].cxN;
                o[1 + i * 4 + 3] = blobs[i].cyN;
            }
            env->SetFloatArrayRegion(out, 0, static_cast<jsize>(o.size()), o.data());
            count = static_cast<jint>(blobs.size());
        }
    }
    if (y) env->ReleaseByteArrayElements(yArr, y, JNI_ABORT);
    if (u) env->ReleaseByteArrayElements(uArr, u, JNI_ABORT);
    if (v) env->ReleaseByteArrayElements(vArr, v, JNI_ABORT);
    return count;
}
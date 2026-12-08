#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>

#include <memory>
#include <mutex>

#include "docaligner_engine.h"
#include "image_ops.h"

namespace {

std::mutex gEngineMutex;
std::unique_ptr<scanvl::DocAlignerEngine> gEngine;

void fillResultArray(JNIEnv* env, jfloatArray outArr, const scanvl::NeuralDetectResult& r) {
    if (!outArr || env->GetArrayLength(outArr) < 10) return;
    jfloat buf[10];
    buf[0] = r.detected ? 1.0f : 0.0f;
    buf[1] = r.confidence;
    for (int i = 0; i < 8; ++i) buf[2 + i] = r.corners[i];
    env->SetFloatArrayRegion(outArr, 0, 10, buf);
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_scanvl_app_nativecore_ScanVlNative_nativeInitDocAligner(
    JNIEnv* env, jobject /*thiz*/, jbyteArray modelBytes
) {
    if (!modelBytes) return JNI_FALSE;
    jsize len = env->GetArrayLength(modelBytes);
    if (len <= 0) return JNI_FALSE;

    jbyte* ptr = env->GetByteArrayElements(modelBytes, nullptr);
    if (!ptr) return JNI_FALSE;

    auto engine = std::make_unique<scanvl::DocAlignerEngine>();
    bool ok = engine->loadFromMemory(reinterpret_cast<const uint8_t*>(ptr), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(modelBytes, ptr, JNI_ABORT);

    if (ok) {
        std::lock_guard<std::mutex> lock(gEngineMutex);
        gEngine = std::move(engine);
        __android_log_print(ANDROID_LOG_INFO, "ScanVL_Native", "DocAligner engine loaded (%d bytes)", len);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_scanvl_app_nativecore_ScanVlNative_nativeIsModelLoaded(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return (gEngine && gEngine->isLoaded()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_scanvl_app_nativecore_ScanVlNative_nativeDetectYuv(
    JNIEnv* env, jobject /*thiz*/,
    jobject yBuf, jint yRowStride, jint yPixelStride,
    jobject uBuf, jint uvRowStride, jint uvPixelStride,
    jobject vBuf,
    jint width, jint height, jint rotationDegrees,
    jfloatArray outResult
) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (!gEngine || !gEngine->isLoaded() || !yBuf) return JNI_FALSE;

    const auto* yPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuf));
    const jlong yCap = env->GetDirectBufferCapacity(yBuf);
    if (!yPtr || yCap <= 0) return JNI_FALSE;

    const uint8_t* uPtr = uBuf ? static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuf)) : nullptr;
    const jlong uCap = uBuf ? env->GetDirectBufferCapacity(uBuf) : 0;
    const uint8_t* vPtr = vBuf ? static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuf)) : nullptr;
    const jlong vCap = vBuf ? env->GetDirectBufferCapacity(vBuf) : 0;

    auto res = gEngine->detectFromYuv(
        yPtr, static_cast<int>(yCap), yRowStride, yPixelStride,
        uPtr, static_cast<int>(uCap), uvRowStride, uvPixelStride,
        vPtr, static_cast<int>(vCap),
        width, height, rotationDegrees
    );
    fillResultArray(env, outResult, res);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_scanvl_app_nativecore_ScanVlNative_nativeDetectBitmap(
    JNIEnv* env, jobject /*thiz*/, jobject bitmap, jfloatArray outResult
) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (!gEngine || !gEngine->isLoaded() || !bitmap) return JNI_FALSE;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) return JNI_FALSE;

    auto res = gEngine->detectFromRgba(
        static_cast<const uint8_t*>(pixels),
        static_cast<int>(info.width),
        static_cast<int>(info.height),
        static_cast<int>(info.stride)
    );
    AndroidBitmap_unlockPixels(env, bitmap);

    fillResultArray(env, outResult, res);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_scanvl_app_nativecore_ScanVlNative_nativeEnhanceBitmap(
    JNIEnv* env, jobject /*thiz*/, jobject bitmap, jint filterMode, jint brightness, jint contrast, jint detail
) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) return JNI_FALSE;

    scanvl::enhanceRgbaInPlace(
        static_cast<uint8_t*>(pixels),
        static_cast<int>(info.width),
        static_cast<int>(info.height),
        static_cast<int>(info.stride),
        filterMode,
        brightness,
        contrast,
        detail
    );
    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_scanvl_app_nativecore_ScanVlNative_nativeInpaintMaskBitmap(
    JNIEnv* env, jobject /*thiz*/, jobject bitmap, jbyteArray maskArr, jint maskW, jint maskH
) {
    if (!bitmap || !maskArr || maskW <= 0 || maskH <= 0) return JNI_FALSE;
    if (env->GetArrayLength(maskArr) < maskW * maskH) return JNI_FALSE;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    jbyte* maskPtr = env->GetByteArrayElements(maskArr, nullptr);
    if (!maskPtr) return JNI_FALSE;

    void* pixels = nullptr;
    bool ok = false;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) == ANDROID_BITMAP_RESULT_SUCCESS && pixels) {
        scanvl::inpaintMaskRgba(
            static_cast<uint8_t*>(pixels),
            static_cast<int>(info.width),
            static_cast<int>(info.height),
            static_cast<int>(info.stride),
            reinterpret_cast<const uint8_t*>(maskPtr),
            maskW,
            maskH
        );
        AndroidBitmap_unlockPixels(env, bitmap);
        ok = true;
    }
    env->ReleaseByteArrayElements(maskArr, maskPtr, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_scanvl_app_nativecore_ScanVlNative_nativeWarpPerspectiveBitmap(
    JNIEnv* env, jobject /*thiz*/, jobject srcBmp, jobject dstBmp, jdoubleArray hMatArr
) {
    if (!srcBmp || !dstBmp || !hMatArr || env->GetArrayLength(hMatArr) < 9) return JNI_FALSE;
    AndroidBitmapInfo srcInfo, dstInfo;
    if (AndroidBitmap_getInfo(env, srcBmp, &srcInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, dstBmp, &dstInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (srcInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || dstInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    double hMat[9];
    env->GetDoubleArrayRegion(hMatArr, 0, 9, hMat);

    void *srcPx = nullptr, *dstPx = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBmp, &srcPx) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, dstBmp, &dstPx) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, srcBmp);
        return JNI_FALSE;
    }

    scanvl::warpPerspectiveRgba(
        static_cast<const uint8_t*>(srcPx), static_cast<int>(srcInfo.width), static_cast<int>(srcInfo.height), static_cast<int>(srcInfo.stride),
        static_cast<uint8_t*>(dstPx), static_cast<int>(dstInfo.width), static_cast<int>(dstInfo.height), static_cast<int>(dstInfo.stride),
        hMat
    );

    AndroidBitmap_unlockPixels(env, dstBmp);
    AndroidBitmap_unlockPixels(env, srcBmp);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_scanvl_app_nativecore_ScanVlNative_nativeWarpMeshBitmap(
    JNIEnv* env, jobject /*thiz*/,
    jobject srcBmp, jobject dstBmp,
    jfloatArray gridXArr, jfloatArray gridYArr,
    jint gridCols, jint gridRows
) {
    if (!srcBmp || !dstBmp || !gridXArr || !gridYArr) return JNI_FALSE;
    const int expected = (gridCols + 1) * (gridRows + 1);
    if (env->GetArrayLength(gridXArr) < expected || env->GetArrayLength(gridYArr) < expected) return JNI_FALSE;

    AndroidBitmapInfo srcInfo, dstInfo;
    if (AndroidBitmap_getInfo(env, srcBmp, &srcInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, dstBmp, &dstInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (srcInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || dstInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    jfloat* gx = env->GetFloatArrayElements(gridXArr, nullptr);
    jfloat* gy = env->GetFloatArrayElements(gridYArr, nullptr);
    void *srcPx = nullptr, *dstPx = nullptr;

    bool ok = false;
    if (gx && gy &&
        AndroidBitmap_lockPixels(env, srcBmp, &srcPx) == ANDROID_BITMAP_RESULT_SUCCESS) {
        if (AndroidBitmap_lockPixels(env, dstBmp, &dstPx) == ANDROID_BITMAP_RESULT_SUCCESS) {
            scanvl::warpMeshRgba(
                static_cast<const uint8_t*>(srcPx), static_cast<int>(srcInfo.width), static_cast<int>(srcInfo.height), static_cast<int>(srcInfo.stride),
                static_cast<uint8_t*>(dstPx), static_cast<int>(dstInfo.width), static_cast<int>(dstInfo.height), static_cast<int>(dstInfo.stride),
                gx, gy, gridCols, gridRows
            );
            AndroidBitmap_unlockPixels(env, dstBmp);
            ok = true;
        }
        AndroidBitmap_unlockPixels(env, srcBmp);
    }
    if (gx) env->ReleaseFloatArrayElements(gridXArr, gx, JNI_ABORT);
    if (gy) env->ReleaseFloatArrayElements(gridYArr, gy, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloat JNICALL
Java_com_scanvl_app_nativecore_ScanVlNative_nativeComputeBlurYuv(
    JNIEnv* env, jobject /*thiz*/,
    jobject yBuf, jint width, jint height, jint yRowStride, jint yPixelStride
) {
    if (!yBuf) return 100.0f;
    const auto* yPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuf));
    const jlong yCap = env->GetDirectBufferCapacity(yBuf);
    if (!yPtr || yCap <= 0) return 100.0f;
    return scanvl::computeBlurScoreYuv(yPtr, static_cast<int>(yCap), width, height, yRowStride, yPixelStride);
}

} // extern "C"

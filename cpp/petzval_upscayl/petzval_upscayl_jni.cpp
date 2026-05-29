/* Petzval Studio Upscayl shim — JNI bridge.
 *
 * Phase 11.K.C: thin translation layer between Java's UpscaylNative
 * and the C-linkage petzval_upscayl_*.cpp shim. JNI symbols live in the
 * same libpetzval_upscayl.so as the shim itself so we ship a single
 * native artifact (per the static-link decision in 🦆 #16, extended to
 * "single shared object for the AppImage").
 *
 * The function names follow JNI's mangling for class
 * at.sciens.petzval.upscayl.UpscaylNative — keep this file in sync with
 * the Java class's `private static native` method signatures.
 */

#include "petzval_upscayl.h"

#include <jni.h>

#include <cstring>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Class:     at_sciens_petzval_upscayl_UpscaylNative
 * Method:    isVulkanAvailableNative
 * Signature: ()Z
 */
JNIEXPORT jboolean JNICALL
Java_at_sciens_petzval_upscayl_UpscaylNative_isVulkanAvailableNative(
        JNIEnv* env, jclass /*cls*/) {
    (void)env;
    return upscayl_vulkan_available() ? JNI_TRUE : JNI_FALSE;
}

/*
 * Class:     at_sciens_petzval_upscayl_UpscaylNative
 * Method:    getHeapBudgetMbNative
 * Signature: ()I
 */
JNIEXPORT jint JNICALL
Java_at_sciens_petzval_upscayl_UpscaylNative_getHeapBudgetMbNative(
        JNIEnv* env, jclass /*cls*/) {
    (void)env;
    return upscayl_get_heap_budget_mb();
}

/*
 * Class:     at_sciens_petzval_upscayl_UpscaylNative
 * Method:    inferenceNative
 * Signature: (Ljava/lang/String;[FII[FZ)I
 *
 * Performance note: we use GetPrimitiveArrayCritical for the float
 * buffers so the JVM can hand us a direct pointer without copying. For
 * a 4K-canvas inference the input is ~33 MB and the output ~530 MB —
 * the copy avoidance is meaningful. The critical section is kept short
 * (we copy out the bytes / call the shim / release), but during it the
 * GC may pause if it needs to compact, so the shim shouldn't block on
 * unrelated long-running work between Get and Release. In our case the
 * entire inference happens between Get and Release; ncnn doesn't call
 * back into the JVM. That's the standard JNI pattern for compute-heavy
 * native ops.
 */
JNIEXPORT jint JNICALL
Java_at_sciens_petzval_upscayl_UpscaylNative_inferenceNative(
        JNIEnv* env, jclass /*cls*/,
        jstring modelDir,
        jfloatArray rgbIn, jint inW, jint inH,
        jfloatArray rgbOut, jboolean useVulkan) {
    if (modelDir == nullptr || rgbIn == nullptr || rgbOut == nullptr) {
        return PETZVAL_UPSCAYL_E_BAD_GEOMETRY;
    }

    const char* modelDirChars = env->GetStringUTFChars(modelDir, nullptr);
    if (modelDirChars == nullptr) {
        return PETZVAL_UPSCAYL_E_LOAD_PARAM; /* OOM looking up string */
    }

    /* Pin both float arrays for the duration of inference. JNI_CRITICAL
     * gives us a direct pointer into the JVM's heap (no copy on most
     * implementations). */
    jfloat* inBuf  = static_cast<jfloat*>(
            env->GetPrimitiveArrayCritical(rgbIn,  nullptr));
    if (inBuf == nullptr) {
        env->ReleaseStringUTFChars(modelDir, modelDirChars);
        return PETZVAL_UPSCAYL_E_LOAD_PARAM;
    }
    jfloat* outBuf = static_cast<jfloat*>(
            env->GetPrimitiveArrayCritical(rgbOut, nullptr));
    if (outBuf == nullptr) {
        env->ReleasePrimitiveArrayCritical(rgbIn, inBuf, JNI_ABORT);
        env->ReleaseStringUTFChars(modelDir, modelDirChars);
        return PETZVAL_UPSCAYL_E_LOAD_PARAM;
    }

    const int rc = upscayl_inference(
            modelDirChars,
            reinterpret_cast<const float*>(inBuf), inW, inH,
            reinterpret_cast<float*>(outBuf),
            useVulkan ? 1 : 0);

    /* Release in reverse-acquire order. JNI_ABORT on the input array
     * signals "we wrote nothing; don't bother copying back." Output
     * gets 0 (copy back required). */
    env->ReleasePrimitiveArrayCritical(rgbOut, outBuf, 0);
    env->ReleasePrimitiveArrayCritical(rgbIn,  inBuf,  JNI_ABORT);
    env->ReleaseStringUTFChars(modelDir, modelDirChars);
    return rc;
}

#ifdef __cplusplus
}
#endif

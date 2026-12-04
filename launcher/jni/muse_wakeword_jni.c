#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

/*
 * Optional JNI bridge for Meta's open-source `muse_wakeword` ("Hey Muse") C engine.
 * Compiled via `launcher/build-wakeword.sh` when Android NDK + `muse_wakeword` headers are present.
 * Pure-Java fallback in MuseWakeWord.java activates automatically if this .so is not bundled.
 */
#ifdef HAVE_MUSE_WAKEWORD
#include "muse_wakeword.h"
#endif

JNIEXPORT jlong JNICALL
Java_com_av_r1_home_MuseWakeWord_nativeCreate(JNIEnv *env, jclass cls, jstring jModelPath) {
    (void)cls;
#ifdef HAVE_MUSE_WAKEWORD
    const char *path = (*env)->GetStringUTFChars(env, jModelPath, NULL);
    if (!path) return 0;
    muse_wakeword_t *ww = muse_wakeword_create(path);
    (*env)->ReleaseStringUTFChars(env, jModelPath, path);
    return (jlong)(uintptr_t)ww;
#else
    (void)env;
    (void)jModelPath;
    return 0;
#endif
}

JNIEXPORT jboolean JNICALL
Java_com_av_r1_home_MuseWakeWord_nativeFeed(JNIEnv *env, jclass cls, jlong handle, jshortArray jPcm, jint count) {
    (void)cls;
#ifdef HAVE_MUSE_WAKEWORD
    if (handle == 0 || jPcm == NULL || count <= 0) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, jPcm);
    if (count > len) count = len; /* never read past the Java array */
    jshort *samples = (*env)->GetShortArrayElements(env, jPcm, NULL);
    if (!samples) return JNI_FALSE;
    int hit = muse_wakeword_feed((muse_wakeword_t *)(uintptr_t)handle, (const int16_t *)samples, (size_t)count);
    (*env)->ReleaseShortArrayElements(env, jPcm, samples, JNI_ABORT);
    return hit ? JNI_TRUE : JNI_FALSE;
#else
    (void)env;
    (void)handle;
    (void)jPcm;
    (void)count;
    return JNI_FALSE;
#endif
}

JNIEXPORT void JNICALL
Java_com_av_r1_home_MuseWakeWord_nativeDestroy(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
#ifdef HAVE_MUSE_WAKEWORD
    if (handle != 0) {
        muse_wakeword_destroy((muse_wakeword_t *)(uintptr_t)handle);
    }
#else
    (void)handle;
#endif
}

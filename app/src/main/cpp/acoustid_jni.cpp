#include <jni.h>
#include <cstdint>
#include <chromaprint.h>

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_ja_AcoustIdFingerprint_nativeFingerprint(
        JNIEnv *env, jobject /* thiz */, jshortArray pcm, jint sampleRate) {
    if (pcm == nullptr || sampleRate != 11025) return nullptr;

    const jsize count = env->GetArrayLength(pcm);
    if (count < 11025 * 10) return nullptr;

    jshort *samples = env->GetShortArrayElements(pcm, nullptr);
    if (samples == nullptr) return nullptr;

    ChromaprintContext *context = chromaprint_new(CHROMAPRINT_ALGORITHM_DEFAULT);
    char *fingerprint = nullptr;
    const bool ok = context != nullptr &&
                    chromaprint_start(context, sampleRate, 1) &&
                    chromaprint_feed(context, reinterpret_cast<const int16_t *>(samples), count) &&
                    chromaprint_finish(context) &&
                    chromaprint_get_fingerprint(context, &fingerprint);

    env->ReleaseShortArrayElements(pcm, samples, JNI_ABORT);
    if (context != nullptr) chromaprint_free(context);
    jstring result = ok && fingerprint != nullptr ? env->NewStringUTF(fingerprint) : nullptr;
    if (fingerprint != nullptr) chromaprint_dealloc(fingerprint);
    return result;
}

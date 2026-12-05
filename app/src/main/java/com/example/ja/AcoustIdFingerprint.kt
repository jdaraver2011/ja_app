package com.example.ja

/** Chromaprint wrapper. The input is a bounded mono 11.025 kHz PCM snapshot. */
internal object AcoustIdFingerprint {
    private val available: Boolean by lazy {
        runCatching { System.loadLibrary("ja_acoustid") }.isSuccess
    }

    fun isAvailable(): Boolean = available

    fun create(samples: ShortArray): String? =
        if (available && samples.size >= 11025 * 12) runCatching { nativeFingerprint(samples, 11025) }.getOrNull()
        else null

    @JvmStatic private external fun nativeFingerprint(samples: ShortArray, sampleRate: Int): String?
}

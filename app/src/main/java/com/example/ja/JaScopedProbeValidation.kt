package com.example.ja

import android.content.Context

/** A successful local cookie-gated fixture is required before diagnostic live probes. */
internal object JaScopedProbeValidation {
    fun record(context: Context) {
        if (BuildConfig.BUILD_TYPE != "diagnostic") return
        context.getSharedPreferences("ja_scoped_probe", Context.MODE_PRIVATE).edit()
            .putInt("validated_version", BuildConfig.VERSION_CODE).apply()
    }
    fun isValidated(context: Context): Boolean =
        BuildConfig.BUILD_TYPE == "diagnostic" &&
            context.getSharedPreferences("ja_scoped_probe", Context.MODE_PRIVATE)
                .getInt("validated_version", -1) == BuildConfig.VERSION_CODE
}

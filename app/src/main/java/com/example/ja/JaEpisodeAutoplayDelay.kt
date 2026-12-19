package com.example.ja

internal enum class JaEpisodeAutoplayDelay(val seconds: Int, val label: String) {
    OFF(0, "Off"),
    FIVE(5, "5 seconds"),
    TEN(10, "10 seconds"),
    TWENTY(20, "20 seconds");

    companion object {
        fun fromStored(seconds: Int): JaEpisodeAutoplayDelay =
            entries.firstOrNull { it.seconds == seconds } ?: OFF
    }
}

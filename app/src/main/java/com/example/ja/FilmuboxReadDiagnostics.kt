package com.example.ja

import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.util.concurrent.atomic.AtomicInteger

@androidx.annotation.OptIn(UnstableApi::class)
internal fun filmuboxDiagnosticDataSource(
    factory: HttpDataSource.Factory,
    mode: String
): DataSource.Factory {
    val remaining = AtomicInteger(8)
    return DataSource.Factory {
        val upstream = factory.createDataSource()
        object : DataSource by upstream {
            private var inspected = false
            private val prefix = ByteArray(8192)
            private var prefixLength = 0
            private var totalRead = 0L
            private var route = ""
            private var responseCode = 0
            private var contentType = ""
            private var declaredLength = ""

            override fun open(dataSpec: DataSpec): Long {
                val length = upstream.open(dataSpec)
                val headers = upstream.responseHeaders
                contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }
                    ?.value?.firstOrNull()?.substringBefore(';').orEmpty()
                inspected = !contentType.contains("mpegurl", true) &&
                    dataSpec.uri.lastPathSegment?.endsWith(".m3u8", true) != true &&
                    remaining.getAndDecrement() > 0
                if (inspected) {
                    prefixLength = 0
                    totalRead = 0
                    route = (upstream.uri ?: dataSpec.uri).encodedPath.orEmpty().hashCode().toUInt().toString(16)
                    responseCode = upstream.responseCode
                    declaredLength = headers.entries.firstOrNull { it.key.equals("Content-Length", true) }
                        ?.value?.firstOrNull().orEmpty()
                }
                return length
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = upstream.read(buffer, offset, length)
                if (inspected && count > 0) {
                    totalRead += count
                    val copy = minOf(count, prefix.size - prefixLength)
                    buffer.copyInto(prefix, prefixLength, offset, offset + copy)
                    prefixLength += copy
                }
                return count
            }

            override fun close() {
                try {
                    upstream.close()
                } finally {
                    if (inspected) {
                        inspected = false
                        val tsOffset = (0 until (prefixLength - 752).coerceAtLeast(0)).firstOrNull { offset ->
                            (0..4).all { prefix[offset + it * 188] == 0x47.toByte() }
                        }
                        val jpeg = prefixLength >= 2 && prefix[0] == 0xff.toByte() && prefix[1] == 0xd8.toByte()
                        Log.i(
                            "JA_FILMUBOX_EXO",
                            "SEGMENT_READ extractor=$mode route=$route status=$responseCode " +
                                "type=$contentType declaredLength=$declaredLength bytesRead=$totalRead " +
                                "inspectedBytes=$prefixLength jpegPrefix=$jpeg tsOffset=${tsOffset ?: "unknown"}"
                        )
                    }
                }
            }
        }
    }
}

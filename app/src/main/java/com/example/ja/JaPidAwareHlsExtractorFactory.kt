package com.example.ja

import android.net.Uri
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleExtractor
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.BundledHlsMediaChunkExtractor
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.JaLanguageHlsTsExtractor
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.EOFException

@androidx.annotation.OptIn(UnstableApi::class)
internal object JaExoMediaSourceFactory {
    fun isHls(uri: String, mimeType: String? = null): Boolean {
        val parsedUri = Uri.parse(uri)
        return mimeType?.let {
            it.equals(MimeTypes.APPLICATION_M3U8, ignoreCase = true) || it.contains("mpegurl", ignoreCase = true)
        } == true || parsedUri.path?.endsWith(".m3u8", ignoreCase = true) == true
    }

    fun create(
        dataSourceFactory: DataSource.Factory,
        uri: String,
        mimeType: String? = null,
        loadErrorPolicy: LoadErrorHandlingPolicy? = null,
        allowChunklessPreparation: Boolean = true,
        pidAwareTsTracks: Boolean = false,
        logTsPmt: Boolean = false,
        preferredTsAudioLanguage: String? = null,
        hlsDataSourceFactory: HlsDataSourceFactory? = null
    ): MediaSource.Factory {
        if (isHls(uri, mimeType)) {
            val factory = (hlsDataSourceFactory?.let { HlsMediaSource.Factory(it) }
                ?: HlsMediaSource.Factory(dataSourceFactory))
                .setAllowChunklessPreparation(allowChunklessPreparation)
            if (pidAwareTsTracks) factory.setExtractorFactory(
                JaPidAwareHlsExtractorFactory(
                    logPmtEntries = logTsPmt,
                    preferredTsAudioLanguage = preferredTsAudioLanguage
                )
            )
            loadErrorPolicy?.let(factory::setLoadErrorHandlingPolicy)
            return object : MediaSource.Factory by factory {
                override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                    val video = factory.createMediaSource(mediaItem)
                    val subtitles = mediaItem.localConfiguration?.subtitleConfigurations.orEmpty()
                    if (subtitles.isEmpty()) return video
                    val sources = subtitles.mapNotNull { subtitle ->
                        val data = if (subtitle.uri.scheme == "file") FileDataSource.Factory() else dataSourceFactory
                        val format = Format.Builder()
                            .setSampleMimeType(subtitle.mimeType)
                            .setLanguage(subtitle.language)
                            .setSelectionFlags(subtitle.selectionFlags)
                            .setRoleFlags(subtitle.roleFlags)
                            .setLabel(subtitle.label)
                            .setId(subtitle.id)
                            .build()
                        val parser = DefaultSubtitleParserFactory()
                        if (!parser.supportsFormat(format)) return@mapNotNull null
                        val extractors = ExtractorsFactory {
                            arrayOf(SubtitleExtractor(parser.create(format), null))
                        }
                        ProgressiveMediaSource.Factory(data, extractors)
                            .enableLazyLoadingWithSingleTrack(
                                SubtitleExtractor.TRACK_ID,
                                format.buildUpon().setSampleMimeType(androidx.media3.common.MimeTypes.APPLICATION_MEDIA3_CUES)
                                    .setCodecs(format.sampleMimeType)
                                    .setCueReplacementBehavior(parser.getCueReplacementBehavior(format)).build()
                            )
                            .createMediaSource(MediaItem.fromUri(subtitle.uri))
                    }
                    return if (sources.isEmpty()) video else MergingMediaSource(video, *sources.toTypedArray())
                }
            }
        }
        return DefaultMediaSourceFactory(dataSourceFactory)
            .apply { loadErrorPolicy?.let(::setLoadErrorHandlingPolicy) }
    }
}

/**
 * Preserves separate PID-backed tracks for MPEG-TS HLS while leaving every other HLS container on
 * Media3's stock extractor path. Media3's MODE_HLS groups TS tracks by stream type, which can hide
 * all but one AAC PID when a PMT contains several language tracks.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class JaPidAwareHlsExtractorFactory(
    private val fallback: HlsExtractorFactory = DefaultHlsExtractorFactory(),
    private val logPmtEntries: Boolean = false,
    private val preferredTsAudioLanguage: String? = null
) : HlsExtractorFactory {
    private var subtitleParserFactory: SubtitleParser.Factory = DefaultSubtitleParserFactory()
    private var parseSubtitlesDuringExtraction = false
    private var loggedPmtEntries = 0

    override fun createExtractor(
        uri: Uri,
        format: Format,
        muxedCaptionFormats: List<Format>?,
        timestampAdjuster: TimestampAdjuster,
        responseHeaders: Map<String, List<String>>,
        sniffingExtractorInput: ExtractorInput,
        playerId: PlayerId
    ): HlsMediaChunkExtractor {
        val extractor = createPidAwareTsExtractor(format, muxedCaptionFormats, timestampAdjuster)
        val isTransportStream = try {
            extractor.sniff(sniffingExtractorInput)
        } catch (_: EOFException) {
            false
        } finally {
            // The HLS extractor contract allows this input to be used only for sniffing.
            sniffingExtractorInput.resetPeekPosition()
        }

        if (!isTransportStream) {
            return fallback.createExtractor(
                uri,
                format,
                muxedCaptionFormats,
                timestampAdjuster,
                responseHeaders,
                sniffingExtractorInput,
                playerId
            )
        }

        val bundled = BundledHlsMediaChunkExtractor(extractor, format, timestampAdjuster)
        if (extractor is JaLanguageHlsTsExtractor) {
            Log.i("JA_HLS_AUDIO", "extractor=language-aware-ts mode=hls")
            return object : HlsMediaChunkExtractor by bundled {
                override fun isReusable() = true
                override fun onTruncatedSegmentParsed() = extractor.resetAfterTruncatedSegment()
            }
        }
        Log.i("JA_HLS_AUDIO", "extractor=pid-aware-ts mode=single-pmt fallback=stock-for-non-ts")
        return bundled
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): HlsExtractorFactory {
        this.subtitleParserFactory = subtitleParserFactory
        fallback.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.ExperimentalApi::class)
    override fun experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction: Boolean): HlsExtractorFactory {
        this.parseSubtitlesDuringExtraction = parseSubtitlesDuringExtraction
        fallback.experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction)
        return this
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.ExperimentalApi::class)
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): HlsExtractorFactory {
        fallback.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
        return this
    }

    override fun getOutputTextFormat(sourceFormat: Format): Format = fallback.getOutputTextFormat(sourceFormat)

    private fun createPidAwareTsExtractor(
        format: Format,
        muxedCaptionFormats: List<Format>?,
        timestampAdjuster: TimestampAdjuster
    ): Extractor {
        var payloadFlags = DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM
        val captionFormats = when {
            muxedCaptionFormats != null -> {
                payloadFlags = payloadFlags or DefaultTsPayloadReaderFactory.FLAG_OVERRIDE_CAPTION_DESCRIPTORS
                muxedCaptionFormats
            }
            else -> listOf(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_CEA608).build())
        }

        format.codecs?.takeIf(String::isNotBlank)?.let { codecs ->
            if (!MimeTypes.containsCodecsCorrespondingToMimeType(codecs, MimeTypes.AUDIO_AAC)) {
                payloadFlags = payloadFlags or DefaultTsPayloadReaderFactory.FLAG_IGNORE_AAC_STREAM
            }
            if (!MimeTypes.containsCodecsCorrespondingToMimeType(codecs, MimeTypes.VIDEO_H264)) {
                payloadFlags = payloadFlags or DefaultTsPayloadReaderFactory.FLAG_IGNORE_H264_STREAM
            }
        }

        val defaultReaderFactory = DefaultTsPayloadReaderFactory(payloadFlags, captionFormats)
        val diagnosticReaderFactory = object : TsPayloadReader.Factory {
            override fun createInitialPayloadReaders() = defaultReaderFactory.createInitialPayloadReaders()

            override fun createPayloadReader(
                streamType: Int,
                esInfo: TsPayloadReader.EsInfo
            ): TsPayloadReader? {
                val reader = defaultReaderFactory.createPayloadReader(streamType, esInfo)
                if (logPmtEntries && loggedPmtEntries < MAX_PMT_ENTRIES_TO_LOG) {
                    loggedPmtEntries++
                    val descriptorHex = esInfo.descriptorBytes.take(MAX_DESCRIPTOR_BYTES)
                        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    Log.i("JA_HLS_AUDIO", "PMT_ENTRY index=$loggedPmtEntries " +
                        "streamType=0x${streamType.toString(16)} lang=${esInfo.language ?: "und"} " +
                        "audioType=${esInfo.audioType} descriptorHex=$descriptorHex " +
                        "reader=${if (reader == null) "ignored" else "recognized"} pid=not-exposed-by-media3-factory")
                }
                return reader
            }
        }

        val extractorFlags = if (parseSubtitlesDuringExtraction) 0 else TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA
        val parser = if (parseSubtitlesDuringExtraction) subtitleParserFactory else SubtitleParser.Factory.UNSUPPORTED
        preferredTsAudioLanguage?.let { language ->
            return JaLanguageHlsTsExtractor(
                JaLanguageHlsTsExtractor.MODE_HLS,
                if (parseSubtitlesDuringExtraction) 0 else JaLanguageHlsTsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                parser, timestampAdjuster,
                diagnosticReaderFactory, TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES
            ).apply { setPreferredAudioLanguage(language) }
        }
        return TsExtractor(
            TsExtractor.MODE_SINGLE_PMT,
            extractorFlags,
            parser,
            timestampAdjuster,
            diagnosticReaderFactory,
            TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES
        )
    }

    private companion object {
        const val MAX_PMT_ENTRIES_TO_LOG = 24
        const val MAX_DESCRIPTOR_BYTES = 48
    }
}

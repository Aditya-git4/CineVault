package com.example

import com.example.data.playback.MovieBoxPlaybackProvider
import com.example.data.playback.PlaybackSource
import com.example.data.playback.StreamFormat
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Backend sources carry `audioKind` (dub | sub | multi). The player uses it to
 * pick a source for the requested audio and to label the picker, so make sure
 * it survives parsing and falls back cleanly for older payloads.
 */
class AudioSourceMetadataTest {

    @Test
    fun audioKindFallsBackToTheLanguageLabel() {
        assertEquals(
            "dub",
            PlaybackSource(url = "https://cdn.example.com/a.m3u8", qualityLabel = "1080p", language = "English Dub").normalizedAudioKind
        )
        assertEquals(
            "multi",
            PlaybackSource(url = "https://cdn.example.com/a.m3u8", qualityLabel = "1080p", language = "Dual Audio (Dub + Sub)").normalizedAudioKind
        )
        assertEquals(
            "sub",
            PlaybackSource(url = "https://cdn.example.com/a.m3u8", qualityLabel = "1080p", language = "Japanese (Sub)").normalizedAudioKind
        )
        assertEquals(
            "",
            PlaybackSource(url = "https://cdn.example.com/a.m3u8", qualityLabel = "1080p", language = "").normalizedAudioKind
        )
    }

    @Test
    fun explicitAudioKindWinsOverTheLabel() {
        val source = PlaybackSource(
            url = "https://cdn.example.com/a.m3u8",
            qualityLabel = "1080p",
            language = "Unknown",
            audioKind = "dub"
        )
        assertEquals("dub", source.normalizedAudioKind)
        assertEquals("English Dub", source.audioDisplayLabel)
    }

    @Test
    fun parsePlayInfoBundleKeepsAudioKindAndProvider() {
        val json = """
            {
              "status": "AVAILABLE",
              "provider": "Nyaa",
              "sources": [
                {
                  "url": "https://cdn.example.com/dual.mkv",
                  "quality": "1080p",
                  "audioLanguage": "Dual Audio (Dub + Sub)",
                  "audioKind": "multi",
                  "provider": "Nyaa"
                }
              ]
            }
        """.trimIndent()

        val provider = MovieBoxPlaybackProvider(OkHttpClient())
        val bundle = provider.parsePlayInfoBundle(
            rawJson = json,
            canonicalMediaId = "anime_1",
            movieboxSubjectId = "",
            seasonNumber = 1,
            episodeNumber = 9,
            baseUrl = "https://api.example.com",
            resolvedVia = "worker"
        )

        assertEquals(1, bundle.playableSources.size)
        val source = bundle.playableSources.first()
        assertEquals("multi", source.normalizedAudioKind)
        assertEquals("Nyaa", source.providerName)
        assertEquals(StreamFormat.MKV, source.format)
    }
}

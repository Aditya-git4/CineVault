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

    @Test
    fun parsePlayInfoBundleKeepsMovieAudioLanguages() {
        val json = """
            {
              "status": "AVAILABLE",
              "provider": "Torrentio",
              "sources": [
                {
                  "url": "https://relay.example/api/playback/relay?u=abc",
                  "quality": "1080p",
                  "audioLanguage": "Hindi + English",
                  "audioKind": "multi",
                  "audioLanguages": ["hi", "en"],
                  "provider": "Torrentio",
                  "sizeLabel": "2.51 GB"
                },
                {
                  "url": "https://relay.example/api/playback/relay?u=def",
                  "quality": "720p",
                  "audioLanguage": "English",
                  "audioKind": "original",
                  "audioLanguages": ["en"],
                  "provider": "Torrentio"
                }
              ]
            }
        """.trimIndent()

        val provider = MovieBoxPlaybackProvider(OkHttpClient())
        val bundle = provider.parsePlayInfoBundle(
            rawJson = json,
            canonicalMediaId = "tmdb_movie_20453",
            movieboxSubjectId = "",
            seasonNumber = 0,
            episodeNumber = 0,
            baseUrl = "https://api.example.com",
            resolvedVia = "worker"
        )

        assertEquals(2, bundle.playableSources.size)
        val dual = bundle.playableSources.first { it.qualityLabel == "1080p" }
        assertEquals(listOf("hi", "en"), dual.audioLanguages)
        assertEquals("multi", dual.normalizedAudioKind)
        assertEquals("Hindi + English", dual.audioDisplayLabel)
        assertEquals("2.51 GB", dual.sizeLabel)

        val english = bundle.playableSources.first { it.qualityLabel == "720p" }
        assertEquals(listOf("en"), english.audioLanguages)
        assertEquals("English", english.audioDisplayLabel)
    }
}

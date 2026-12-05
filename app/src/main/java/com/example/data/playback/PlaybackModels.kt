package com.example.data.playback

import com.example.data.model.SeasonGroup
import com.example.data.model.SubtitleTrack

/**
 * Accurate playback availability & failure states.
 * Metadata presence alone never transitions a title to AVAILABLE.
 */
enum class PlaybackAvailabilityState(val label: String) {
    CHECKING("Checking Availability"),
    AVAILABLE("Available"),
    NOT_RELEASED("Coming Soon"),
    NO_MOVIEBOX_MATCH("Not Found on Provider"),
    NO_PROVIDER_MATCH("No Matching Title"),
    NO_STREAM_FOUND("No Stream Available"),
    DRM_PROTECTED("DRM Protected"),
    AUTHENTICATION_REQUIRED("Provider Sign-In Required"),
    PROVIDER_UNAVAILABLE("Playback Service Unavailable"),
    UNSUPPORTED_FORMAT("Unsupported Format"),
    PLAYBACK_FAILED("Playback Failed")
}

enum class StreamFormat(val label: String, val mimeType: String?, val supportedByMedia3: Boolean) {
    HLS("HLS", "application/x-mpegURL", true),
    DASH("DASH", "application/dash+xml", true),
    MP4("MP4", "video/mp4", true),
    WEBM("WebM", "video/webm", true),
    MKV("MKV", "video/x-matroska", true),
    UNSUPPORTED("Unsupported", null, false),
    UNKNOWN("Auto", null, true);

    companion object {
        fun detect(url: String, formatHint: String = "", mimeHint: String = ""): StreamFormat {
            val path = url.substringBefore('?').lowercase()
            val hint = "$formatHint $mimeHint".lowercase()
            val combined = "$path $hint"
            // Container hints win over codec hints: an MKV release with an
            // H.264 codec tag must stay MKV.
            return when {
                combined.contains(".m3u8") || Regex("\\b(?:m3u8|hls|mpegurl)\\b").containsMatchIn(hint) -> HLS
                combined.contains(".mpd") || Regex("\\bdash\\b").containsMatchIn(hint) -> DASH
                combined.contains(".mkv") || Regex("\\b(?:mkv|matroska)\\b").containsMatchIn(hint) -> MKV
                combined.contains(".webm") || Regex("\\bwebm\\b").containsMatchIn(hint) -> WEBM
                combined.contains(".mp4") || combined.contains(".m4v") ||
                    Regex("\\b(?:mp4|m4v)\\b").containsMatchIn(hint) ||
                    hint.contains("video/mp4") || hint.contains("quicktime") -> MP4
                combined.contains(".flv") || combined.contains(".wmv") || combined.contains(".rmvb") ||
                    combined.contains(".avi") || combined.contains("flash") || combined.contains("torrent") ||
                    combined.contains("magnet:") -> UNSUPPORTED
                // Codec-only hints (h264/hevc/av1) do not identify the
                // container; let ExoPlayer sniff it instead of guessing wrong.
                else -> UNKNOWN
            }
        }
    }
}

data class PlaybackLanguageOption(
    val id: String,
    val label: String,
    val languageCode: String = "",
    val subjectId: String = "",
    val isDub: Boolean = false
)

data class PlaybackSource(
    val url: String,
    val qualityLabel: String,
    val heightPx: Int = 0,
    val format: StreamFormat = StreamFormat.UNKNOWN,
    val codec: String = "",
    val language: String = "",
    val audioKind: String = "",
    val audioLanguages: List<String> = emptyList(),
    val sizeLabel: String = "",
    val headers: Map<String, String> = emptyMap(),
    val streamId: String = "",
    val expiresAtEpochMs: Long? = null,
    /** true/false when the backend bridge probed this source; null when unknown. */
    val verified: Boolean? = null,
    val isDrmProtected: Boolean = false,
    val providerName: String = "",
    val introSkipStartMs: Long = 0L,
    val introSkipEndMs: Long = 0L
) {
    /** dub | sub | multi | "" — derived from the label when the API omits it. */
    val normalizedAudioKind: String
        get() {
            val explicit = audioKind.trim().lowercase()
            if (explicit == "dub" || explicit == "sub" || explicit == "multi") return explicit
            val text = language.lowercase()
            return when {
                text.contains("dual") || text.contains("multi audio") -> "multi"
                text.contains("dub") -> "dub"
                text.contains("sub") -> "sub"
                else -> ""
            }
        }

    /** Human label for the source picker, e.g. "English Dub" or "Hindi + English". */
    val audioDisplayLabel: String
        get() = when (normalizedAudioKind) {
            "dub" -> "English Dub"
            "multi" -> language.takeIf {
                it.isNotBlank() &&
                    !it.contains("dual", ignoreCase = true) &&
                    !it.contains("multi", ignoreCase = true)
            } ?: "Dual Audio"
            "sub" -> "Japanese (Sub)"
            else -> language
        }

    val isPlayableByMedia3: Boolean
        get() = url.isNotBlank() && format.supportedByMedia3 && !isDrmProtected

    val hasIntroSkip: Boolean
        get() = introSkipEndMs > introSkipStartMs && introSkipStartMs >= 0L
}

data class PlaybackBundle(
    val canonicalMediaId: String,
    val movieboxSubjectId: String,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val sources: List<PlaybackSource> = emptyList(),
    val subtitles: List<SubtitleTrack> = emptyList(),
    val languages: List<PlaybackLanguageOption> = emptyList(),
    val activeLanguageId: String = "",
    val resolvedVia: String = "",
    val providerName: String = "",
    /** False when the requested audio had no live source and a fallback was used. */
    val requestedAudioAvailable: Boolean = true
) {
    val playableSources: List<PlaybackSource>
        get() = sources.filter { it.isPlayableByMedia3 }

    val bestQualityLabel: String
        get() = playableSources.firstOrNull()?.qualityLabel.orEmpty()
}

data class MovieBoxMappingMatch(
    val movieboxSubjectId: String,
    val matchedTitle: String,
    val releaseYear: Int = 0,
    val confidence: Double = 1.0,
    val matchReason: String = "",
    val availableLanguages: List<PlaybackLanguageOption> = emptyList()
)

data class PlaybackAvailabilityResult(
    val state: PlaybackAvailabilityState,
    val canonicalMediaId: String,
    val movieboxSubjectId: String = "",
    val providerName: String = "",
    val releaseDateLabel: String = "",
    val bestQualityLabel: String = "",
    val availableQualities: List<String> = emptyList(),
    val availableLanguages: List<PlaybackLanguageOption> = emptyList(),
    val audioLanguages: List<String> = emptyList(),
    val subtitleLanguages: List<String> = emptyList(),
    val matchedTitle: String = "",
    val message: String = "",
    val detailHint: String = "",
    val bundle: PlaybackBundle? = null,
    val seasons: List<SeasonGroup> = emptyList()
) {
    val isPlayable: Boolean
        get() = state == PlaybackAvailabilityState.AVAILABLE && (
            movieboxSubjectId.isNotBlank() ||
                providerName.isNotBlank() ||
                bundle?.playableSources?.isNotEmpty() == true
            )
}

data class ProviderHealthItem(
    val id: String,
    val name: String,
    val supportedMediaTypes: List<String> = emptyList(),
    val configured: Boolean = false,
    val enabled: Boolean = false,
    val healthy: Boolean? = null,
    val latencyMs: Long? = null,
    val message: String = "",
    val lastCheckedAt: String = "",
    val lastHealthyAt: String = ""
)

data class BackendHealthReport(
    val reachable: Boolean = false,
    val backendStatus: String = "",
    val overallStatus: String = "",
    val firebaseReady: Boolean = false,
    val latencyMs: Long? = null,
    val checkedAt: String = "",
    val metadataProviders: Map<String, Boolean> = emptyMap(),
    val playbackProviders: List<ProviderHealthItem> = emptyList(),
    val summary: String = "",
    val errorDetail: String = ""
)

data class EpisodeNavItem(
    val seasonNumber: Int,
    val episodeNumber: Int,
    val title: String
)

data class AudioTrackOption(
    val id: String,
    val label: String,
    val language: String,
    val groupIndex: Int,
    val trackIndex: Int,
    val selected: Boolean
)

package com.example.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.EndpointPaths
import com.example.data.model.ServerConfig
import com.example.data.model.StreamRoutingMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.cineVaultDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "cinevault_server_prefs"
)

class ServerConfigRepository internal constructor(
    private val dataStore: DataStore<Preferences>
) {

    constructor(context: Context) : this(context.cineVaultDataStore)

    private object Keys {
        val BASE_URL = stringPreferencesKey("server_base_url")
        val AUTH_TOKEN = stringPreferencesKey("server_auth_token")
        val WORKER_BASE_URL = stringPreferencesKey("worker_base_url")
        val SECONDARY_WORKER_BASE_URL = stringPreferencesKey("secondary_worker_base_url")
        val ROUTING_MODE = stringPreferencesKey("stream_routing_mode")
        val PREFERRED_QUALITY = stringPreferencesKey("preferred_quality")
        val PREFERRED_SPEED = floatPreferencesKey("preferred_speed")
        val PREFERRED_SUBTITLE_LANG = stringPreferencesKey("preferred_subtitle_lang")
        val PREFERRED_AUDIO = stringPreferencesKey("preferred_audio")
        val PREFERRED_AUDIO_LANGUAGE = stringPreferencesKey("preferred_audio_language")
        val HOME_PATH = stringPreferencesKey("ep_home_path")
        val SEARCH_PATH = stringPreferencesKey("ep_search_path")
        val DETAIL_PATH = stringPreferencesKey("ep_detail_path")
        val EPISODES_PATH = stringPreferencesKey("ep_episodes_path")
        val STREAM_PATH = stringPreferencesKey("ep_stream_path")
        val SUBTITLES_PATH = stringPreferencesKey("ep_subtitles_path")
        val PROXY_MEDIA_PATH = stringPreferencesKey("ep_proxy_media_path")
        val PLAY_COMPAT_PATH = stringPreferencesKey("ep_play_compat_path")
        val RECENT_SEARCHES = stringPreferencesKey("recent_searches_joined")
    }

    val configFlow: Flow<ServerConfig> = dataStore.data.map { prefs ->
        val rawSearches = prefs[Keys.RECENT_SEARCHES].orEmpty()
        val searches = if (rawSearches.isBlank()) {
            emptyList()
        } else {
            rawSearches.split("||").map { it.trim() }.filter { it.isNotBlank() }
        }
        ServerConfig(
            baseUrl = prefs[Keys.BASE_URL].orEmpty(),
            authToken = prefs[Keys.AUTH_TOKEN].orEmpty(),
            workerBaseUrl = prefs[Keys.WORKER_BASE_URL].orEmpty(),
            secondaryWorkerBaseUrl = prefs[Keys.SECONDARY_WORKER_BASE_URL].orEmpty(),
            routingMode = StreamRoutingMode.fromKey(prefs[Keys.ROUTING_MODE]),
            preferredQuality = prefs[Keys.PREFERRED_QUALITY] ?: "AUTO",
            preferredSpeed = prefs[Keys.PREFERRED_SPEED] ?: 1.0f,
            preferredSubtitleLang = prefs[Keys.PREFERRED_SUBTITLE_LANG] ?: "English",
            preferredAudio = prefs[Keys.PREFERRED_AUDIO] ?: "sub",
            preferredAudioLanguage = prefs[Keys.PREFERRED_AUDIO_LANGUAGE] ?: "auto",
            endpoints = EndpointPaths(
                homePath = prefs[Keys.HOME_PATH]?.ifBlank { "/home" } ?: "/home",
                searchPath = prefs[Keys.SEARCH_PATH]?.ifBlank { "/search" } ?: "/search",
                detailPath = prefs[Keys.DETAIL_PATH]?.ifBlank { "/detail" } ?: "/detail",
                episodesPath = prefs[Keys.EPISODES_PATH]?.ifBlank { "/episodes" } ?: "/episodes",
                streamPath = prefs[Keys.STREAM_PATH]?.ifBlank { "/stream" } ?: "/stream",
                subtitlesPath = prefs[Keys.SUBTITLES_PATH]?.ifBlank { "/subtitles" } ?: "/subtitles",
                proxyMediaPath = prefs[Keys.PROXY_MEDIA_PATH]?.ifBlank { "/proxy-media" } ?: "/proxy-media",
                playCompatPath = prefs[Keys.PLAY_COMPAT_PATH]?.ifBlank { "/play-compat" } ?: "/play-compat"
            ),
            recentSearches = searches
        )
    }

    suspend fun saveServerSettings(
        baseUrl: String,
        authToken: String,
        routingMode: StreamRoutingMode,
        endpoints: EndpointPaths,
        workerBaseUrl: String? = null,
        secondaryWorkerBaseUrl: String? = null
    ) {
        dataStore.edit { prefs ->
            prefs[Keys.BASE_URL] = baseUrl.trim().trimEnd('/')
            prefs[Keys.AUTH_TOKEN] = authToken.trim()
            if (workerBaseUrl != null) {
                prefs[Keys.WORKER_BASE_URL] = workerBaseUrl.trim().trimEnd('/')
            }
            if (secondaryWorkerBaseUrl != null) {
                prefs[Keys.SECONDARY_WORKER_BASE_URL] = secondaryWorkerBaseUrl.trim().trimEnd('/')
            }
            prefs[Keys.ROUTING_MODE] = routingMode.key
            prefs[Keys.HOME_PATH] = normalizePath(endpoints.homePath, "/home")
            prefs[Keys.SEARCH_PATH] = normalizePath(endpoints.searchPath, "/search")
            prefs[Keys.DETAIL_PATH] = normalizePath(endpoints.detailPath, "/detail")
            prefs[Keys.EPISODES_PATH] = normalizePath(endpoints.episodesPath, "/episodes")
            prefs[Keys.STREAM_PATH] = normalizePath(endpoints.streamPath, "/stream")
            prefs[Keys.SUBTITLES_PATH] = normalizePath(endpoints.subtitlesPath, "/subtitles")
            prefs[Keys.PROXY_MEDIA_PATH] = normalizePath(endpoints.proxyMediaPath, "/proxy-media")
            prefs[Keys.PLAY_COMPAT_PATH] = normalizePath(endpoints.playCompatPath, "/play-compat")
        }
    }

    suspend fun updatePlaybackPreferences(
        preferredQuality: String? = null,
        preferredSpeed: Float? = null,
        preferredSubtitleLang: String? = null,
        preferredAudio: String? = null,
        preferredAudioLanguage: String? = null,
        routingMode: StreamRoutingMode? = null
    ) {
        dataStore.edit { prefs ->
            preferredQuality?.let { prefs[Keys.PREFERRED_QUALITY] = it }
            preferredSpeed?.let { prefs[Keys.PREFERRED_SPEED] = it.coerceIn(0.5f, 2.0f) }
            preferredSubtitleLang?.let { prefs[Keys.PREFERRED_SUBTITLE_LANG] = it }
            preferredAudio?.let { prefs[Keys.PREFERRED_AUDIO] = it }
            preferredAudioLanguage?.let { prefs[Keys.PREFERRED_AUDIO_LANGUAGE] = it }
            routingMode?.let { prefs[Keys.ROUTING_MODE] = it.key }
        }
    }

    suspend fun addRecentSearch(query: String) {
        val cleaned = query.trim()
        if (cleaned.isBlank()) return
        dataStore.edit { prefs ->
            val current = prefs[Keys.RECENT_SEARCHES].orEmpty()
                .split("||")
                .map { it.trim() }
                .filter { it.isNotBlank() && !it.equals(cleaned, ignoreCase = true) }
            val updated = (listOf(cleaned) + current).take(8)
            prefs[Keys.RECENT_SEARCHES] = updated.joinToString("||")
        }
    }

    suspend fun removeRecentSearch(query: String) {
        dataStore.edit { prefs ->
            val updated = prefs[Keys.RECENT_SEARCHES].orEmpty()
                .split("||")
                .map { it.trim() }
                .filter { it.isNotBlank() && !it.equals(query, ignoreCase = true) }
            prefs[Keys.RECENT_SEARCHES] = updated.joinToString("||")
        }
    }

    private fun normalizePath(raw: String, fallback: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return fallback
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }
}

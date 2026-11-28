package com.example.data.provider

import com.example.data.model.DiscoverFilter
import com.example.data.model.MediaDetail
import com.example.data.model.MediaType
import com.example.data.model.PagedMediaResult
import com.example.data.model.ProviderCapability
import com.example.data.model.ProviderId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.io.IOException
import kotlin.math.min

class ProviderRateLimitException(
    val provider: ProviderId,
    val retryAfterMs: Long,
    message: String
) : IOException(message)

class ProviderNotConfiguredException(
    val provider: ProviderId,
    message: String
) : IllegalStateException(message)

interface MetadataProvider {
    val id: ProviderId
    val capability: ProviderCapability

    fun isConfigured(): Boolean = capability.configured

    suspend fun discover(
        filter: DiscoverFilter,
        page: Int = 1
    ): Result<PagedMediaResult>

    suspend fun search(
        query: String,
        filter: DiscoverFilter = DiscoverFilter(),
        page: Int = 1
    ): Result<PagedMediaResult>

    suspend fun fetchDetail(
        externalId: String,
        mediaTypeHint: MediaType? = null
    ): Result<MediaDetail>
}

class ProviderRateLimiter(
    private val minIntervalMs: Long
) {
    private val mutex = Mutex()
    private var lastRequestMs: Long = 0L

    suspend fun acquire() {
        mutex.withLock {
            val now = System.currentTimeMillis()
            val waitMs = (lastRequestMs + minIntervalMs) - now
            if (waitMs > 0L) {
                delay(waitMs)
            }
            lastRequestMs = System.currentTimeMillis()
        }
    }
}

object RetryExecutor {
    suspend fun <T> withRetry(
        maxAttempts: Int = 3,
        initialDelayMs: Long = 400L,
        maxDelayMs: Long = 6_000L,
        block: suspend (attempt: Int) -> T
    ): T {
        var currentDelay = initialDelayMs
        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            try {
                return block(attempt)
            } catch (ce: CancellationException) {
                throw ce
            } catch (rl: ProviderRateLimitException) {
                lastError = rl
                if (attempt == maxAttempts) throw rl
                val wait = min(maxDelayMs, rl.retryAfterMs.coerceAtLeast(currentDelay))
                delay(wait)
                currentDelay = min(maxDelayMs, currentDelay * 2)
            } catch (nc: ProviderNotConfiguredException) {
                throw nc
            } catch (e: Throwable) {
                lastError = e
                if (attempt == maxAttempts) throw e
                delay(currentDelay)
                currentDelay = min(maxDelayMs, currentDelay * 2)
            }
        }
        throw lastError ?: IOException("Retry failed without exception details")
    }
}

internal val ProviderJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

internal fun parseJsonObject(raw: String): JsonObject =
    ProviderJson.parseToJsonElement(raw) as? JsonObject
        ?: throw IOException("Expected JSON object payload")

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

internal fun JsonObject.str(key: String, default: String = ""): String {
    val el = this[key] ?: return default
    if (el is JsonNull) return default
    val raw = (el as? JsonPrimitive)?.contentOrNull ?: return default
    return if (raw == "null") default else raw
}

internal fun JsonObject.intVal(key: String, default: Int = 0): Int =
    (this[key] as? JsonPrimitive)?.intOrNull ?: default

internal fun JsonObject.doubleVal(key: String, default: Double = 0.0): Double =
    (this[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { !it.isNaN() } ?: default

internal fun JsonObject.boolVal(key: String, default: Boolean = false): Boolean =
    (this[key] as? JsonPrimitive)?.booleanOrNull ?: default

internal fun JsonArray.objAt(index: Int): JsonObject? =
    getOrNull(index) as? JsonObject

internal fun JsonArray.strAt(index: Int): String =
    (getOrNull(index) as? JsonPrimitive)?.contentOrNull?.takeIf { it != "null" }.orEmpty()

internal fun JsonArray.intAt(index: Int, default: Int = 0): Int =
    (getOrNull(index) as? JsonPrimitive)?.intOrNull ?: default

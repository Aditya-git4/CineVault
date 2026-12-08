package com.example.data.playback

import androidx.media3.common.PlaybackException

/**
 * Why a source failed. Only source-specific failures should advance to the next
 * release; decoder failures follow the device and transient failures deserve a
 * retry of the same source.
 */
enum class PlaybackFailureKind { TRANSIENT, PERMANENT, DECODER, UNKNOWN }

/** What the startup watchdog should do for the currently loading source. */
enum class StartupDecision { CONTINUE, ADVANCE, EXHAUSTED }

/** What the post-start watchdog should do when playback stops moving. */
enum class PostStartDecision { CONTINUE, RETRY, ADVANCE }

/**
 * Tunables for source failover. These are deliberately generous: a cold
 * torrent can spend ten seconds discovering metadata and several more fetching
 * its first pieces, so the old fixed 15s timer abandoned sources that were
 * about to start.
 */
data class FailoverTuning(
    /** Time allowed before the first source has delivered any media. */
    val firstSourceBudgetMs: Long = 35_000L,
    /** Time allowed for later sources, which are usually warm. */
    val laterSourceBudgetMs: Long = 25_000L,
    /** Never auto-switch away from a source before the user saw it settle. */
    val minDwellMs: Long = 6_000L,
    /** Once bytes are arriving, how long a stall is tolerated. */
    val stallTimeoutMs: Long = 12_000L,
    /** Absolute ceiling for one source, even if it keeps trickling. */
    val maxSourceLifetimeMs: Long = 60_000L,
    /**
     * How long playback may stay buffered with a frozen position and buffer
     * before the post-start watchdog re-resolves the source. This is the case
     * the startup watchdog no longer covers: a torrent bridge that dies or
     * starves an hour into a movie.
     */
    val postStartStallTimeoutMs: Long = 20_000L,
    /** Minimum gap between two automatic switches. */
    val switchCooldownMs: Long = 2_000L,
    /** Stop the automatic cascade and hand control back to the user. */
    val maxAutoSwitches: Int = 6
)

/**
 * Pure failover rules shared by the player screen and its unit tests.
 *
 * The policy is intentionally free of Android/ExoPlayer state: callers feed it
 * elapsed time, buffered progress and error codes, and it decides whether to
 * keep waiting, retry the same source, or move on.
 */
class FailoverPolicy(val tuning: FailoverTuning = FailoverTuning()) {

    fun budgetFor(sourceIndex: Int): Long =
        if (sourceIndex <= 0) tuning.firstSourceBudgetMs else tuning.laterSourceBudgetMs

    /**
     * Classify an ExoPlayer error. When the cause carries an HTTP status code,
     * that is more reliable than the generic `IO_BAD_HTTP_STATUS` code.
     */
    fun classify(errorCode: Int, httpStatus: Int? = null): PlaybackFailureKind {
        if (httpStatus != null) return classifyHttpStatus(httpStatus)
        return when (errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED -> PlaybackFailureKind.DECODER

            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> PlaybackFailureKind.PERMANENT

            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_TIMEOUT -> PlaybackFailureKind.TRANSIENT

            // A bare HTTP status error without a parsed response is most often a
            // tunnel 5xx; one retry tells us whether it was transient.
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> PlaybackFailureKind.TRANSIENT

            else -> PlaybackFailureKind.UNKNOWN
        }
    }

    fun classifyHttpStatus(status: Int): PlaybackFailureKind = when {
        status == 408 || status == 425 || status == 429 -> PlaybackFailureKind.TRANSIENT
        status in 500..599 -> PlaybackFailureKind.TRANSIENT
        status in 400..499 -> PlaybackFailureKind.PERMANENT
        else -> PlaybackFailureKind.TRANSIENT
    }

    /**
     * Retry the same source once for transient failures. A permanent failure
     * (wrong episode file, oversized file, unsupported container) cannot be
     * fixed by retrying it.
     */
    fun shouldRetrySameSource(kind: PlaybackFailureKind, alreadyRetried: Boolean): Boolean =
        !alreadyRetried && (kind == PlaybackFailureKind.TRANSIENT || kind == PlaybackFailureKind.UNKNOWN)

    /**
     * Decide what to do while the current source has not reached the first
     * frame yet.
     *
     * With no bytes seen, the source gets its full startup budget: the bridge
     * may still be resolving metadata and switching early would abandon a live
     * swarm. Once bytes are flowing, only a real stall (or the absolute
     * lifetime ceiling) advances.
     */
    fun decideStartup(
        sourceIndex: Int,
        elapsedMs: Long,
        msSinceProgressMs: Long,
        progressSeen: Boolean,
        autoSwitches: Int
    ): StartupDecision {
        if (autoSwitches >= tuning.maxAutoSwitches) return StartupDecision.EXHAUSTED
        if (elapsedMs >= tuning.maxSourceLifetimeMs) return StartupDecision.ADVANCE
        if (!progressSeen) {
            return if (elapsedMs >= budgetFor(sourceIndex)) {
                StartupDecision.ADVANCE
            } else {
                StartupDecision.CONTINUE
            }
        }
        return if (elapsedMs >= tuning.minDwellMs && msSinceProgressMs >= tuning.stallTimeoutMs) {
            StartupDecision.ADVANCE
        } else {
            StartupDecision.CONTINUE
        }
    }

    /**
     * Decide what to do after playback has already started but the position
     * and buffer have both stopped moving.
     *
     * ExoPlayer only raises `onPlayerError` when a read fails. A torrent swarm
     * that trickles just enough bytes to keep the socket alive, or a bridge
     * that restarts under the same URL, leaves the player in `STATE_BUFFERING`
     * indefinitely. Retry the same source once (it may just be a cold bridge
     * session), then advance from the same position.
     */
    fun decidePostStartStall(msSinceProgressMs: Long, alreadyRetried: Boolean): PostStartDecision {
        if (msSinceProgressMs < tuning.postStartStallTimeoutMs) return PostStartDecision.CONTINUE
        return if (alreadyRetried) PostStartDecision.ADVANCE else PostStartDecision.RETRY
    }

    fun canAutoSwitch(autoSwitches: Int): Boolean = autoSwitches < tuning.maxAutoSwitches

    /** Milliseconds still owed before another automatic switch may run. */
    fun cooldownRemainingMs(nowMs: Long, lastSwitchAtMs: Long): Long {
        if (lastSwitchAtMs <= 0L) return 0L
        return (tuning.switchCooldownMs - (nowMs - lastSwitchAtMs)).coerceAtLeast(0L)
    }
}

package com.example

import androidx.media3.common.PlaybackException
import com.example.data.playback.FailoverPolicy
import com.example.data.playback.FailoverTuning
import com.example.data.playback.PlaybackFailureKind
import com.example.data.playback.StartupDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FailoverPolicyTest {

    private val policy = FailoverPolicy()

    @Test
    fun firstSourceGetsTheLongStartupBudget() {
        assertEquals(35_000L, policy.budgetFor(0))
        assertEquals(25_000L, policy.budgetFor(1))
        assertEquals(25_000L, policy.budgetFor(7))
    }

    @Test
    fun httpClientErrorsAdvanceButServerErrorsAreRetried() {
        assertEquals(PlaybackFailureKind.PERMANENT, policy.classifyHttpStatus(404))
        assertEquals(PlaybackFailureKind.PERMANENT, policy.classifyHttpStatus(413))
        assertEquals(PlaybackFailureKind.PERMANENT, policy.classifyHttpStatus(416))
        assertEquals(PlaybackFailureKind.TRANSIENT, policy.classifyHttpStatus(408))
        assertEquals(PlaybackFailureKind.TRANSIENT, policy.classifyHttpStatus(429))
        assertEquals(PlaybackFailureKind.TRANSIENT, policy.classifyHttpStatus(502))
        assertEquals(PlaybackFailureKind.TRANSIENT, policy.classifyHttpStatus(503))
        assertEquals(PlaybackFailureKind.TRANSIENT, policy.classifyHttpStatus(504))
    }

    @Test
    fun httpStatusWinsOverTheGenericPlayerErrorCode() {
        assertEquals(
            PlaybackFailureKind.PERMANENT,
            policy.classify(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404)
        )
        assertEquals(
            PlaybackFailureKind.TRANSIENT,
            policy.classify(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 503)
        )
    }

    @Test
    fun decoderFailuresAreNotTreatedAsSourceFailures() {
        assertEquals(
            PlaybackFailureKind.DECODER,
            policy.classify(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        )
        assertEquals(
            PlaybackFailureKind.DECODER,
            policy.classify(PlaybackException.ERROR_CODE_DECODING_FAILED)
        )
        assertFalse(policy.shouldRetrySameSource(PlaybackFailureKind.DECODER, false))
    }

    @Test
    fun transientFailuresGetExactlyOneSameSourceRetry() {
        assertTrue(policy.shouldRetrySameSource(PlaybackFailureKind.TRANSIENT, false))
        assertFalse(policy.shouldRetrySameSource(PlaybackFailureKind.TRANSIENT, true))
        assertFalse(policy.shouldRetrySameSource(PlaybackFailureKind.PERMANENT, false))
        assertTrue(policy.shouldRetrySameSource(PlaybackFailureKind.UNKNOWN, false))
    }

    @Test
    fun coldSourceKeepsItsFullBudgetInsteadOfTheOldFifteenSeconds() {
        // No bytes yet at 20s: the bridge may still be resolving metadata.
        assertEquals(
            StartupDecision.CONTINUE,
            policy.decideStartup(0, 20_000L, 20_000L, progressSeen = false, autoSwitches = 0)
        )
        assertEquals(
            StartupDecision.ADVANCE,
            policy.decideStartup(0, 35_000L, 35_000L, progressSeen = false, autoSwitches = 0)
        )
        // A later source has a shorter but still generous window.
        assertEquals(
            StartupDecision.CONTINUE,
            policy.decideStartup(2, 20_000L, 20_000L, progressSeen = false, autoSwitches = 0)
        )
        assertEquals(
            StartupDecision.ADVANCE,
            policy.decideStartup(2, 25_000L, 25_000L, progressSeen = false, autoSwitches = 0)
        )
    }

    @Test
    fun aSourceThatKeepsBufferingIsNotAbandonedAtFifteenSeconds() {
        assertEquals(
            StartupDecision.CONTINUE,
            policy.decideStartup(0, 20_000L, 1_000L, progressSeen = true, autoSwitches = 0)
        )
    }

    @Test
    fun aStalledSourceIsReplacedAfterTheStallWindow() {
        assertEquals(
            StartupDecision.ADVANCE,
            policy.decideStartup(0, 20_000L, 12_000L, progressSeen = true, autoSwitches = 0)
        )
    }

    @Test
    fun automaticSwitchesAreCapped() {
        assertEquals(
            StartupDecision.EXHAUSTED,
            policy.decideStartup(
                sourceIndex = 0,
                elapsedMs = 1_000L,
                msSinceProgressMs = 1_000L,
                progressSeen = false,
                autoSwitches = policy.tuning.maxAutoSwitches
            )
        )
        assertFalse(policy.canAutoSwitch(policy.tuning.maxAutoSwitches))
        assertTrue(policy.canAutoSwitch(policy.tuning.maxAutoSwitches - 1))
    }

    @Test
    fun cooldownSeparatesAutomaticSwitches() {
        assertEquals(2_000L, policy.cooldownRemainingMs(10_000L, lastSwitchAtMs = 10_000L))
        assertEquals(500L, policy.cooldownRemainingMs(11_500L, lastSwitchAtMs = 10_000L))
        assertEquals(0L, policy.cooldownRemainingMs(12_000L, lastSwitchAtMs = 10_000L))
        assertEquals(0L, policy.cooldownRemainingMs(10_000L, lastSwitchAtMs = 0L))
    }

    @Test
    fun customTuningIsHonoured() {
        val patient = FailoverPolicy(
            FailoverTuning(
                firstSourceBudgetMs = 45_000L,
                maxAutoSwitches = 2
            )
        )
        assertEquals(
            StartupDecision.CONTINUE,
            patient.decideStartup(0, 40_000L, 40_000L, progressSeen = false, autoSwitches = 0)
        )
        assertEquals(
            StartupDecision.EXHAUSTED,
            patient.decideStartup(0, 1_000L, 1_000L, progressSeen = false, autoSwitches = 2)
        )
    }
}

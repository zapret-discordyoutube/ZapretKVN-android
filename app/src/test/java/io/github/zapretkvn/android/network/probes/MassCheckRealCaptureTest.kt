package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.ui.servers.DASH
import io.github.zapretkvn.android.ui.servers.latencyDisplay
import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencySample
import io.github.zapretkvn.android.vpn.RuntimeOutboundItem
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.android.config.JsonConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules of the mass check replayed on a REAL capture (`real_mass_check_capture.json`: the first 8 servers of the vpnbot test
 * person, the real core, one server at a time, taken by `MassCheckRealInstrumentedTest` on 2026-12-02; servers by index only).
 * No invented outcomes: the sequence, the times and the millis below are what the device measured.
 */
class MassCheckRealCaptureTest {
    private val capture = JsonConfig.parse(
        checkNotNull(javaClass.classLoader.getResourceAsStream("real_mass_check_capture.json")).use { String(it.readBytes()) },
    ) as JsonObject

    private fun JsonObject.str(key: String) = (getValue(key) as JsonPrimitive).contentOrNull!!
    private fun JsonObject.int(key: String) = (getValue(key) as JsonPrimitive).intOrNull!!
    private fun JsonObject.long(key: String) = (getValue(key) as JsonPrimitive).longOrNull!!
    private fun JsonObject.bool(key: String) = (getValue(key) as JsonPrimitive).booleanOrNull!!
    private fun JsonObject.obj(key: String) = getValue(key) as JsonObject
    private val network = "wifi:real"

    private data class Row(val index: Int, val state: LatencyProbeState)

    private val rows: List<Row> = (capture.getValue("rows") as JsonArray).map { element ->
        val o = element as JsonObject
        val state: LatencyProbeState = when (o.str("state")) {
            "success" -> LatencyProbeState.Success(LatencySample(o.int("ms"), o.long("at"), network))
            else -> LatencyProbeState.Failed(LatencyFailure.valueOf(o.str("reason")), null, o.long("at"))
        }
        Row(o.int("index"), state)
    }

    private val lastAt = rows.maxOf { row ->
        when (val state = row.state) {
            is LatencyProbeState.Success -> state.sample.measuredAtEpochMillis
            is LatencyProbeState.Failed -> checkNotNull(state.failedAtEpochMillis)
            else -> 0L
        }
    }

    private fun items() = rows.map { RuntimeOutboundItem("s${it.index}", "vless", null, it.state) }

    @Test
    fun theCaptureIsARealMixedRound() {
        assertEquals(8, rows.size)
        assertTrue("some real servers answered", rows.count { it.state is LatencyProbeState.Success } >= 3)
        assertTrue("and some real ones stayed silent", rows.count { it.state is LatencyProbeState.Failed } >= 1)
        assertTrue("a round of one server at a time with a pause takes minutes", capture.long("mass_check_ms") > 60_000L)
    }

    @Test
    fun aRepeatPressRightAfterTheRealRoundHasNothingToDoAndMatchesWhatTheDeviceSaid() {
        val plan = MassCheckPolicy.plan(items(), null, network, lastAt + 1_000L)
        assertTrue(plan.tags.isEmpty())
        assertEquals(8, plan.skipped)
        assertTrue(capture.str("repeat_message").startsWith("Проверять нечего"))
        assertFalse(capture.bool("repeat_started_round"))
        assertFalse(capture.bool("repeat_changed_a_value"))
    }

    @Test
    fun tenMinutesLaterTheWholeListIsDueAgain() {
        val plan = MassCheckPolicy.plan(items(), null, network, lastAt + MassCheckPolicy.SKIP_WITHIN_MILLIS + 1_000L)
        assertEquals(8, plan.tags.size)
        assertEquals(0, plan.skipped)
    }

    @Test
    fun theRealOutcomeSequenceNeverTripsTheSilentStreak() {
        // the real round ended with two silent servers: far from the 8 in a row that stop a round
        val watch = SilentStreakWatch()
        val stops = rows.mapIndexed { position, row ->
            watch.onResult(row.state is LatencyProbeState.Success, remaining = rows.size - position - 1)
        }
        assertFalse(stops.any { it })
        assertEquals(rows.count { it.state is LatencyProbeState.Success }, watch.answered)
        assertEquals(2, watch.silent)
    }

    @Test
    fun theSameRealServersGoingSilentTogetherDoStopTheRound() {
        // the shape of the tester report on real timings: the servers that answered for real, then eight silent ones
        val answered = rows.count { it.state is LatencyProbeState.Success }
        val watch = SilentStreakWatch()
        var stoppedAfter = -1
        val outcomes = List(answered) { true } + List(MassCheckPolicy.SILENT_STREAK_STOPS) { false }
        outcomes.forEachIndexed { position, ok ->
            if (watch.onResult(ok, remaining = 10)) stoppedAfter = position + 1
        }
        assertEquals(answered + MassCheckPolicy.SILENT_STREAK_STOPS, stoppedAfter)
    }

    @Test
    fun aRealStoppedRoundResumesWithExactlyTheServersItNeverReached() {
        val stopped = JsonConfig.parse(
            checkNotNull(javaClass.classLoader.getResourceAsStream("real_mass_check_silent_capture.json")).use { String(it.readBytes()) },
        ) as JsonObject
        val answered = stopped.int("answered")
        val silent = stopped.int("silent")
        val untouched = stopped.int("untouched")
        assertEquals(MassCheckPolicy.SILENT_STREAK_STOPS, silent)
        assertTrue(stopped.str("stop_message").startsWith("Проверка остановлена: 8 серверов подряд не ответили (до этого ответили 3)"))
        val at = lastAt
        val items = (0 until answered).map { RuntimeOutboundItem("a$it", "vless", null, LatencyProbeState.Success(LatencySample(150, at, network))) } +
            (0 until silent).map { RuntimeOutboundItem("d$it", "vless", null, LatencyProbeState.Failed(LatencyFailure.Failed, null, at)) } +
            (0 until untouched).map { RuntimeOutboundItem("u$it", "vless", null, LatencyProbeState.NotTested) }
        val plan = MassCheckPolicy.plan(items, null, network, at + 30_000L)
        assertEquals(stopped.int("resumed_total"), plan.tags.size)
        assertEquals((0 until untouched).map { "u$it" }, plan.tags)
        assertEquals(answered + silent, plan.skipped)
    }

    @Test
    fun aFailureAfterARealAnswerKeepsTheNumberLikeTheDeviceShowedIt() {
        val device = capture.obj("failed_after_answer")
        val answered = rows[device.int("index")].state as LatencyProbeState.Success
        val failedAt = device.long("failed_at")
        val state = LatencyProbeState.Failed(LatencyFailure.NoResponse, answered.sample, failedAt)
        val row = latencyDisplay(state, failedAt + 1_000L)
        assertEquals(device.str("row_value"), row.value)
        assertTrue(row.value != DASH)
        assertEquals("${answered.sample.millis} мс", row.value)
        assertEquals(Tone.Bad, row.tone)
        assertNull(row.rankMillis)
        assertTrue(row.answeredBefore)
        // the device wrote the age it saw (2 min); the replay reads the same ages from the same timestamps
        assertEquals(device.str("row_word"), latencyDisplay(state, failedAt + 1_000L).word)
        // and six minutes later the same failure is spoken in the past tense instead of vanishing
        val later = latencyDisplay(state, failedAt + 6 * 60_000L)
        assertTrue(later.word, later.word.startsWith("не отвечал 6 мин назад"))
        assertEquals(row.value, later.value)
        assertNotNull(later.word)
    }

    @Test
    fun theRealRoundSurvivesTheSavedPingFileWithAgesAndNumbers() {
        val fingerprints = rows.associate { "s${it.index}" to ServerLatencyFingerprint.of("vless", "s${it.index}") }
        val entries = ServerLatencyReducer.record(
            emptyMap(), "profile", fingerprints, rows.associate { "s${it.index}" to it.state }, lastAt,
        )
        val restored = ServerLatencyCodec.decode(ServerLatencyCodec.encode(entries)).getValue("profile")
        assertEquals(8, restored.size)
        rows.forEach { row ->
            val entry = restored.getValue("s${row.index}").relay!!
            when (val state = row.state) {
                is LatencyProbeState.Success -> assertEquals(state.sample.millis, entry.millis)
                is LatencyProbeState.Failed -> assertNull(entry.millis)
                else -> Unit
            }
        }
    }
}

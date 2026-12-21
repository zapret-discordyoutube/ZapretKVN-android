package io.github.zapretkvn.outage

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules against shared/outage-cases.json, the same file the Windows module is held to (OutageCasesTests). */
class OutageCasesTest {
    private val cases = Json.parseToJsonElement(
        generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "shared/outage-cases.json") }.first(File::isFile).readText(),
    ).jsonObject

    private fun JsonElement.millis() = Math.round(jsonPrimitive.double * 1000)
    private fun JsonObject.flag(name: String) = getValue(name).jsonPrimitive.boolean
    private fun JsonElement.texts() = jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun everyStepOfEveryOutageIsAnsweredAsWritten() {
        var steps = 0
        for (case in cases.getValue("watch").jsonArray.map { it.jsonObject }) {
            val watch = OutageWatch()
            for (step in case.getValue("steps").jsonArray.map { it.jsonObject }) {
                steps++
                val now = step.getValue("t").millis()
                val where = "${case["name"]} at ${step["t"]}"
                step["request"]?.jsonObject?.let {
                    val answer = watch.onTunnelRequest(
                        it.flag("answered"), it.flag("traffic"), it.getValue("failing").millis(), it.getValue("limit").millis(),
                        it.flag("leaving"), it.flag("held"),
                    )
                    assertEquals(where, step.getValue("expect").jsonPrimitive.content, answer.name)
                }
                if ("plan" in step) watch.planCheck(now)
                if ("due" in step) assertEquals(where, step.flag("due"), watch.checkDue(now))
                step["check"]?.let { assertEquals(where, step.flag("through"), watch.onCheck(ServerCheck.valueOf(it.jsonPrimitive.content), now)) }
                step["next"]?.let { assertEquals(where, it.millis(), watch.nextCheckAt) }
                if ("was" in step) assertEquals(where, step.flag("was"), watch.reset())
            }
        }
        assertTrue(steps > 25)
    }

    @Test
    fun everyLineIsMarkedAndClearedAsWritten() {
        var checks = 0
        for (case in cases.getValue("marks").jsonArray.map { it.jsonObject }) {
            var marks = LineMarks()
            val lines = sortedSetOf<String>()
            for (step in case.getValue("steps").jsonArray.map { it.jsonObject }) {
                val now = step.getValue("t").millis()
                step["network"]?.let { marks.onNetwork(it.jsonPrimitive.content) }
                step["line"]?.jsonPrimitive?.content?.let {
                    lines += it
                    marks.note(it, LineSign.valueOf(step.getValue("sign").jsonPrimitive.content), now)
                }
                if ("works" in step) marks.networkWorks(now)
                if ("restart" in step) {
                    val saved = marks.save(now)
                    marks = LineMarks().also { it.load(marks.network, saved) }
                }
                step["marked"]?.let { expected ->
                    checks++
                    assertEquals("${case["name"]} at ${step["t"]}", expected.texts(), lines.filter { marks.markedSince(it, now) != null })
                }
            }
        }
        assertTrue(checks > 20)
    }

    @Test
    fun theSameComplaintIsOneEventAndOtherLinesAreNotTouched() {
        val fold = cases.getValue("fold").jsonObject
        assertEquals(fold.getValue("window").millis(), RepeatFold.WINDOW_MILLIS)
        assertEquals(fold.getValue("pass").jsonPrimitive.int, RepeatFold.PASS_PER_WINDOW)
        for (p in fold.getValue("same").jsonArray.map { it.texts() }) assertEquals(RepeatFold.kind(p[0], p[1]), RepeatFold.kind(p[0], p[2]))
        for (p in fold.getValue("different").jsonArray.map { it.texts() }) assertNotEquals(RepeatFold.kind(p[0], p[1]), RepeatFold.kind(p[0], p[2]))
        for (p in fold.getValue("untouched").jsonArray.map { it.texts() }) assertFalse(RepeatFold.complaint(p[0], p[2]))
        val storm = fold.getValue("storm").jsonObject
        val perMinute = storm.getValue("perMinute").jsonPrimitive.int
        val total = perMinute * storm.getValue("minutes").jsonPrimitive.int
        val folder = RepeatFold()
        var written = 0
        var told = 0
        for (i in 0..total) {
            val verdict = folder.pass(
                storm.getValue("level").jsonPrimitive.content, storm.getValue("source").jsonPrimitive.content,
                storm.getValue("text").jsonPrimitive.content, i * 60_000L / perMinute,
            )
            if (verdict.write) written++
            for (o in verdict.over) {
                written++
                told += o.text.removePrefix("ещё ").substringBefore(' ').toInt()
            }
        }
        assertEquals(storm.getValue("written").jsonPrimitive.int, written)
        assertEquals(total - RepeatFold.PASS_PER_WINDOW, told) // nothing is lost: the counts add up
    }
}

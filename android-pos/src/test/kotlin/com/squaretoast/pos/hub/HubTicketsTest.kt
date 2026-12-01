package com.squaretoast.pos.hub

import com.squaretoast.pos.domain.CourseAction
import com.squaretoast.pos.domain.CourseState
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/** K2a (docs/plans/kds-ops.md §10.2): the LAN hub carries whole kitchen tickets, in the cloud's ticket shape. */
class HubTicketsTest {

    /** A clock the test moves by hand. */
    private class HandClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = now
    }

    private val clock = HandClock(Instant.parse("2026-11-27T20:00:00Z"))
    private val board = CourseBoard(clock)
    private val tokens = PairingTokens()

    private val mains = HubTicket(
        courseId = "course-1", orderId = "order-1", table = "T4", courseNo = 1, state = CourseState.HOLD,
        lines = listOf(HubLine(lineId = "line-1", name = "Hanger steak", qty = 2, modifiers = listOf("Medium rare", "No onion"))),
    )

    private fun JsonObject.str(key: String) = this[key]!!.jsonPrimitive.content

    @Test
    fun theStreamSendsWholeTicketsInTheCloudShape() {
        board.register(mains)
        testApplication {
            application { hubModule(board, tokens) }
            val sse = createClient { install(SSE) }
            withTimeout(10_000) {
                sse.sse("/api/v1/stream?token=${tokens.current}") {
                    val e = Json.parseToJsonElement(incoming.first().data!!).jsonObject
                    assertEquals("course-1", e.str("courseId"))
                    assertEquals("order-1", e.str("orderId"))
                    assertEquals("T4", e.str("table"))
                    assertEquals(1, e["courseNo"]!!.jsonPrimitive.content.toInt())
                    assertEquals("HOLD", e.str("state"))
                    assertEquals("2026-11-27T20:00:00Z", e.str("at")) // hub time, so screens can correct their clock
                    val line = e["lines"]!!.jsonArray.single().jsonObject
                    assertEquals("line-1", line.str("lineId"))
                    assertEquals("Hanger steak", line.str("name"))
                    assertEquals(2, line["qty"]!!.jsonPrimitive.content.toInt())
                    assertEquals(listOf("Medium rare", "No onion"), line["modifiers"]!!.jsonArray.map { it.jsonPrimitive.content })
                }
            }
        }
    }

    @Test
    fun firstFireStampsTheHubTimeAndHoldingAndFiringAgainKeepsIt() = runBlocking {
        board.register(mains)
        assertNull(board.ticket("course-1")!!.firedAt)

        val fired = board.transition("course-1", CourseAction.FIRE)
        assertEquals("2026-11-27T20:00:00Z", fired.firedAt)
        assertEquals("Hanger steak", fired.lines.single().name) // the event carries the lines too

        clock.now = Instant.parse("2026-11-27T20:03:00Z")
        board.transition("course-1", CourseAction.UNFIRE)
        clock.now = Instant.parse("2026-11-27T20:05:00Z")
        val again = board.transition("course-1", CourseAction.FIRE)
        assertEquals("2026-11-27T20:00:00Z", again.firedAt)
        assertEquals("2026-11-27T20:05:00Z", again.at)
    }

    @Test
    fun thePosFeedsPlacedTicketsAndCourseMovesToTheBoard() = runBlocking {
        val feed: KitchenFeed = board
        feed.placed(listOf(mains, mains.copy(courseId = "course-2", courseNo = 2, lines = emptyList())))
        assertEquals(CourseState.HOLD, board.state("course-2"))

        feed.moved("course-1", CourseState.FIRED)
        val t = board.ticket("course-1")!!
        assertEquals(CourseState.FIRED, t.state)
        assertEquals("2026-11-27T20:00:00Z", t.firedAt)

        feed.moved("course-404", CourseState.FIRED) // a course the hub never saw: nothing to show, nothing breaks
        assertNull(board.ticket("course-404"))
    }

    @Test
    fun aStalledSubscriberNeverBlocksThePos() = runBlocking {
        board.register(mains)
        val stalled = launch(Dispatchers.Default) { board.events.collect { awaitCancellation() } } // reads one event, then hangs
        withTimeout(5_000) { board.subscribers.first { it > 0 } }
        try {
            withTimeout(5_000) {
                repeat(2_000) { i -> board.moved("course-1", if (i % 2 == 0) CourseState.FIRED else CourseState.HOLD) }
            }
        } finally {
            stalled.cancel()
        }
    }

    @Test
    fun aMoveFromThePosReachesOpenStreams() {
        board.register(mains)
        testApplication {
            application { hubModule(board, tokens) }
            val sse = createClient { install(SSE) }
            withTimeout(10_000) {
                sse.sse("/api/v1/stream?token=${tokens.current}") {
                    val out = mutableListOf<JsonObject>()
                    incoming.take(2).collect { e ->
                        out += Json.parseToJsonElement(e.data!!).jsonObject
                        if (out.size == 1) board.moved("course-1", CourseState.FIRED) // after the snapshot arrived
                    }
                    assertEquals("HOLD", out[0].str("state"))
                    val moved = out[1]
                    assertEquals("FIRED", moved.str("state"))
                    assertEquals("Hanger steak", moved["lines"]!!.jsonArray.single().jsonObject.str("name"))
                }
            }
        }
    }
}

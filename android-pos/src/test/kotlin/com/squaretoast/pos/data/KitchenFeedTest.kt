package com.squaretoast.pos.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.squaretoast.pos.domain.CourseAction
import com.squaretoast.pos.domain.CourseState
import com.squaretoast.pos.domain.IllegalCourseTransitionException
import com.squaretoast.pos.hub.HubTicket
import com.squaretoast.pos.hub.KitchenFeed
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** K2a: the POS feeds the LAN hub only what it has committed to Room. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class KitchenFeedTest {

    private class Recording : KitchenFeed {
        val placed = mutableListOf<HubTicket>()
        val moved = mutableListOf<Pair<String, CourseState>>()
        override suspend fun placed(tickets: List<HubTicket>) { placed += tickets }
        override suspend fun moved(courseId: String, state: CourseState) { moved += courseId to state }
    }

    private lateinit var db: AppDatabase
    private lateinit var repo: OrderRepository
    private val feed = Recording()
    private val clock = Clock.fixed(Instant.parse("2026-11-27T20:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        db.menuDao().insertOptions(listOf(
            ModifierOptionEntity(id = "opt-rare", groupId = "g-temp", name = "Medium rare", priceDeltaCents = 0, available = true, position = 0),
            ModifierOptionEntity(id = "opt-onion", groupId = "g-top", name = "No onion", priceDeltaCents = 0, available = true, position = 0),
        ))
        repo = OrderRepository(db, clock, feed)
    }

    @After
    fun tearDown() = db.close()

    private fun order(orderId: UUID = UUID.randomUUID()) = PlaceOrder(
        mutationId = UUID.randomUUID(),
        orderId = orderId,
        locationId = UUID.fromString("00000000-0000-0000-0000-00000000000a"),
        tableLabel = "T12",
        lines = listOf(
            NewLine(seat = 1, course = 1, menuItemId = "burrata", name = "Burrata", quantity = 1, unitPriceCents = 1600),
            NewLine(seat = 2, course = 2, menuItemId = "steak", name = "Hanger steak", quantity = 2, unitPriceCents = 3150,
                optionIds = listOf("opt-rare", "opt-onion")),
        ),
    )

    @Test
    fun placingAnOrderFeedsOneHeldTicketPerCourseWithNamesAndModifiers() = runBlocking {
        val cmd = order()
        repo.placeOrder(cmd)

        assertEquals(listOf(1, 2), feed.placed.map { it.courseNo })
        val courses = db.orderDao().courses(cmd.orderId.toString()).associateBy { it.number }
        val steak = feed.placed.single { it.courseNo == 2 }
        assertEquals(courses.getValue(2).id, steak.courseId)
        assertEquals(cmd.orderId.toString(), steak.orderId)
        assertEquals("T12", steak.table)
        assertEquals(CourseState.HOLD, steak.state)
        assertNull(steak.firedAt)
        val line = steak.lines.single()
        assertEquals("Hanger steak", line.name)
        assertEquals(2, line.qty)
        assertEquals(listOf("Medium rare", "No onion"), line.modifiers)
        assertEquals(db.orderDao().lines(cmd.orderId.toString()).single { it.menuItemId == "steak" }.id, line.lineId)
        assertTrue(feed.placed.single { it.courseNo == 1 }.lines.single().modifiers.isEmpty())
    }

    @Test
    fun placingTheSameOrderAgainFeedsNothingNew() = runBlocking {
        val cmd = order()
        assertTrue(repo.placeOrderOnce(cmd))
        assertFalse(repo.placeOrderOnce(cmd))
        assertEquals(2, feed.placed.size)
    }

    @Test
    fun aBrokenKitchenFeedNeverFailsWhatRoomSaved() = runBlocking {
        val broken = object : KitchenFeed {
            override suspend fun placed(tickets: List<HubTicket>) = throw IllegalStateException("hub down")
            override suspend fun moved(courseId: String, state: CourseState) = throw IllegalStateException("hub down")
        }
        val repo = OrderRepository(db, clock, broken)
        val cmd = order()
        repo.placeOrder(cmd) // must not throw: the order is saved and will sync
        assertTrue(db.orderDao().order(cmd.orderId.toString()) != null)
        val mains = db.orderDao().courses(cmd.orderId.toString()).single { it.number == 1 }.id
        assertEquals(CourseState.FIRED, repo.transitionCourse(UUID.randomUUID(), mains, CourseAction.FIRE))
    }

    @Test
    fun aCourseMoveIsFedAfterItIsSaved() = runBlocking {
        val cmd = order()
        repo.placeOrder(cmd)
        val mains = db.orderDao().courses(cmd.orderId.toString()).single { it.number == 1 }.id

        repo.transitionCourse(UUID.randomUUID(), mains, CourseAction.FIRE)
        assertEquals(listOf(mains to CourseState.FIRED), feed.moved)

        assertThrows(IllegalCourseTransitionException::class.java) {
            runBlocking { repo.transitionCourse(UUID.randomUUID(), mains, CourseAction.SERVE) }
        }
        assertEquals(1, feed.moved.size) // a refused move never reaches the kitchen
    }
}

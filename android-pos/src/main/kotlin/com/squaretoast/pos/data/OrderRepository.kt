package com.squaretoast.pos.data

import androidx.room.withTransaction
import com.squaretoast.pos.domain.CourseAction
import com.squaretoast.pos.domain.CourseState
import com.squaretoast.pos.domain.CourseStateMachine
import com.squaretoast.pos.hub.HubLine
import com.squaretoast.pos.hub.HubTicket
import com.squaretoast.pos.hub.KitchenFeed
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Clock
import java.util.UUID

data class NewLine(
    val seat: Int,
    val course: Int,
    val menuItemId: String,
    val name: String,
    val quantity: Int,
    val unitPriceCents: Long,
    /** Modifier option IDs only; the server names and prices them. */
    val optionIds: List<String> = emptyList(),
)

/** mutationId is created once per user action, so a retried command can never be applied twice. */
data class PlaceOrder(
    val mutationId: UUID,
    val orderId: UUID,
    val locationId: UUID,
    val tableLabel: String,
    val lines: List<NewLine>,
)

@Serializable
private data class OrderPlacedPayload(
    val orderId: String,
    val locationId: String,
    val tableLabel: String,
    val lines: List<LinePayload>,
    val checkId: String,
    /** When the order was rung up (epoch ms): the server taxes by its local date (plan 19.6). */
    val placedAt: Long,
)

@Serializable
private data class LinePayload(
    val lineId: String,
    val courseId: String,
    val course: Int,
    val seat: Int,
    val menuItemId: String,
    val quantity: Int,
    val unitPriceCents: Long,
    val optionIds: List<String>,
)

@Serializable
private data class CourseTransitionPayload(val courseId: String, val action: String, val from: String, val to: String)

/**
 * Every command writes its domain rows and its outbox row in one Room transaction. The kitchen hub hears about a
 * change only after that transaction commits, so it never shows an order Room rolled back.
 */
class OrderRepository(
    private val db: AppDatabase,
    private val clock: Clock,
    private val kitchen: KitchenFeed = KitchenFeed.NONE,
) {

    suspend fun placeOrder(cmd: PlaceOrder) {
        val tickets = db.withTransaction { place(cmd) }
        toKitchen { kitchen.placed(tickets) }
    }

    /**
     * The order is already saved and will sync; a hub problem must not make it look failed, or staff would ring it
     * again. Logged with no order data.
     */
    private suspend fun toKitchen(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "kitchen hub feed failed")
        }
    }

    /** Writes the order inside the caller's transaction; returns its held tickets, one per course. */
    private suspend fun place(cmd: PlaceOrder): List<HubTicket> {
        require(cmd.lines.isNotEmpty()) { "an order needs at least one line" }
        for (l in cmd.lines) {
            require(l.quantity > 0) { "quantity must be positive" }
            require(l.unitPriceCents >= 0) { "price must not be negative" }
            require(l.seat > 0) { "seats start at 1" }
            require(l.course > 0) { "courses start at 1" }
        }
        val orderId = cmd.orderId.toString()
        val courseIds = cmd.lines.map { it.course }.distinct().sorted().associateWith { UUID.randomUUID().toString() }
        val lines = cmd.lines.map { l ->
            OrderLineEntity(UUID.randomUUID().toString(), orderId, courseIds.getValue(l.course), l.seat, l.menuItemId,
                l.name, l.quantity, l.unitPriceCents)
        }
        val checkId = UUID.randomUUID().toString()
        val now = clock.millis() // one sale time for the order row and what the server taxes by
        val payload = OrderPlacedPayload(orderId, cmd.locationId.toString(), cmd.tableLabel, cmd.lines.zip(lines) { n, l ->
            LinePayload(l.id, l.courseId, n.course, l.seat, l.menuItemId, l.quantity, l.unitPriceCents, n.optionIds)
        }, checkId, now)

        db.orderDao().insertOrder(OrderEntity(orderId, cmd.locationId.toString(), cmd.tableLabel, now, checkId))
        db.orderDao().insertCourses(courseIds.map { (n, id) -> CourseEntity(id, orderId, n, CourseState.HOLD) })
        db.orderDao().insertLines(lines)
        enqueue(cmd.mutationId, orderId, "ORDER_PLACED", Json.encodeToString(payload))

        // Kitchen names for the chosen options, in the order they were chosen. Room has the menu's options.
        val optionNames = db.menuDao().optionsByIds(cmd.lines.flatMap { it.optionIds }.distinct()).associate { it.id to it.name }
        return courseIds.map { (n, courseId) ->
            HubTicket(courseId = courseId, orderId = orderId, table = cmd.tableLabel, courseNo = n, state = CourseState.HOLD,
                lines = cmd.lines.zip(lines).filter { (_, l) -> l.courseId == courseId }.map { (nl, l) ->
                    HubLine(lineId = l.id, name = l.name, qty = l.quantity, modifiers = nl.optionIds.mapNotNull(optionNames::get))
                })
        }
    }

    /**
     * Places the order unless one with this orderId is already on the device. True if this call placed it. Safe
     * to call again after a double tap or a crash mid-send.
     */
    suspend fun placeOrderOnce(cmd: PlaceOrder): Boolean {
        val tickets = db.withTransaction {
            // Room transactions are exclusive, so the check and the insert are one step even across repository instances.
            if (db.orderDao().order(cmd.orderId.toString()) != null) null else place(cmd)
        } ?: return false
        toKitchen { kitchen.placed(tickets) }
        return true
    }

    /**
     * Staff tapped OK on a sync conflict. The row is kept as ACKNOWLEDGED. If the server refused a whole order,
     * the order is removed from this phone, and its unsent changes are acknowledged too, since they can never apply.
     */
    suspend fun acknowledgeConflict(mutationId: String) = db.withTransaction {
        val row = db.outboxDao().get(mutationId)
        if (row == null || row.state != OutboxState.CONFLICT) return@withTransaction
        if (row.type == "ORDER_PLACED") {
            db.outboxDao().acknowledgeAggregate(row.aggregateId)
            db.orderDao().deleteLines(row.aggregateId)
            db.orderDao().deleteCourses(row.aggregateId)
            db.orderDao().deleteOrder(row.aggregateId)
        } else {
            db.outboxDao().acknowledge(mutationId)
        }
    }

    /** The check ID to sign an offline claim with, so the claim and the synced check are the same check. */
    suspend fun checkIdOf(orderId: String): String? = db.orderDao().order(orderId)?.checkId

    suspend fun transitionCourse(mutationId: UUID, courseId: String, action: CourseAction): CourseState {
        val to = db.withTransaction {
            val course = checkNotNull(db.orderDao().course(courseId)) { "unknown course" }
            val to = CourseStateMachine.next(course.state, action)
            db.orderDao().setCourseState(courseId, to)
            enqueue(mutationId, course.orderId, "COURSE_TRANSITIONED",
                Json.encodeToString(CourseTransitionPayload(courseId, action.name, course.state.name, to.name)))
            to
        }
        toKitchen { kitchen.moved(courseId, to) }
        return to
    }

    private suspend fun enqueue(mutationId: UUID, aggregateId: String, type: String, payload: String) {
        val seq = db.outboxDao().maxSeq() + 1
        db.outboxDao().insert(OutboxEntity(mutationId.toString(), aggregateId, type, payload, seq, clock.millis()))
    }
}

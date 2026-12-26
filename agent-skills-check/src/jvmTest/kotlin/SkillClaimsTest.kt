package skills.claims

import com.steamstreet.aws.lambda.apigateway.ApiGatewayV2Http
import com.steamstreet.aws.lambda.apigateway.ApiGatewayV2HttpRequest
import com.steamstreet.aws.lambda.apigateway.ApiGatewayV2RequestContext
import com.steamstreet.aws.lambda.apigateway.ktor.APIGatewayV2KtorServer
import com.steamstreet.aws.lambda.eventbridge.EventBridgeEvent
import com.steamstreet.aws.lambda.eventbridge.processEventBridgePayload
import com.steamstreet.awskt.dynamodb.ConditionalCheckFailedException
import com.steamstreet.awskt.dynamodb.DynamoDbException
import com.steamstreet.dynamokt.AttributeValue
import com.steamstreet.dynamokt.DuplicateDynamoItemException
import com.steamstreet.dynamokt.DynamoKtSession
import com.steamstreet.dynamokt.Item
import com.steamstreet.dynamokt.ItemContainer
import com.steamstreet.dynamokt.buildFilter
import com.steamstreet.dynamokt.instantAttribute
import com.steamstreet.dynamokt.stringAttribute
import com.steamstreet.events.ApplicationEventPoster
import com.steamstreet.events.Event
import com.steamstreet.events.eventSchema
import com.steamstreet.events.post
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import skills.awskt_dynamodb_skill.OrderStatus
import skills.awskt_dynamodb_skill.addNote
import skills.awskt_dynamodb_skill.applyPayment
import skills.awskt_dynamodb_skill.createOrder
import skills.awskt_dynamodb_skill.deleteOrder
import skills.awskt_dynamodb_skill.findOrder
import skills.awskt_dynamodb_skill.ordersIn
import skills.awskt_dynamodb_skill.page
import skills.awskt_dynamodb_skill.ship
import skills.awskt_dynamodb_skill.status
import skills.awskt_testing_skill.Shipment
import skills.awskt_testing_skill.newTestTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs the DynamoDB examples of the skills against a local DynamoDB, and pins behavior that the skills
 * warn about. A failure here after a fix in awskt means that a skill needs the same update.
 */
class SkillClaimsTest {
    private val session: DynamoKtSession by lazy { runBlocking { newTestTable(LocalDynamo.endpoint()) } }

    private class Dated(override val entity: Item) : ItemContainer {
        var at by instantAttribute()
        var name: String? by stringAttribute<Dated, String?>().withDefault("fallback")
    }

    @Test
    fun `the order examples work`() = runBlocking {
        createOrder(session, "c1", "1", 500)
        assertFailsWith<DuplicateDynamoItemException> { createOrder(session, "c1", "1", 900) }

        val shipped = ship(session, "c1", "1")
        assertEquals("SHIPPED", shipped.getString("status"))
        assertEquals(1, shipped.getInt("version"))
        assertEquals("SHIPPED", status(session, "c1", "1"))
        assertFailsWith<ConditionalCheckFailedException> { ship(session, "c1", "1") }
        assertFailsWith<ConditionalCheckFailedException> { ship(session, "c1", "missing") }

        assertEquals("ring twice", addNote(session, "c1", "1", "ring twice").note)
        val order = assertNotNull(findOrder(session, "c1", "1"))
        assertEquals(listOf("1", OrderStatus.SHIPPED, 1, false), listOf(order.id, order.status, order.quantity, order.gift))
        assertFailsWith<ClassCastException> { order.note = "outside an update" }

        deleteOrder(session, "c1", "1")
        assertNull(findOrder(session, "c1", "1"))
    }

    @Test
    fun `a payment is applied once`() = runBlocking {
        assertTrue(applyPayment(session, "e1", "c1", 100))
        assertFalse(applyPayment(session, "e1", "c1", 100))
        assertEquals(100, session.get("customer#c1", "balance").getInt("cents"))
    }

    @Test
    fun `update creates a missing item`() = runBlocking {
        session.update("a", "b") { set("name", "x") }
        assertNotNull(session.getOrNull("a", "b"))
        Unit
    }

    @Test
    fun `increment and addToSet are ignored in put`() = runBlocking {
        session.put("a", "b") {
            set("name", "x")
            increment("count")
            addToSet("tags", "t")
        }
        assertEquals(setOf("pk", "sk", "name"), session.get("a", "b").allAttributes.keys)
    }

    @Test
    fun `a query returns one page unless loadAll is set`() = runBlocking {
        val large = "x".repeat(300_000)
        repeat(6) { session.put("customer#c1", "order#$it") { set("body", large) } }

        val onePage = session.query("customer#c1")
        assertTrue(onePage.items.count() < 6)
        assertNotNull(onePage.paginationToken)
        assertEquals(6, ordersIn(session, "c1", "").count())
        assertEquals(6, session.query("customer#c1") { limit = 2; loadAll = true }.items.count())
        assertEquals(6, session.scan { limit = 2 }.items.count())
    }

    @Test
    fun `paging continues from the token`() = runBlocking {
        repeat(30) { session.put("customer#c1", "order#${it + 10}") }
        val first = page(session, "c1", null)
        val second = page(session, "c1", first.next)
        assertEquals(25, first.items.size)
        assertEquals((39 downTo 10).map { "order#$it" }, (first.items + second.items).map { it.sk })
        assertNull(second.next)
    }

    @Test
    fun `or in buildFilter joins with AND`() = runBlocking {
        session.put("a", "1") { set("s", "X") }
        session.put("a", "2") { set("s", "Y") }
        val built = session.query("a") {
            buildFilter {
                equalTo("s", "X")
                or { equalTo("s", "Y") }
            }
        }
        assertEquals(0, built.items.count())
        val raw = session.query("a") {
            filter("#a = :x OR #a = :y", mapOf("#a" to "s"),
                mapOf(":x" to AttributeValue("X"), ":y" to AttributeValue("Y")))
        }
        assertEquals(2, raw.items.toList().size)
    }

    @Test
    fun `isNotNull is rejected`() {
        runBlocking {
            assertFailsWith<DynamoDbException> { session.query("a") { buildFilter { isNotNull("s") } }.items.count() }
        }
    }

    @Test
    fun `a null instant is stored as text and withDefault is ignored`() = runBlocking {
        val item = session.update("a", "b") { Dated(this).at = null }
        assertEquals("null", item.getString("at"))
        assertFailsWith<IllegalArgumentException> { Dated(item).at }
        assertNull(Dated(item).name)
    }

    @Test
    fun `the source of a schema is not used when posting`() = runBlocking {
        val sources = mutableListOf<String?>()
        val poster = object : ApplicationEventPoster {
            override suspend fun post(eventType: String, eventDetail: String, source: String?): String {
                sources += source
                return "id"
            }

            override suspend fun post(events: Collection<Event>): List<String?> = events.map { it.source }
        }
        poster.post(eventSchema<Shipment>("ShipmentSent", source = "warehouse"), Shipment("a"))
        assertEquals(listOf<String?>(null), sources)
    }

    @Test
    fun `an event with no handler succeeds`() = runBlocking {
        val event = EventBridgeEvent(detailType = "Unknown", detail = buildJsonObject { })
        processEventBridgePayload(Json.encodeToJsonElement(event)) { }
        Unit
    }

    @Test
    fun `an uncaught exception in a route becomes a 500`() = runBlocking {
        val server = APIGatewayV2KtorServer { routing { get("/") { error("broken") } } }
        val http = ApiGatewayV2Http(method = "GET", path = "/")
        val request = ApiGatewayV2HttpRequest(rawPath = "/", requestContext = ApiGatewayV2RequestContext(http = http))
        assertEquals(500, server.processRequest(request).statusCode)
    }
}

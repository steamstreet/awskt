package com.steamstreet.dynamokt

import com.steamstreet.awskt.core.AwsServiceClient
import com.steamstreet.awskt.dynamodb.BatchGetItemRequest
import com.steamstreet.awskt.dynamodb.BatchGetItemResponse
import com.steamstreet.awskt.dynamodb.BatchWriteItemRequest
import com.steamstreet.awskt.dynamodb.BatchWriteItemResponse
import com.steamstreet.awskt.dynamodb.CreateTableRequest
import com.steamstreet.awskt.dynamodb.CreateTableResponse
import com.steamstreet.awskt.dynamodb.DeleteItemRequest
import com.steamstreet.awskt.dynamodb.DeleteItemResponse
import com.steamstreet.awskt.dynamodb.DeleteTableRequest
import com.steamstreet.awskt.dynamodb.DeleteTableResponse
import com.steamstreet.awskt.dynamodb.DescribeTableRequest
import com.steamstreet.awskt.dynamodb.DescribeTableResponse
import com.steamstreet.awskt.dynamodb.DynamoDb
import com.steamstreet.awskt.dynamodb.GetItemRequest
import com.steamstreet.awskt.dynamodb.GetItemResponse
import com.steamstreet.awskt.dynamodb.PutItemRequest
import com.steamstreet.awskt.dynamodb.PutItemResponse
import com.steamstreet.awskt.dynamodb.QueryRequest
import com.steamstreet.awskt.dynamodb.QueryResponse
import com.steamstreet.awskt.dynamodb.ScanRequest
import com.steamstreet.awskt.dynamodb.ScanResponse
import com.steamstreet.awskt.dynamodb.TransactGetItemsRequest
import com.steamstreet.awskt.dynamodb.TransactGetItemsResponse
import com.steamstreet.awskt.dynamodb.TransactWriteItemsRequest
import com.steamstreet.awskt.dynamodb.TransactWriteItemsResponse
import com.steamstreet.awskt.dynamodb.UpdateItemRequest
import com.steamstreet.awskt.dynamodb.UpdateItemResponse
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A put sends a whole item rather than an update expression, so the mutators that add an update
 * expression ([MutableItem.increment], [MutableItem.addToSet], [MutableItem.addToList] and
 * [MutableItem.delete]) have to change that item too. They used to be dropped without an error.
 */
class PutMutatorTest {

    private class RecordingDynamoDb : DynamoDb {
        val updates = mutableListOf<UpdateItemRequest>()
        val deletes = mutableListOf<DeleteItemRequest>()
        val puts = mutableListOf<PutItemRequest>()
        val transactions = mutableListOf<TransactWriteItemsRequest>()

        /** Thrown by the writes that record a request, after recording it. */
        var failure: Exception? = null

        override val client: AwsServiceClient get() = error("not used")
        override suspend fun updateItem(request: UpdateItemRequest): UpdateItemResponse {
            updates += request
            return UpdateItemResponse(attributes = request.key)
        }

        override suspend fun deleteItem(request: DeleteItemRequest): DeleteItemResponse {
            deletes += request
            return DeleteItemResponse()
        }

        override suspend fun getItem(request: GetItemRequest): GetItemResponse = error("not used")
        override suspend fun putItem(request: PutItemRequest): PutItemResponse {
            puts += request
            failure?.let { throw it }
            return PutItemResponse()
        }

        override suspend fun query(request: QueryRequest): QueryResponse = error("not used")
        override suspend fun scan(request: ScanRequest): ScanResponse = error("not used")
        override suspend fun batchGetItem(request: BatchGetItemRequest): BatchGetItemResponse = error("not used")
        override suspend fun batchWriteItem(request: BatchWriteItemRequest): BatchWriteItemResponse =
            error("not used")
        override suspend fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            transactions += request
            failure?.let { throw it }
            return TransactWriteItemsResponse()
        }

        override suspend fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse =
            error("not used")
        override suspend fun createTable(request: CreateTableRequest): CreateTableResponse = error("not used")
        override suspend fun describeTable(request: DescribeTableRequest): DescribeTableResponse = error("not used")
        override suspend fun deleteTable(request: DeleteTableRequest): DeleteTableResponse = error("not used")
        override fun close() {}
    }

    private val fake = RecordingDynamoDb()
    private val session = DynamoKt("table", builder = { fake }).session()

    /** Runs [block] as a session put, a transactional put and a replacing update, which must agree. */
    private suspend fun putItems(block: suspend MutableItem.() -> Unit): Map<String, AttributeValue> {
        session.put("pk1", "sk1", block)
        session.update("pk1", "sk1") {
            replace = true
            block()
        }
        val transaction = session.transaction()
        transaction.put("pk1", "sk1", block)
        transaction.commit()

        val items = fake.puts.map { it.item } + fake.transactions.single().transactItems.map { it.put!!.item }
        assertEquals(3, items.size)
        return items.distinct().single() - setOf("pk", "sk")
    }

    @Test
    fun incrementStartsFromZero() = runTest {
        assertEquals(mapOf("count" to AttributeValue.N("3")), putItems { increment("count", 3) })
    }

    @Test
    fun incrementAddsToAValueAlreadyInTheItem() = runTest {
        val item = putItems {
            setLong("count", 5_000_000_000)
            increment("count")
            increment("count", -2)
        }

        assertEquals(mapOf("count" to AttributeValue.N("4999999999")), item)
    }

    @Test
    fun incrementOfAValueThatIsNotAWholeNumberFails() = runTest {
        assertFailsWith<IllegalStateException> {
            session.put("pk1", "sk1") {
                set("count", "five")
                increment("count")
            }
        }
        assertTrue(fake.puts.isEmpty())
    }

    @Test
    fun addToSetCreatesAndExtendsTheSet() = runTest {
        val item = putItems {
            addToSet("tags", "a")
            addToSet("tags", listOf("b", "a"))
        }

        assertEquals(setOf("a", "b"), item.getValue("tags").asSs().toSet())
        assertEquals(2, item.getValue("tags").asSs().size)
    }

    @Test
    fun addToListKeepsOrderAndExtendsAListAlreadyInTheItem() = runTest {
        val item = putItems {
            set("log", AttributeValue.L(listOf("a".attributeValue())))
            addToList("log", "b".attributeValue())
            addToList("log", "c".attributeValue())
            addToList("other", "x".attributeValue())
        }

        assertEquals(listOf("a", "b", "c").map { it.attributeValue() }, item.getValue("log").asL())
        assertEquals(listOf("x".attributeValue()), item.getValue("other").asL())
    }

    @Test
    fun theLastOfSetAndDeleteWins() = runTest {
        val item = putItems {
            set("removed", "x")
            delete("removed")
            increment("count", 4)
            set("count", 1)
        }

        assertEquals(mapOf("count" to AttributeValue.N("1")), item)
    }

    @Test
    fun theReturnedItemHasTheAddedAttributes() = runTest {
        assertEquals(2, session.put("pk1", "sk1") { increment("count", 2) }.getInt("count"))
    }

    @Test
    fun anUpdateStillSendsExpressions() = runTest {
        session.update("pk1", "sk1") {
            increment("count")
            addToSet("tags", "a")
        }

        val request = fake.updates.single()
        assertTrue(request.updateExpression!!.startsWith("ADD "), request.updateExpression)
        assertTrue(fake.puts.isEmpty())
    }
}

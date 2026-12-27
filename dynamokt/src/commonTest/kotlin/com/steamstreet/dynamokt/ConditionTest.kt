package com.steamstreet.dynamokt

import com.steamstreet.awskt.core.AwsServiceClient
import com.steamstreet.awskt.dynamodb.BatchGetItemRequest
import com.steamstreet.awskt.dynamodb.BatchGetItemResponse
import com.steamstreet.awskt.dynamodb.BatchWriteItemRequest
import com.steamstreet.awskt.dynamodb.BatchWriteItemResponse
import com.steamstreet.awskt.dynamodb.ConditionalCheckFailedException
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
import com.steamstreet.awskt.dynamodb.ReturnValuesOnConditionCheckFailure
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Condition helpers on [MutableItem] combine rather than replace each other (issue #32).
 *
 * Before the fix, `mustExist()` followed by `condition(...)` kept only the second expression but
 * both sets of names, and DynamoDB rejected the unused `#pk`.
 *
 * Also covers that puts and transactional deletes send their conditions, and that a [Transaction]
 * is sent once.
 */
class ConditionTest {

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

    @Test
    fun mustExistThenConditionKeepsBothConditionsAndNames() = runTest {
        session.update("pk1", "sk1") {
            this["status"] = "PROCESSING"
            mustExist()
            condition(
                "#status = :accepted",
                mapOf("#status" to "status"),
                mapOf(":accepted" to "ACCEPTED".attributeValue()),
            )
        }

        val request = fake.updates.single()
        assertEquals("(attribute_exists(#pk)) AND (#status = :accepted)", request.conditionExpression)
        assertEquals("pk", request.expressionAttributeNames!!["#pk"])
        assertEquals("status", request.expressionAttributeNames!!["#status"])
        assertEquals("ACCEPTED".attributeValue(), request.expressionAttributeValues!![":accepted"])
    }

    @Test
    fun everyNameInTheRequestIsUsedByAnExpression() = runTest {
        session.update("pk1", "sk1") {
            this["count"] = 1
            mustExist()
            conditionAttributeEquals("owner", "me".attributeValue())
            requireAttributeNotExists("lockedAt")
        }

        val request = fake.updates.single()
        val expressions = "${request.updateExpression} ${request.conditionExpression}"
        request.expressionAttributeNames!!.keys.forEach { name ->
            assertTrue(name in expressions, "$name is not used in: $expressions")
        }
        request.expressionAttributeValues!!.keys.forEach { value ->
            assertTrue(value in expressions, "$value is not used in: $expressions")
        }
    }

    @Test
    fun aSingleConditionIsSentUnchanged() = runTest {
        session.update("pk1", "sk1") {
            this["count"] = 1
            mustExist()
        }

        assertEquals("attribute_exists(#pk)", fake.updates.single().conditionExpression)
    }

    @Test
    fun aLaterConditionDoesNotClearReturnValuesOnFail() = runTest {
        session.update("pk1", "sk1") {
            this["count"] = 1
            condition(
                "attribute_exists(#pk)",
                mapOf("#pk" to "pk"),
                returnValuesOnFail = ReturnValuesOnConditionCheckFailure.AllOld,
            )
            conditionAttributeEquals("owner", "me".attributeValue())
        }

        assertEquals(
            ReturnValuesOnConditionCheckFailure.AllOld,
            fake.updates.single().returnValuesOnConditionCheckFailure,
        )
    }

    @Test
    fun deleteCombinesConditionsToo() = runTest {
        session.delete("pk1", "sk1") {
            mustExist()
            conditionAttributeEquals("owner", "me".attributeValue())
        }

        val request = fake.deletes.single()
        val attr = request.expressionAttributeNames!!.entries.single { it.value == "owner" }.key.removePrefix("#")
        assertEquals("(attribute_exists(#pk)) AND (#$attr = :$attr)", request.conditionExpression)
        assertEquals("pk", request.expressionAttributeNames!!["#pk"])
    }

    /** DynamoDB rejects a request that defines a placeholder no expression uses. */
    private fun assertNoUnusedPlaceholders(
        expression: String?, names: Map<String, String>?, values: Map<String, AttributeValue>?,
    ) {
        val used = Regex("[#:]\\w+").findAll(expression.orEmpty()).map { it.value }.toSet()
        assertEquals(used, names.orEmpty().keys + values.orEmpty().keys)
    }

    @Test
    fun putSendsItsConditionAlongsideTheOverwriteCheck() = runTest {
        session.put("pk1", "sk1") {
            this["status"] = "NEW"
            condition(
                "attribute_not_exists(#lock) OR #lock = :me",
                mapOf("#lock" to "lock"),
                mapOf(":me" to "me".attributeValue()),
            )
        }

        val request = fake.puts.single()
        assertEquals(
            "(attribute_not_exists(#pk)) AND (attribute_not_exists(#lock) OR #lock = :me)",
            request.conditionExpression,
        )
        assertEquals(mapOf("#pk" to "pk", "#lock" to "lock"), request.expressionAttributeNames)
        assertEquals(mapOf(":me" to "me".attributeValue()), request.expressionAttributeValues)
    }

    @Test
    fun aReplacingPutSendsItsConditionAndReportsItsFailureAsAConditionFailure() = runTest {
        fake.failure = ConditionalCheckFailedException("The conditional request failed", 400)

        assertFailsWith<ConditionalCheckFailedException> {
            session.update("pk1", "sk1") {
                replace = true
                this["status"] = "DONE"
                conditionAttributeEquals("version", AttributeValue.N("1"))
            }
        }

        val request = fake.puts.single()
        val name = request.expressionAttributeNames!!.entries.single().also { assertEquals("version", it.value) }.key
        assertEquals("$name = :${name.drop(1)}", request.conditionExpression)
        assertNoUnusedPlaceholders(
            request.conditionExpression, request.expressionAttributeNames, request.expressionAttributeValues,
        )
    }

    @Test
    fun aPutThatMayNotOverwriteStillReportsADuplicate() = runTest {
        fake.failure = ConditionalCheckFailedException("The conditional request failed", 400)

        assertFailsWith<DuplicateDynamoItemException> { session.put("pk1", "sk1") { this["status"] = "NEW" } }
    }

    @Test
    fun aPutWithoutConditionsIsSentAsBefore() = runTest {
        session.put("pk1", "sk1") { this["status"] = "NEW" }
        session.update("pk1", "sk1") {
            replace = true
            this["status"] = "NEW"
        }

        val (guarded, replacing) = fake.puts
        assertEquals("attribute_not_exists(#pk)", guarded.conditionExpression)
        assertEquals(mapOf("#pk" to "pk"), guarded.expressionAttributeNames)
        assertNull(guarded.expressionAttributeValues)
        assertNull(replacing.conditionExpression)
        assertNull(replacing.expressionAttributeNames)
        assertNull(replacing.expressionAttributeValues)
    }

    @Test
    fun aConditionThatReusesThePkPlaceholderCannotDisableTheOverwriteCheck() = runTest {
        session.put("pk1", "sk1") {
            condition("attribute_not_exists(#pk)", mapOf("#pk" to "somethingElse"))
        }

        val request = fake.puts.single()
        val guard = request.expressionAttributeNames!!.entries.single { it.value == "pk" }.key
        assertEquals("somethingElse", request.expressionAttributeNames!!["#pk"])
        assertTrue("attribute_not_exists($guard)" in request.conditionExpression!!)
    }

    @Test
    fun aTransactionalPutSendsItsCondition() = runTest {
        val transaction = session.transaction()
        transaction.put("pk1", "sk1") {
            this["status"] = "NEW"
            requireAttributeNotExists("lock")
        }
        transaction.commit()

        val put = fake.transactions.single().transactItems.single().put!!
        val name = put.expressionAttributeNames!!.entries.single { it.value == "lock" }.key
        assertEquals("(attribute_not_exists(#pk)) AND (attribute_not_exists($name))", put.conditionExpression)
        assertNoUnusedPlaceholders(
            put.conditionExpression, put.expressionAttributeNames, put.expressionAttributeValues,
        )
    }

    @Test
    fun aTransactionalDeleteSendsItsCondition() = runTest {
        val transaction = session.transaction()
        transaction.delete("pk1", "sk1") { conditionAttributeEquals("owner", "me".attributeValue()) }
        transaction.delete("pk2", "sk2")
        transaction.commit()

        val (conditional, plain) = fake.transactions.single().transactItems.map { it.delete!! }
        assertEquals(listOf("owner"), conditional.expressionAttributeNames!!.values.toList())
        assertEquals(listOf("me".attributeValue()), conditional.expressionAttributeValues!!.values.toList())
        assertNoUnusedPlaceholders(
            conditional.conditionExpression,
            conditional.expressionAttributeNames,
            conditional.expressionAttributeValues,
        )
        assertNull(plain.conditionExpression)
        assertNull(plain.expressionAttributeNames)
        assertNull(plain.expressionAttributeValues)
    }

    @Test
    fun committingInsideUseSendsTheTransactionOnce() = runTest {
        session.transaction().use {
            it.update("pk1", "sk1") { increment("count") }
            it.commit()
        }

        assertEquals(1, fake.transactions.size)
    }

    @Test
    fun aFailedCommitIsNotSentAgainByClose() = runTest {
        fake.failure = IllegalStateException("timed out")

        val thrown = assertFailsWith<IllegalStateException> {
            session.transaction().use {
                it.update("pk1", "sk1") { increment("count") }
                it.commit()
            }
        }

        assertEquals("timed out", thrown.message)
        assertEquals(1, fake.transactions.size)
    }

    @Test
    fun aFailedCommitCanBeRetriedExplicitly() = runTest {
        val transaction = session.transaction()
        transaction.update("pk1", "sk1") { increment("count") }

        fake.failure = IllegalStateException("throttled")
        assertFailsWith<IllegalStateException> { transaction.commit() }
        fake.failure = null
        transaction.commit()
        transaction.close()

        assertEquals(2, fake.transactions.size)
        assertEquals(fake.transactions[0].transactItems, fake.transactions[1].transactItems)
    }

    @Test
    fun writesAddedAfterACommitAreSentWithoutTheEarlierOnes() = runTest {
        session.transaction().use {
            it.delete("pk1", "sk1")
            it.commit()
            it.delete("pk2", "sk2")
        }

        assertEquals(
            listOf("pk1", "pk2"),
            fake.transactions.map { it.transactItems.single().delete!!.key["pk"]!!.asS() },
        )
    }

    @Test
    fun aConditionAlreadyInParenthesesGetsNoMore() = runTest {
        session.put("pk1", "sk1") {
            condition("(attribute_not_exists(a) OR attribute_not_exists(b))")
            condition("(attribute_exists(c)) OR (attribute_exists(d))")
        }

        assertEquals(
            "(attribute_not_exists(#pk)) AND ((attribute_not_exists(a) OR attribute_not_exists(b)) AND " +
                "((attribute_exists(c)) OR (attribute_exists(d))))",
            fake.puts.single().conditionExpression,
        )
    }
}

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
import kotlin.test.assertTrue

/**
 * Condition helpers on [MutableItem] combine rather than replace each other (issue #32).
 *
 * Before the fix, `mustExist()` followed by `condition(...)` kept only the second expression but
 * both sets of names, and DynamoDB rejected the unused `#pk`.
 */
class ConditionTest {

    private class RecordingDynamoDb : DynamoDb {
        val updates = mutableListOf<UpdateItemRequest>()
        val deletes = mutableListOf<DeleteItemRequest>()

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
        override suspend fun putItem(request: PutItemRequest): PutItemResponse = error("not used")
        override suspend fun query(request: QueryRequest): QueryResponse = error("not used")
        override suspend fun scan(request: ScanRequest): ScanResponse = error("not used")
        override suspend fun batchGetItem(request: BatchGetItemRequest): BatchGetItemResponse = error("not used")
        override suspend fun batchWriteItem(request: BatchWriteItemRequest): BatchWriteItemResponse =
            error("not used")
        override suspend fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse =
            error("not used")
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
}

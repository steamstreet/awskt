# DynamoKt

DynamoKt is a type-safe Kotlin library for working with AWS DynamoDB. It provides a coroutine-based API with strong typing, making DynamoDB operations more intuitive and less error-prone in Kotlin applications. Use DynamoKt when you need efficient, type-safe DynamoDB operations with support for transactions, queries, and batch operations.

## Installation

### Gradle (Kotlin DSL)

```kotlin
dependencies {
    implementation("com.steamstreet.awskt:dynamokt:3.1.1")
}
```

### Maven

```xml
<dependency>
    <groupId>com.steamstreet.awskt</groupId>
    <!-- Maven does not resolve Gradle module metadata, so name the JVM variant. -->
    <artifactId>dynamokt-jvm</artifactId>
    <version>3.1.1</version>
</dependency>
```

## Quickstart

```kotlin
import com.steamstreet.dynamokt.*
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    // Configure DynamoDB table
    val dynamoKt = DynamoKt(
        table = "users-table",
        pkName = "userId",
        skName = "sortKey"
    )

    // Create a session
    val session = dynamoKt.session()

    // Put an item
    session.put("user_123", "profile") {
        set("name", "Alice Smith")
        set("age", 30)
        set("email", "alice@example.com")
    }

    // Get an item
    val user = session.get("user_123", "profile")
    println("User name: ${user.getString("name")}")

    // Update an item
    user.update {
        set("lastLogin", System.currentTimeMillis())
        increment("loginCount")
    }
}
```

## Common Recipes

### Initialize DynamoDB connection with custom credentials

```kotlin
import com.steamstreet.awskt.core.StaticCredentialsProvider
import com.steamstreet.awskt.dynamodb.DynamoDb
import com.steamstreet.awskt.signing.AwsCredentials

val dynamoKt = DynamoKt(
    table = "my-table",
    pkName = "pk",
    skName = "sk",
    builder = { _ ->
        DynamoDb {
            region = "us-east-1"
            credentialsProvider = StaticCredentialsProvider(
                AwsCredentials(accessKeyId = "YOUR_ACCESS_KEY", secretAccessKey = "YOUR_SECRET_KEY"),
            )
        }
    }
)
```

Without a `builder`, DynamoKt uses `aws-core`'s default credentials, which read **environment
variables only**. That is right for Lambda. On ECS, EC2 or a machine that uses `~/.aws` profiles,
add `com.steamstreet.awskt:aws-sdk-credentials` and install the AWS SDK's chain once at startup:

```kotlin
AwsCredentialsDefaults.provider = sdkDefaultChainCredentialsProvider()
```

### Create and update items

```kotlin
val session = dynamoKt.session()

// Create new item
session.put("product_456", "details") {
    set("productName", "Laptop")
    set("price", 999)
    set("inStock", true)
    set("categories", listOf("electronics", "computers"))
}

// Update existing item
session.update("product_456", "details") {
    set("price", 899)  // Update price
    increment("viewCount")  // Increment counter
    delete("temporaryField")  // Remove field
    addToSet("tags", "on-sale")  // Add to set
}
```

In a `put`, which writes a whole new item, `increment` counts from zero and `addToSet` and `addToList`
start empty, unless the same block has already set the attribute. Through 3.1.18, a `put` ignored all
three, and ignored a `delete` of an attribute set earlier in the block.

### Query items with filters

```kotlin
// Query by partition key
val items = session.query("user_123") {
    forward = true  // Sort ascending
    limit = 10  // Limit results
    attributes("name", "email")  // Project specific attributes

    // Filter by sort key
    sk.startsWith("order_")

    // Add additional filters
    buildFilter {
        equalTo("status", "active")
        greaterThan("amount", 100)
    }
}.items

items.collect { item ->
    println("Order: ${item.getString("orderId")}")
}
```

Conditions in `buildFilter` are joined with `AND`. `or { }` adds an alternative to everything before
it, so put the first alternative before it and each of the others in its own `or`:

```kotlin
buildFilter {
    equalTo("status", "active")
    or { equalTo("status", "pending") }
    attributeExists("owner")   // applies to both
}
```

Through 3.1.18, `or { }` joined with `AND` too, so such a filter matched too little.

### Batch get multiple items

```kotlin
val keys = listOf(
    "user_1" to "profile",
    "user_2" to "profile",
    "user_3" to "settings"
)

val items = session.getAll(keys, consistent = true)
items.forEach { item ->
    println("${item.pk}: ${item.getString("name")}")
}
```

### Use transactions for atomic operations

```kotlin
val tx = session.transaction()

// All operations succeed or fail together
tx.put("account_1", "balance") {
    set("amount", 1000)
}

tx.update("account_2", "balance") {
    increment("amount", 100)
}

tx.delete("temp_item", "temp_sort")

// Condition check
tx.condition(
    "account_3", "info",
    "attribute_exists(#status)",
    mapOf("#status" to "status"),
    emptyMap()
)

tx.commit()  // Execute transaction
```

Call `commit()` rather than wrapping the transaction in `use { }`. `use` commits when it closes, even
if its block throws part way through. If `commit()` itself fails, calling it again resends the same
writes, so retry only when they are safe to repeat or the failure means nothing was applied.

Through 3.1.15, calling `commit()` inside `use { }` sent the transaction twice.

### Configure and use Global Secondary Indexes

```kotlin
val dynamoKt = DynamoKt(
    table = "orders-table",
    pkName = "orderId",
    skName = "timestamp"
)

// Register GSI
dynamoKt.registerIndex(
    name = "customer-index",
    pk = "customerId",
    sk = "orderDate"
)

val session = dynamoKt.session()

// Query using GSI
val customerOrders = session.query("customer_789") {
    index("customer-index", "customerId", "orderDate")
    sk.between("2024-01-01", "2024-12-31")
}.items()
```

### Handle conditional updates with optimistic locking

```kotlin
try {
    session.update("doc_123", "v1") {
        set("content", "Updated content")
        set("version", 2)

        // Only update if version matches
        conditionAttributeEquals("version", AttributeValue.N("1"))
    }
} catch (e: ConditionalCheckFailedException) {
    println("Version mismatch - document was modified")
}
```

Conditions work the same way in the block of a `put`, an `update` or a `delete`, on a session or in a
transaction, and several conditions are joined with `AND`. A `put` also requires that no item exists,
and throws `DuplicateDynamoItemException` if either check fails. In a transaction, `commit()` throws
an `AwsServiceException` with the code `TransactionCanceledException` instead. To replace an existing item only when
a condition holds, use `update` with `replace = true`.

Through 3.1.15, conditions on a `put` or on a transaction's `delete` were ignored.

### Stream query results efficiently

```kotlin
// Stream through large result sets
val allActiveUsers = session.query("status_active") {
    index("status-index", "status", "userId")
}.itemsFlow()  // Returns Flow<Item>

allActiveUsers.collect { user ->
    processUser(user)  // Process each user as it arrives
}
```

### Delete items

```kotlin
// Delete single item
session.delete("user_999", "profile")

// Delete with condition
session.delete("order_456", "2024-01-15") {
    requireAttributeNotExists("shipped")
}
```

### Work with TTL (Time To Live)

```kotlin
val dynamoKt = DynamoKt(
    table = "sessions-table",
    pkName = "sessionId",
    skName = null,
    ttlAttribute = "expiresAt"
)

session.put("session_abc", null) {
    set("userId", "user_123")
    set("createdAt", System.currentTimeMillis())
    // Item will auto-delete after this timestamp
    set("expiresAt", System.currentTimeMillis() / 1000 + 3600)
}
```

## API Reference Summary

### Core Classes

- `DynamoKt` – Main configuration class for table setup and session creation
- `DynamoKtSession` – Handles all DynamoDB operations for a specific table
- `Item` – Represents a DynamoDB item with type-safe attribute access
- `MutableItem` – Updateable item with modification tracking
- `Transaction` – Manages atomic batch operations
- `Query` – Fluent API for building and executing queries
- `DynamoKtIndex` – Represents a Global Secondary Index configuration

### Key Methods

- `DynamoKtSession.put(pk, sk, block)` – Create new item with attributes
- `DynamoKtSession.get(pk, sk)` – Retrieve item by primary key
- `DynamoKtSession.getOrNull(pk, sk)` – Retrieve item or null if not found
- `DynamoKtSession.update(pk, sk, block)` – Update existing item
- `DynamoKtSession.delete(pk, sk)` – Delete item
- `DynamoKtSession.query(pk, block)` – Query items by partition key
- `DynamoKtSession.scan(block)` – Scan entire table with filters
- `DynamoKtSession.transaction()` – Start atomic transaction
- `DynamoKtSession.getAll(keys)` – Batch get multiple items

### Item Methods

- `Item.getString(key)` – Get string attribute value
- `Item.getInt(key)` – Get integer attribute value
- `Item.getLong(key)` – Get long attribute value
- `Item.getBoolean(key)` – Get boolean attribute value
- `Item.get(key)` – Get raw AttributeValue
- `Item.update(block)` – Update item with modifications

### MutableItem Methods

- `set(key, value)` – Set attribute value
- `increment(key, amount)` – Increment numeric value
- `delete(key)` – Remove attribute
- `addToSet(key, value)` – Add to string/number set
- `removeFromSet(key, value)` – Remove from set
- `condition(expression)` – Add update condition

## Error Handling & Troubleshooting

### `NotFoundException: Unknown item`

**Cause:** Attempting to retrieve an item that doesn't exist in the table.

**Fix:** Use `getOrNull()` instead of `get()` to handle missing items gracefully:

```kotlin
val item = session.getOrNull("missing_key", "missing_sort")
if (item == null) {
    // Handle missing item
}
```

### `ConditionalCheckFailedException`

**Cause:** A conditional update/put failed because the condition wasn't met.

**Fix:** Catch the exception and handle the conflict:

```kotlin
try {
    session.update("item", "sort") {
        set("value", 100)
        condition("attribute_exists(pk)")
    }
} catch (e: ConditionalCheckFailedException) {
    // Item doesn't exist or condition failed
}
```

### `ValidationException: The provided key element does not match the schema`

**Cause:** Using wrong attribute names for partition/sort keys.

**Fix:** Verify table schema matches your DynamoKt configuration:

```kotlin
val dynamoKt = DynamoKt(
    table = "my-table",
    pkName = "correctPkName",  // Must match table schema
    skName = "correctSkName"    // Must match table schema
)
```

### `ResourceNotFoundException: Requested resource not found`

**Cause:** Table doesn't exist or wrong table name.

**Fix:** Verify table name and ensure it exists in the correct region:

```kotlin
val session = dynamoKt.session()
val description = session.describeTable()  // Verify table exists
```

### `ProvisionedThroughputExceededException`

**Cause:** Request rate exceeds provisioned capacity.

**Fix:** Implement exponential backoff or increase table capacity:

```kotlin
// Implement retry with backoff
var retries = 0
while (retries < 3) {
    try {
        session.put(pk, sk) { /* ... */ }
        break
    } catch (e: ProvisionedThroughputExceededException) {
        delay(2.0.pow(retries).seconds)
        retries++
    }
}
```

## Best Practices & Performance Notes

### When to use DynamoKt

- Building Kotlin applications that heavily interact with DynamoDB
- Need type-safe operations with compile-time checking
- Working with complex DynamoDB patterns (transactions, batch operations)
- Want coroutine-based async operations for better performance

### When not to use DynamoKt

- Simple, one-off DynamoDB operations where AWS SDK is sufficient
- Non-Kotlin JVM applications (use AWS SDK for Java instead)
- Need advanced DynamoDB Streams processing (use dedicated stream processors)

### Performance Tips

- **Use batch operations** for multiple items to reduce API calls
- **Project only needed attributes** in queries to reduce data transfer
- **Use consistent reads sparingly** as they consume more capacity
- **Leverage GSIs** for alternative access patterns instead of scans
- **Cache session objects** when using the same credentials repeatedly

### Edge Cases

- **Empty strings**: DynamoDB doesn't support empty string values; they'll be converted to null
- **Numeric precision**: Large numbers may lose precision when stored as Number type
- **Set attributes**: Sets cannot be empty and must contain unique values
- **Item size limit**: Individual items cannot exceed 400KB
- **Transaction limits**: Transactions support maximum 100 operations

### Property delegates and blocking reads

Property delegates such as `stringAttribute()`, `intAttribute()`, `enumAttribute()`, `stringSetAttribute()` and
`stringBacked()` are not suspending, and neither are `Item.allAttributes` or `Transaction.close()`. When one of them
needs a DynamoDB call, it waits in `runBlocking`, which blocks the calling thread. From 3.1.7 on, they block only when
a DynamoDB call is actually needed:

| Item | Delegated read or `allAttributes` |
|------|-----------------------------------|
| Loaded: from `get`, `getOrNull`, `getAll`, a query, a scan or `facade` | Reads from memory. No `runBlocking`, no call |
| `MutableItem` inside an update block | Reads its pending updates and attributes from memory. No `runBlocking`, no call |
| Unloaded (`unloaded(...)`), attribute already held | Reads from memory. No `runBlocking`, no call |
| Unloaded, attribute not held, or `allAttributes` | Blocks in `runBlocking` on one `GetItem`. Later reads come from memory |

`Transaction.close()` returns at once for an empty transaction. With writes, it blocks on the commit, so code that can
suspend should call `commit()` instead.

Through 3.1.6, every delegated read ran `runBlocking`, even on a loaded item. On the JVM that was only overhead. On a
single-threaded Kotlin/Native Lambda, it started a nested event loop for every attribute read. That nested loop runs
any other coroutine already queued on the thread, so code ran at unexpected points.

On a native or otherwise single-threaded handler, avoid the blocking case. Load the item with the suspending
`get`/`getOrNull` or `allAttributes()` before reading its delegates, or read a missing attribute with the suspending
`Item.get(name)`. The suspending reads never block.

### Design Patterns

```kotlin
// Repository pattern
class UserRepository(private val session: DynamoKtSession) {
    suspend fun findById(userId: String): User? {
        return session.getOrNull(userId, "profile")?.let { item ->
            User(
                id = item.pk,
                name = item.getString("name") ?: "",
                email = item.getString("email") ?: ""
            )
        }
    }

    suspend fun save(user: User) {
        session.put(user.id, "profile") {
            set("name", user.name)
            set("email", user.email)
            set("updatedAt", Instant.now().toString())
        }
    }
}
```

## Versioning & Migration Notes

DynamoKt is versioned with the rest of awskt. The current line is 3.1, published as
`com.steamstreet.awskt:dynamokt`.

3.0 replaced the AWS SDK's `DynamoDbClient` with awskt's own `DynamoDb` client. It also moved
`AttributeValue` into `com.steamstreet.dynamokt` and changed the credentials, date and enum-serializer
APIs. See [Migrating from awskt 2.x to 3.x](migrating-2.x-to-3.x.md).

3.1.7 stopped the property delegates, `Item.allAttributes` and `Transaction.close()` from running `runBlocking` when
no DynamoDB call is needed. Results are unchanged. See [Property delegates and blocking reads](#property-delegates-and-blocking-reads).

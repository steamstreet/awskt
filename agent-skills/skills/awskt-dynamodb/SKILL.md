---
name: awskt-dynamodb
description: Read and write DynamoDB from Kotlin with awskt's dynamokt. Use when code uses DynamoKt, DynamoKtSession, Item, MutableItem or dynamokt-exposed, or when adding keys, queries, indexes, conditions, transactions, TTL or an entity class to an awskt project. Covers calls that silently do nothing.
license: MIT
---

# DynamoDB with dynamokt

`dynamokt` (package `com.steamstreet.dynamokt`) works on native and the JVM. The API is smaller than
it looks, and several plausible calls do not exist or are ignored. Use what is shown here, and check
the source before using anything else.

If the project already uses `com.steamstreet.dynamokt.exposed`, stay with it and read
[references/exposed.md](references/exposed.md). Do not mix the two styles in one service.

## Set up a table

Create one `DynamoKt` per table for the life of the process. A session is cheap and can be shared.

```kotlin commonMain
import com.steamstreet.dynamokt.DynamoKt
import com.steamstreet.dynamokt.DynamoKtSession
import com.steamstreet.env.Env

val orders: DynamoKt by lazy {
    DynamoKt(table = Env["TABLE_NAME"], pkName = "pk", skName = "sk", ttlAttribute = "expiresAt").apply {
        registerIndex("gsi1", pk = "_gsi1pk", sk = "_gsi1sk")
    }
}

val session: DynamoKtSession by lazy { orders.session() }
```

Use prefixed string keys, such as `customer#42` and `order#2026-01-31#1001`. A key prefix makes
`startsWith` queries possible.

## Create, read, update, delete

```kotlin commonMain
import com.steamstreet.dynamokt.AttributeValue
import com.steamstreet.dynamokt.DynamoKtSession
import com.steamstreet.dynamokt.Item
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** Fails with DuplicateDynamoItemException if the order exists. */
suspend fun createOrder(session: DynamoKtSession, customer: String, order: String, cents: Int): Item =
    session.put("customer#$customer", "order#$order") {
        set("status", "PLACED")                 // String, Int, Enum or Instant
        setLong("totalCents", cents.toLong())   // Long
        setBoolean("gift", false)               // Boolean
        set("placedAt", Clock.System.now())
        setGSI(1, pk = "status#PLACED", sk = "order#$order")
        setTTL(90.days)                         // needs ttlAttribute on DynamoKt
    }

suspend fun status(session: DynamoKtSession, customer: String, order: String): String? =
    session.getOrNull("customer#$customer", "order#$order", consistent = true)?.getString("status")

/** Fails with ConditionalCheckFailedException unless the order exists and is still PLACED. */
suspend fun ship(session: DynamoKtSession, customer: String, order: String): Item =
    session.update("customer#$customer", "order#$order") {
        mustExist()
        condition("#current = :placed", mapOf("#current" to "status"), mapOf(":placed" to AttributeValue("PLACED")))
        set("status", "SHIPPED")
        increment("version")
        addToSet("tags", "shipped")
        setGSI(1, pk = "status#SHIPPED", sk = "order#$order")
    }

suspend fun deleteOrder(session: DynamoKtSession, customer: String, order: String) {
    session.delete("customer#$customer", "order#$order")
}
```

| Call | What it does |
|---|---|
| `put(pk, sk) { }` | Creates. Throws `DuplicateDynamoItemException` if the item exists |
| `put(pk, sk, attributes)` | Creates or replaces the whole item, with no check |
| `update(pk, sk) { }` | Changes the named attributes. **Creates the item if it is missing**, unless you call `mustExist()` |
| `get` / `getOrNull` | Throws `NotFoundException` / returns null when missing |
| `getAll(keys)` | Batch get, with chunking and retries. Missing items are left out, in no fixed order |

Conditions are joined with AND. Always name attributes through a placeholder. Do not use placeholders
that start with `#attr`, `:attr` or `#pk`, because dynamokt generates those.

## Query

```kotlin commonMain
import com.steamstreet.dynamokt.DynamoKtSession
import com.steamstreet.dynamokt.Item
import com.steamstreet.dynamokt.buildFilter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList

/** Every matching order. Without loadAll, a query returns one page of at most 1 MB. */
suspend fun ordersIn(session: DynamoKtSession, customer: String, month: String): Flow<Item> =
    session.query("customer#$customer") {
        sk.startsWith("order#$month")
        loadAll = true
    }.items

class Page(val items: List<Item>, val next: String?)

/** One page, newest first, with a token for the next one. */
suspend fun page(session: DynamoKtSession, customer: String, after: String?): Page {
    val result = session.query("customer#$customer") {
        sk.startsWith("order#")
        reversed()
        limit = 25
        token = after
    }
    return Page(result.items.toList(), result.paginationToken)
}

/** An index registered with registerIndex. */
suspend fun largePlacedOrders(session: DynamoKtSession): Flow<Item> =
    session.queryIndex("gsi1", "status#PLACED") {
        buildFilter { greaterThanOrEqualTo("totalCents", 10_000) }
        loadAll = true
    }.items
```

- **Set `loadAll = true` unless you are paging.** Without it, a long result is cut short with no
  error. `queryDelete` has the same default, and deletes only the first page.
- With `loadAll`, `limit` is the page size and not a cap. Use `.take(n)` on the flow for a cap.
- `limit` counts items before the filter, so a page can be empty while `paginationToken` is not null.
- A pagination token is readable JSON holding the keys. Do not return it to a client who must not see
  them.
- `scan` always reads the whole table, and ignores `limit`, `token`, `consistent` and `index`.
- Sort key conditions: `sk.isEqual`, `sk.startsWith`, `sk.between("a".."b")`, `sk.lessThan`,
  `sk.lessThanOrEqualTo`, `sk.greaterThan`, `sk.greaterThanOrEqualTo`.

## Transactions

```kotlin commonMain
import com.steamstreet.awskt.dynamodb.TransactionCanceledException
import com.steamstreet.dynamokt.DynamoKtSession
import kotlin.time.Duration.Companion.days

/**
 * Returns false if this payment was already applied. The [key] names the business fact, such as
 * `PaymentReceived/<payment id>`. Do not pass the id of an EventBridge event.
 */
suspend fun applyPayment(session: DynamoKtSession, key: String, customer: String, cents: Int): Boolean {
    val tx = session.transaction()
    tx.put("applied#$key", "applied") { setTTL(30.days) }     // longer than any queue keeps a message
    tx.update("customer#$customer", "balance") { increment("cents", cents) }
    return try {
        tx.commit()
        true
    } catch (e: TransactionCanceledException) {
        // Reasons are in the order the operations were added. The first one is the marker.
        if (e.cancellationReasons.firstOrNull()?.code == "ConditionalCheckFailed") false else throw e
    }
}
```

- **Call `commit()` exactly once, and do not wrap the transaction in `use { }`.** `use` commits on
  close even when the block throws part way through. In 3.1.15 and earlier it also sends the
  transaction a second time after an explicit `commit()`.
- Keep a marker for longer than the source can deliver the message again. A dead-letter queue holds one
  for up to 14 days.
- If several handlers keep markers in one table, start each key with the handler's name. Otherwise the
  first handler to finish makes the others skip the work.
- `Transaction.put { }` requires the item not to exist, as `session.put { }` does. From 3.1.16, a
  condition in either block is joined to that check with AND, so `mustExist()` there always fails.
- An item can appear only once in a transaction, and a transaction holds at most 100 operations.
- To require something of an item without writing it, use `tx.condition(pk, sk, expression, names, values)`.

## Calls that silently do the wrong thing

| Do not | Because | Do |
|---|---|---|
| `increment`, `addToSet` or `addToList` inside `put { }` | Ignored in 3.1.18 and earlier. Later versions start from an empty item | On an older version, `set` the starting value, or use `update { }` |
| `condition(...)` inside `session.put { }`, `tx.put { }`, `tx.delete { }` or `update { replace = true }` | Ignored in 3.1.15 and earlier | Upgrade. On an older version, use `update { }` or `session.delete { }` with the condition, or `tx.condition` on a different item |
| `buildFilter { or { a; b } }` for "a or b" | The conditions inside one `or` are joined with AND, and from 3.1.19 a first `or` with several throws. In 3.1.18 and earlier, every `or` joins with AND | `buildFilter { a; or { b } }` from 3.1.19. On an older version, `filter("#a = :x OR #a = :y", names, values)` |
| `buildFilter { isNotNull(...) }` | DynamoDB rejects the expression | `attributeExists(...)` |
| `withDefault(...)` on a delegate | It is ignored | Pass the default to the delegate function |
| Assign null to an `instantAttribute` or `localDateAttribute` | It stores the text `null`, and the next read fails | `item.delete("name")` in an `update { }` |

These do not exist: `itemsFlow()`, `items()` on a query result, `filter { }` with a lambda,
`removeFromSet`, `onFailure`.

## Entities

Property delegates give an item typed properties. The class takes an `Item` to read, and a
`MutableItem` to write.

```kotlin commonMain
import com.steamstreet.dynamokt.DynamoKtSession
import com.steamstreet.dynamokt.Item
import com.steamstreet.dynamokt.ItemContainer
import com.steamstreet.dynamokt.boolAttribute
import com.steamstreet.dynamokt.enumAttribute
import com.steamstreet.dynamokt.intAttribute
import com.steamstreet.dynamokt.stringAttribute

enum class OrderStatus { PLACED, SHIPPED }

class Order(override val entity: Item) : ItemContainer {
    val id: String get() = entity.sk!!.removePrefix("order#")
    var status: OrderStatus by enumAttribute(OrderStatus.PLACED)
    var note: String? by stringAttribute()
    var quantity: Int by intAttribute(default = 1)
    var gift: Boolean by boolAttribute(default = false)
}

suspend fun findOrder(session: DynamoKtSession, customer: String, id: String): Order? =
    session.getOrNull("customer#$customer", "order#$id")?.let(::Order)

suspend fun addNote(session: DynamoKtSession, customer: String, id: String, text: String): Order =
    Order(session.update("customer#$customer", "order#$id") {
        mustExist()
        Order(this).note = text
    })
```

Assigning to a property outside an `update` or `put` block throws `ClassCastException`.

For a `@Serializable` class, `put(value)` inside a block writes its properties as attributes, and
`item.deserialize<T>()` reads them back. `setObject(key, value)` and `item.getObject<T>(key)` do the
same for one attribute.

## Errors

From `com.steamstreet.awskt.dynamodb`: `ConditionalCheckFailedException`, `TransactionCanceledException`,
`ValidationException`, `ResourceNotFoundException`. From `com.steamstreet.dynamokt`:
`DuplicateDynamoItemException`. From `com.steamstreet.exceptions`: `NotFoundException`.

The client retries throttling and safe transport failures itself. Do not add a retry loop. A write
with `increment` is not retried after an ambiguous network failure, so that it cannot apply twice. The
exception reaches your handler, and the event source retries it.

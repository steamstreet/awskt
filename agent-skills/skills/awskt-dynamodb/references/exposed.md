# dynamokt-exposed

A typed table DSL in the style of JetBrains Exposed, package `com.steamstreet.dynamokt.exposed`. Read
this only when the project already depends on `dynamokt-exposed`, or the user asks for it.

```kotlin commonMain
import com.steamstreet.awskt.dynamodb.ConditionalCheckFailedException
import com.steamstreet.dynamokt.exposed.Database
import com.steamstreet.dynamokt.exposed.ResultRow
import com.steamstreet.dynamokt.exposed.Table
import com.steamstreet.dynamokt.exposed.insert
import com.steamstreet.dynamokt.exposed.plus
import com.steamstreet.dynamokt.exposed.selectAll
import com.steamstreet.dynamokt.exposed.update

object Orders : Table("orders") {
    val customer = varchar("customer").partitionKey()
    val id = varchar("id").sortKey()
    val status = varchar("status")
    val version = integer("version")
    val note = varchar("note").nullable()

    val byStatus = gsi("byStatus") {
        partitionKey(status)
        sortKey(id)
    }
}

val database: Database by lazy { Database.connect() }

suspend fun insertOrder(customer: String, id: String) {
    Orders.insert(database) {
        it[Orders.customer] = customer
        it[Orders.id] = id
        it[status] = "PLACED"
        it[version] = 1
        it.ifNotExists()        // without this, insert replaces an existing item
    }
}

suspend fun shipOrder(customer: String, id: String, expected: Int): Boolean = try {
    Orders.update(database, { (Orders.customer eq customer) and (Orders.id eq id) }) {
        it[status] = "SHIPPED"
        it[version] = version + 1
        it.condition { version eq expected }
    }
    true
} catch (e: ConditionalCheckFailedException) {
    false
}

suspend fun placedOrders(): List<ResultRow> =
    Orders.selectAll(database).where { Orders.status eq "PLACED" }.toList()
```

- `insert` replaces an existing item unless you call `ifNotExists()`. This is the opposite of
  `session.put { }` in `dynamokt`.
- `update` creates a missing item unless you call `ifExists()`.
- A query picks its index from the condition. It throws `NoIndexMatchException` when no partition key
  is fixed with `eq`.
- `toList()` and `asFlow()` read every page. `page()` reads one, and `startAfter(token)` continues.
- `database.transaction { }` commits when the block ends, and commits nothing if the block throws.
  Inside it, call the operations without the `database` argument.
- Set and list changes in an update are not supported.
- Stream handlers give you `dynamokt` items, not `ResultRow`.

The full guide is
[dynamokt-exposed/README.md](https://github.com/steamstreet/awskt/blob/3.1.x/dynamokt-exposed/README.md).

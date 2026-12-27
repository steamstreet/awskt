@file:OptIn(ExperimentalTime::class)

package com.steamstreet.dynamokt

import com.steamstreet.awskt.dynamodb.ConditionalCheckFailedException
import com.steamstreet.awskt.dynamodb.PutItemRequest
import com.steamstreet.awskt.dynamodb.ReturnValue
import com.steamstreet.awskt.dynamodb.ReturnValuesOnConditionCheckFailure
import com.steamstreet.awskt.dynamodb.UpdateItemRequest
import com.steamstreet.awskt.dynamodb.orNullIfEmpty
import com.steamstreet.exceptions.DuplicateItemException
import com.steamstreet.exceptions.NotFoundException
import kotlin.reflect.KProperty1
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

public class DuplicateDynamoItemException(pk: String, sk: String?, item: Item? = null) : DuplicateItemException(
    "${pk}${if (sk != null) ":$sk" else ""}"
)

/**
 * An item that can be updated. Never created directly, this is used when calling update on an item
 * or via the session.
 */
public class MutableItem internal constructor(dynamo: DynamoKtSession, attributes: Map<String, AttributeValue>) :
    Item(dynamo, attributes) {
    public class Update(public val type: String, public val expression: String)

    internal val updates = HashMap<String, AttributeValueUpdate>()
    internal val attributeNames = HashMap<String, String>()
    internal val attributeValues = HashMap<String, AttributeValue>()
    internal var updateExpressions = ArrayList<Update>()

    /**
     * The attributes that this block leaves on an item that starts empty, which is what a put sends.
     * [updateExpressions] says the same thing to an update.
     */
    private val putAttributes = LinkedHashMap<String, AttributeValue>()

    private var attributeIndex = 1

    /**
     * The attribute placeholder allocated for each attribute that is having values added to it as a
     * set, so that repeated additions to the same attribute share a single ADD expression.
     */
    private val setAdditions = HashMap<String, String>()

    /**
     * Parse a key component that may contain array indices (e.g., "items[2]" or "name")
     * Returns a pair of (base name, suffix with brackets)
     */
    private fun parseKeyComponent(component: String): Pair<String, String> {
        val bracketIndex = component.indexOf('[')
        return if (bracketIndex >= 0) {
            component.substring(0, bracketIndex) to component.substring(bracketIndex)
        } else {
            component to ""
        }
    }

    /**
     * A condition expression that is evaluated when updating. If the condition fails,
     * the update will not occur.
     */
    internal var conditionExpression: String? = null

    /**
     * Set to true to prevent this from overwriting any attributes from an existing item.
     */
    public var doNotOverwrite: Boolean = false

    /**
     * Set to true to completely replace an item if it already exists (or adds a new one if it doesn't)
     */
    public var replace: Boolean = false

    /**
     * The values that are returned when the update is called. Defaults to all new
     * values, but might be useful to return only updated values for example.
     */
    public var returnValues: ReturnValue = ReturnValue.AllNew

    /**
     * Defines whether to return the old item when a conditional check fails.
     */
    private var conditionalCheckFailReturn: ReturnValuesOnConditionCheckFailure =
        ReturnValuesOnConditionCheckFailure.None

    /**
     * Get the attribute with the given name. Attempts to use the updated value if it
     * is available.
     */
    override suspend fun get(name: String): AttributeValue? = fromMemory(name)

    /** A mutable item never reads from DynamoDB: it answers from its attributes and updates. */
    internal override fun canAnswerFromMemory(name: String): Boolean = true

    internal override fun fromMemory(name: String): AttributeValue? {
        val value = attributes[name]
        val update = updates[name]
        return when {
            update == null -> {
                value
            }
            update.action == AttributeAction.Delete -> {
                null
            }

            else -> {
                update.value
            }
        }
    }

    public fun update(): MutableItem {
        return this
    }

    /**
     * Adds a condition to prevent an existing item from being overwritten. Optionally
     * set a flag to return the old item if this condition fails.
     */
    public fun doNoOverwrite(returnValuesInResponse: Boolean = false) {
        this.doNotOverwrite = true
        if (returnValuesInResponse) {
            this.conditionalCheckFailReturn = ReturnValuesOnConditionCheckFailure.AllOld
        }
    }

    /**
     * Get all updates currently pending for this item.
     */
    public val allUpdates: Map<String, AttributeValueUpdate>
        get() {
            return updates
        }

    public operator fun set(key: String, value: String?) {
        set(key, value?.let { AttributeValue(value) })
    }

    public operator fun set(key: String, value: Instant?) {
        set(key, value?.toString())
    }

    public fun <V : ItemContainer, T> set(property: KProperty1<V, T>, value: T) {
        if (value is String?) {
            set(property.name, value)
        }
    }

    public operator fun set(key: String, value: Int?) {
        set(key, value?.let { AttributeValue.N(value.toString()) })
    }

    public fun setLong(key: String, value: Long?) {
        set(key, value?.let { AttributeValue.N(value.toString()) })
    }

    public fun setBoolean(key: String, value: Boolean?) {
        set(key, value?.let { AttributeValue.Bool(value) })
    }

    /**
     * Set the value to an enumerated value, which uses the 'name' field as its string value.
     */
    public operator fun set(key: String, value: Enum<*>?) {
        set(key, value?.name)
    }

    public operator fun set(key: String, value: AttributeValue?) {
        val newKey = key.split(".").joinToString(".") { keyElement ->
            val (baseName, suffix) = parseKeyComponent(keyElement)
            "#attr${attributeIndex++}".also {
                attributeNames[it] = baseName
            } + suffix
        }

        if (value != null) {
            val attrValue = "attr${attributeIndex++}"
            updateExpressions.add(Update("SET", "$newKey = :$attrValue"))
            attributeValues[":$attrValue"] = value
        } else {
            updateExpressions.add(Update("REMOVE", newKey))
        }
        updates[key] = AttributeValueUpdate(value,
            if (value != null) AttributeAction.Put else AttributeAction.Delete)
        if (value != null) putAttributes[key] = value else putAttributes.remove(key)
    }

    /**
     * Increment an attribute value. An attribute that does not exist counts from zero.
     *
     * In a put, which starts from an empty item, this adds to the value set earlier in the block, or
     * to zero.
     */
    public fun increment(key: String, amount: Int = 1) {
        if (amount != 0) {
            incrementForPut(key, amount)
            val attr = "attr${attributeIndex++}"
            attributeNames["#$attr"] = key
            attributeValues[":$attr"] = AttributeValue.N(amount.toString())
            updateExpressions.add(Update("ADD", "#$attr :$attr"))
        }
    }

    private fun incrementForPut(key: String, amount: Int) {
        val current = putAttributes[key]
        // Only a value set earlier in this block can be here, and an update that sets and increments
        // one attribute is rejected by DynamoDB, so this never fails a working update.
        val number = if (current == null) 0 else current.asNOrNull()?.toLongOrNull()
            ?: error("Cannot increment '$key': its value in this block, $current, is not a whole number")
        putAttributes[key] = AttributeValue.N((number + amount).toString())
    }

    /**
     * Add an item to the list, properly handling the case of the list doesn't exist.
     */
    public fun addToList(key: String, value: AttributeValue) {
        // look for a key with the same value. If the list already exists, we need to add it to that one
        // instead of adding a new expression.
        val existingAttr = attributeNames.entries.find { it.value == key }?.key?.drop(1)
        val attr = existingAttr ?: "attr${attributeIndex++}"
        val existingList = attributeValues[":$attr"]
        var list = existingList ?: AttributeValue.L(emptyList())

        list = AttributeValue.L(list.asL() + value)
        putAttributes[key] = AttributeValue.L(putAttributes[key]?.asL().orEmpty() + value)

        attributeNames["#$attr"] = key
        attributeValues[":$attr"] = list
        attributeValues[":empty_list"] = AttributeValue.L(emptyList())

        if (existingList == null) {
            updateExpressions.add(Update("SET", "#$attr = list_append(if_not_exists(#$attr, :empty_list), :$attr)"))
        }
    }

    /**
     * Add the given string to a string set attribute, creating the attribute if it doesn't exist.
     */
    public fun addToSet(key: String, value: String) {
        addToSet(key, listOf(value))
    }

    /**
     * Add the given strings to a string set attribute, creating the attribute if it doesn't exist.
     */
    public fun addToSet(key: String, values: Collection<String>) {
        if (values.isEmpty()) return

        // DynamoDB rejects an update expression that operates on the same path twice, so repeated
        // additions to an attribute are merged into the single ADD expression for that attribute.
        val attr = setAdditions.getOrPut(key) {
            "attr${attributeIndex++}".also {
                attributeNames["#$it"] = key
                updateExpressions.add(Update("ADD", "#$it :$it"))
            }
        }

        // The ADD operator only accepts a number or a set as its operand, so the values must be
        // encoded as a string set rather than as scalar strings.
        putAttributes[key] = (putAttributes[key]?.asSs().orEmpty() + values).toSet().attributeValue()

        val existing = attributeValues[":$attr"]?.asSs().orEmpty()
        attributeValues[":$attr"] = (existing + values).toSet().attributeValue()
    }

    /**
     * Remove an item from a list
     */
    public fun removeFromList(key: String, index: Int) {
        val attr = "attr${attributeIndex++}"
        attributeNames["#$attr"] = key
        updateExpressions.add(Update("REMOVE", """#$attr[$index]"""))
    }

    /**
     * Update an item in a list at the specified index. Optionally update a nested property within the list item.
     *
     * @param key The list attribute name
     * @param index The index of the item in the list
     * @param nestedKey Optional nested property path within the list item (e.g., "value", "status.active", "tags[0]")
     * @param value The new value to set, or null to remove
     */
    public fun updateListItem(key: String, index: Int, nestedKey: String? = null, value: AttributeValue?) {
        val fullKey = if (nestedKey != null) {
            "$key[$index].$nestedKey"
        } else {
            "$key[$index]"
        }
        set(fullKey, value)
    }

    /**
     * Attach a condition to this update.
     *
     * Conditions accumulate: each call is joined to the ones before it with `AND`, so
     * `mustExist()` followed by `condition("#s = :v", ...)` sends
     * `(attribute_exists(#pk)) AND (#s = :v)`. The same applies to [conditionAttributeEquals],
     * [requireAttributeExists], [requireAttributeNotExists] and [mustExist].
     *
     * On a put that may not overwrite, the conditions are also joined to the check that no item
     * exists. If either fails, the put throws [DuplicateDynamoItemException]. A put with [replace]
     * set and [doNotOverwrite] unset, an update or a delete throws [ConditionalCheckFailedException].
     * In a transaction, the commit fails instead.
     *
     * [returnValuesOnFail] applies to the whole combined condition. A call that leaves it at
     * [ReturnValuesOnConditionCheckFailure.None] keeps a value set by an earlier call.
     */
    public fun condition(
        expression: String, attributeNames: Map<String, String> = emptyMap(),
        attributeValues: Map<String, AttributeValue> = emptyMap(),
        returnValuesOnFail: ReturnValuesOnConditionCheckFailure = ReturnValuesOnConditionCheckFailure.None
    ) {
        // Replacing the expression while merging names and values dropped the earlier condition and
        // left its placeholders unused, which DynamoDB rejects (issue #32).
        conditionExpression = conditionExpression?.let { "${it.grouped()} AND ${expression.grouped()}" } ?: expression
        this.attributeNames.putAll(attributeNames)
        this.attributeValues.putAll(attributeValues)
        if (returnValuesOnFail != ReturnValuesOnConditionCheckFailure.None) {
            this.conditionalCheckFailReturn = returnValuesOnFail
        }
    }

    /**
     * Add a condition that checks that an attribute has the given value.
     */
    public fun conditionAttributeEquals(name: String, value: AttributeValue) {
        val attr = "attr${attributeIndex++}"
        condition(
            "#$attr = :$attr",
            mapOf("#$attr" to name),
            mapOf(":$attr" to value)
        )
    }

    /**
     * Require that an attribute exists as a condition of the update.
     */
    public fun requireAttributeExists(name: String) {
        val attr = "attr${attributeIndex++}"
        condition(
            "attribute_exists(#$attr)",
            mapOf("#$attr" to name)
        )
    }

    /**
     * Require that an attribute exists as a condition of the update.
     */
    public fun requireAttributeNotExists(name: String) {
        val attr = "attr${attributeIndex++}"
        condition(
            "attribute_not_exists(#$attr)",
            mapOf("#$attr" to name)
        )
    }

    /**
     * Set the values for the global secondary index on this item. As a convention, GSI attributes start with
     * _gsi, followed by the index, and pk or sk. For example _gsi1pk, _gsi2pk. Values in GSI keys
     * should not generally be used for other purposes.
     */
    public fun setGSI(index: Int, pk: String, sk: String) {
        set("_gsi${index}pk", pk)
        set("_gsi${index}sk", sk)
    }

    public fun delete(key: String) {
        putAttributes.remove(key)
        val newKey = key.split(".").joinToString(".") { keyElement ->
            val (baseName, suffix) = parseKeyComponent(keyElement)
            "#attr${attributeIndex++}".also {
                attributeNames[it] = baseName
            } + suffix
        }
        updateExpressions.add(Update("REMOVE", "$newKey"))
    }

    /**
     * A condition with only the names and values it uses. [set] and the other mutators allocate
     * placeholders for the update expression, and DynamoDB rejects a put or delete that carries a
     * placeholder its expressions do not use.
     */
    internal class ConditionParts(
        val expression: String,
        val names: Map<String, String>?,
        val values: Map<String, AttributeValue>?,
    )

    /**
     * The condition for writing this item as a delete, or null if there is none.
     */
    internal fun deleteCondition(): ConditionParts? =
        conditionExpression?.let { conditionParts(it, attributeNames) }

    /**
     * The condition for writing this item as a put, or null if there is none: the caller's own
     * conditions, joined with `AND` to the check that no item exists when [doNotOverwrite] is set.
     */
    internal fun putCondition(): ConditionParts? {
        if (!doNotOverwrite) return deleteCondition()

        // A caller's condition may already use `#pk` for another attribute. Sharing it would point
        // the overwrite check at that attribute instead of the key.
        val pk = if ((attributeNames["#pk"] ?: dynamo.pkName) == dynamo.pkName) "#pk" else "#awsktPk"
        val guard = "attribute_not_exists($pk)"
        return conditionParts(
            conditionExpression?.let { "($guard) AND ${it.grouped()}" } ?: guard,
            attributeNames + (pk to dynamo.pkName),
        )
    }

    private fun conditionParts(expression: String, names: Map<String, String>): ConditionParts {
        val used = PLACEHOLDER.findAll(expression).map { it.value }.toSet()
        return ConditionParts(
            expression,
            names.filterKeys { it in used }.orNullIfEmpty(),
            attributeValues.filterKeys { it in used }.orNullIfEmpty(),
        )
    }

    /**
     * Build the update expression from the collection of Update instances.
     */
    internal fun buildUpdateExpression(): String {
        val byType = updateExpressions.groupBy { it.type }

        return byType.entries.joinToString(" ") {
            "${it.key} ${it.value.joinToString(", ") { it.expression }}"
        }
    }

    /**
     * Adds a condition to ensure that the item already exists.
     */
    public fun mustExist() {
        this.condition("attribute_exists(#pk)", mapOf("#pk" to dynamo.pkName))
    }

    public suspend fun save(): Item {
        return if (replace || doNotOverwrite) {
            putItem()
        } else {
            updateItem()
        }
    }

    /**
     * Set the ttl of the item using the attribute provided in the main DynamoKt class.
     */
    public fun setTTL(instant: Instant) {
        dynamo.dynamoKt.ttlAttribute?.let {
            setLong(it, instant.epochSeconds)
        }
    }

    /**
     * Clear the ttl.
     */
    public fun clearTTL() {
        dynamo.dynamoKt.ttlAttribute?.let {
            delete(it)
        }
    }

    /**
     * Set the TTL to the current time plus the provided offset.
     */
    public fun setTTL(duration: kotlin.time.Duration) {
        setTTL(Clock.System.now().plus(duration))
    }

    /**
     * The whole item that a put sends: the attributes from this block, and the key.
     */
    internal fun putItemAttributes(): Map<String, AttributeValue> = putAttributes + buildMap {
        put(dynamo.pkName, attributes[dynamo.pkName])
        if (dynamo.skName != null) {
            put(dynamo.skName, attributes[dynamo.skName])
        }
    }.filterNullValues()

    private suspend fun putItem(): Item {
        val attributes = putItemAttributes()

        val condition = putCondition()
        val result = try {
            dynamo.dynamo.putItem(
                PutItemRequest(
                    tableName = dynamo.table,
                    item = attributes,
                    // ALL_NEW is the default, so only send it when it differs.
                    returnValues = this.returnValues.takeIf { it != ReturnValue.AllNew },
                    conditionExpression = condition?.expression,
                    expressionAttributeNames = condition?.names,
                    expressionAttributeValues = condition?.values,
                    returnValuesOnConditionCheckFailure =
                        conditionalCheckFailReturn.takeIf { condition != null },
                ),
            )
        } catch (cce: ConditionalCheckFailedException) {
            // Without the overwrite check, only the caller's own condition can have failed, and an
            // existing item is not a duplicate.
            if (!doNotOverwrite) throw cce
            throw DuplicateDynamoItemException(
                attributes[dynamo.pkName]?.asSOrNull().orEmpty(),
                // asSOrNull, not asS: a numeric sort key made this throw ClassCastException from
                // inside the error path, replacing a useful duplicate-item error with a cast failure.
                dynamo.skName?.let { attributes[it]?.asSOrNull() },
                // The losing item was already being requested via ReturnValuesOnConditionCheckFailure
                // and then dropped on the floor. It is the only copy of the state that won the race.
                cce.item?.let { Item(dynamo, it) },
            )
        }

        return if (returnValues == ReturnValue.AllNew) {
            Item(dynamo, attributes)
        } else {
            Item(dynamo, result.attributes.orEmpty())
        }
    }

    private suspend fun updateItem(): Item {
        if (updates.isEmpty() && updateExpressions.isEmpty()) {
            // if there are no updates, just get a new copy of the item. This isn't super
            // efficient, but maintains the ability to use the result of this call.
            return try {
                dynamo.get(attributes[dynamo.pkName]!!.asS(), dynamo.skName?.let {attributes[it]?.asS()})
            } catch (e: NotFoundException) {
                this
            }
        }
        return Item(
            dynamo,
            dynamo.dynamo.updateItem(
                UpdateItemRequest(
                    tableName = dynamo.table,
                    key = buildMap {
                        put(dynamo.pkName, attributes[dynamo.pkName]!!)
                        if (dynamo.skName != null) put(dynamo.skName, attributes[dynamo.skName]!!)
                    },
                    updateExpression = buildUpdateExpression(),
                    returnValues = this.returnValues,
                    conditionExpression = conditionExpression,
                    returnValuesOnConditionCheckFailure =
                        conditionalCheckFailReturn.takeIf { conditionExpression != null },
                    expressionAttributeNames = attributeNames.orNullIfEmpty(),
                    expressionAttributeValues = attributeValues.orNullIfEmpty(),
                ),
            ).attributes!!,
        )
    }
}

/**
 * This expression in parentheses, unless one pair already encloses all of it: DynamoDB rejects
 * redundant parentheses.
 */
private fun String.grouped(): String {
    val expression = trim()
    if (expression.startsWith("(")) {
        var depth = 0
        val close = expression.indexOfFirst {
            if (it == '(') depth++ else if (it == ')') depth--
            depth == 0
        }
        if (close == expression.lastIndex) return expression
    }
    return "($expression)"
}

private val PLACEHOLDER = Regex("[#:][A-Za-z0-9_]+")

internal fun <K, V : Any> Map<K, V?>.filterNullValues(): Map<K, V> =
    mapNotNull { it.value?.let { value -> it.key to value } }
        .toMap()
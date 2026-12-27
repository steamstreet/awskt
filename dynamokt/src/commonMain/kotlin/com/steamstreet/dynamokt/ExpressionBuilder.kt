@file:OptIn(ExperimentalTime::class)

package com.steamstreet.dynamokt

import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * DynamoDB attribute types for type checking.
 */
public enum class AttributeType(public val dynamoType: String) {
    STRING("S"),
    NUMBER("N"),
    BINARY("B"),
    STRING_SET("SS"),
    NUMBER_SET("NS"),
    BINARY_SET("BS"),
    MAP("M"),
    LIST("L"),
    NULL("NULL"),
    BOOLEAN("BOOL")
}

/**
 * Shared state for ExpressionBuilder instances to ensure unique naming and value mapping.
 */
internal class ExpressionBuilderState {
    var index: Int = 1
    val nameMap = mutableMapOf<String, String>()
    val nameReverseMap = mutableMapOf<String, String>()
    val valueMap = mutableMapOf<String, AttributeValue>()
}

/**
 * Builds filter expressions.
 */
public class ExpressionBuilder internal constructor(private val state: ExpressionBuilderState = ExpressionBuilderState()) {
    internal val expressions = arrayListOf<String>()

    // Expose state for compatibility with existing code
    internal val nameMap: MutableMap<String, String> get() = state.nameMap
    internal val valueMap: MutableMap<String, AttributeValue> get() = state.valueMap

    // Public constructor
    public constructor() : this(ExpressionBuilderState())

    public fun addExpression(
        exp: String,
        names: Map<String, String> = emptyMap(),
        values: Map<String, AttributeValue> = emptyMap()
    ) {
        expressions += exp
        nameMap.putAll(names)
        valueMap.putAll(values)
    }

    public fun attributeExists(name: String) {
        addExpression("attribute_exists(${getAttrName(name)})")
    }

    public fun attributeNotExists(name: String) {
        addExpression("attribute_not_exists(${getAttrName(name)})")
    }

    private fun getAttrName(attrName: String): String {
        val names = attrName.split(".")
        return names.map { name ->
            val existing = state.nameReverseMap[name]
            if (existing != null) return existing

            val key = "#n${state.index++}"
            state.nameMap[key] = name
            state.nameReverseMap[name] = key
            key
        }.joinToString(".")
    }

    private fun valueKey(value: String): String {
        val key = ":v${state.index++}"
        val attributeValue = value.attributeValue()
        state.valueMap[key] = attributeValue
        return key
    }

    private fun valueKey(value: Number): String {
        val key = ":v${state.index++}"
        val attributeValue = value.attributeValue()
        state.valueMap[key] = attributeValue
        return key
    }

    public fun valueIn(attribute: String, values: List<String>) {
        expressions += "${getAttrName(attribute)} IN (${values.map { valueKey(it) }.joinToString(",")})"
    }

    public fun valueInNumbers(attribute: String, values: List<Number>) {
        expressions += "${getAttrName(attribute)} IN (${values.map { valueKey(it) }.joinToString(",")})"
    }

    public fun greaterThan(attribute: String, value: String) {
        expressions += "${getAttrName(attribute)} > ${valueKey(value)}"
    }

    public fun greaterThan(attribute: String, value: Instant) {
        greaterThan(attribute, value.toString())
    }

    public fun lessThan(attribute: String, value: String) {
        expressions += "${getAttrName(attribute)} < ${valueKey(value)}"
    }

    public fun lessThan(attribute: String, value: Instant) {
        lessThan(attribute, value.toString())
    }

    public fun greaterThan(attribute: String, value: Number) {
        expressions += "${getAttrName(attribute)} > ${valueKey(value)}"
    }

    public fun lessThan(attribute: String, value: Number) {
        expressions += "${getAttrName(attribute)} < ${valueKey(value)}"
    }

    public fun greaterThanOrEqualTo(attribute: String, value: Number) {
        expressions += "${getAttrName(attribute)} >= ${valueKey(value)}"
    }

    public fun lessThanOrEqualTo(attribute: String, value: Number) {
        expressions += "${getAttrName(attribute)} <= ${valueKey(value)}"
    }

    public fun startsWith(attribute: String, prefix: String) {
        expressions += "begins_with(${getAttrName(attribute)}, ${valueKey(prefix)})"
    }

    public fun equalTo(attribute: String, value: String) {
        expressions += "${getAttrName(attribute)} = ${valueKey(value)}"
    }

    public fun equalTo(attribute: String, value: Number) {
        expressions += "${getAttrName(attribute)} = ${valueKey(value)}"
    }

    public fun notEqualTo(attribute: String, value: String) {
        expressions += "${getAttrName(attribute)} <> ${valueKey(value)}"
    }

    public fun notEqualTo(attribute: String, value: Number) {
        expressions += "${getAttrName(attribute)} <> ${valueKey(value)}"
    }

    public fun between(attribute: String, low: Number, high: Number) {
        expressions += "${getAttrName(attribute)} BETWEEN ${valueKey(low)} AND ${valueKey(high)}"
    }

    public fun between(attribute: String, low: String, high: String) {
        expressions += "${getAttrName(attribute)} BETWEEN ${valueKey(low)} AND ${valueKey(high)}"
    }

    public fun contains(attribute: String, value: String) {
        expressions += "contains(${getAttrName(attribute)}, ${valueKey(value)})"
    }

    public fun contains(attribute: String, value: Number) {
        expressions += "contains(${getAttrName(attribute)}, ${valueKey(value)})"
    }

    public fun size(attribute: String): SizeAttribute = SizeAttribute(attribute)

    public fun attributeType(attribute: String, type: AttributeType) {
        expressions += "attribute_type(${getAttrName(attribute)}, ${valueKey(type.dynamoType)})"
    }

    public fun isNull(attribute: String) {
        expressions += "attribute_type(${getAttrName(attribute)}, ${valueKey("NULL")})"
    }

    public fun isNotNull(attribute: String) {
        expressions += "attribute_type(${getAttrName(attribute)}) <> ${valueKey("NULL")}"
    }

    public fun isEmpty(attribute: String) {
        expressions += "size(${getAttrName(attribute)}) = ${valueKey(0)}"
    }

    public fun isNotEmpty(attribute: String) {
        expressions += "size(${getAttrName(attribute)}) > ${valueKey(0)}"
    }

    /**
     * Makes everything added so far, or everything in [block], enough to match. Conditions within
     * [block] are joined with `AND`, as they are outside it, and so are conditions added after it:
     *
     * ```
     * equalTo("status", "active")
     * or { equalTo("status", "pending") }
     * attributeExists("owner")
     * ```
     * is `(status = active OR status = pending) AND attribute_exists(owner)`.
     *
     * Put each alternative in its own `or`. A first `or` holds the first alternative, so it takes
     * one condition: with several, it would mean `AND` where `OR` was probably meant, and it throws.
     */
    public fun or(block: ExpressionBuilder.() -> Unit) {
        val orBuilder = ExpressionBuilder(state)
        orBuilder.block()
        val alternative = orBuilder.grouped() ?: return

        val before = grouped()
        if (before == null) {
            require(orBuilder.expressions.size == 1) {
                "or { } needs a condition before it. For alternatives, put the first one before " +
                    "or { }, and each of the others in its own or { }."
            }
            expressions += alternative
        } else {
            expressions.clear()
            expressions += "($before OR $alternative)"
        }
    }

    /**
     * [expression], in parentheses if it joins several conditions. One condition is left bare,
     * because DynamoDB rejects redundant parentheses.
     */
    private fun grouped(): String? =
        if (expressions.size > 1) "(${expression()})" else expression()

    public fun expression(): String? {
        return if (expressions.isEmpty()) {
            null
        } else {
            expressions.joinToString(" AND ")
        }
    }

    public inner class SizeAttribute(private val attribute: String) {
        public fun greaterThan(value: Number) {
            expressions += "size(${getAttrName(attribute)}) > ${valueKey(value)}"
        }

        public fun lessThan(value: Number) {
            expressions += "size(${getAttrName(attribute)}) < ${valueKey(value)}"
        }

        public fun greaterThanOrEqualTo(value: Number) {
            expressions += "size(${getAttrName(attribute)}) >= ${valueKey(value)}"
        }

        public fun lessThanOrEqualTo(value: Number) {
            expressions += "size(${getAttrName(attribute)}) <= ${valueKey(value)}"
        }

        public fun equalTo(value: Number) {
            expressions += "size(${getAttrName(attribute)}) = ${valueKey(value)}"
        }
    }

    public inner class FilterAttribute(public val name: String) {
        public infix fun isOneOf(values: List<String>) {
            valueIn(name, values)
        }

        public fun isOneOfNumbers(values: List<Number>) {
            valueInNumbers(name, values)
        }

        public fun exists() {
            attributeExists(name)
        }

        public fun equalTo(value: String) {
            equalTo(name, value)
        }

        public fun equalTo(value: Number) {
            equalTo(name, value)
        }

        public fun greaterThan(value: Number) {
            greaterThan(name, value)
        }

        public fun lessThan(value: Number) {
            lessThan(name, value)
        }

        public fun greaterThanOrEqualTo(value: Number) {
            greaterThanOrEqualTo(name, value)
        }

        public fun lessThanOrEqualTo(value: Number) {
            lessThanOrEqualTo(name, value)
        }

        public fun notEqualTo(value: String) {
            notEqualTo(name, value)
        }

        public fun notEqualTo(value: Number) {
            notEqualTo(name, value)
        }

        public fun between(low: Number, high: Number) {
            between(name, low, high)
        }

        public fun between(low: String, high: String) {
            between(name, low, high)
        }

        public fun contains(value: String) {
            contains(name, value)
        }

        public fun contains(value: Number) {
            contains(name, value)
        }

        public fun size(): SizeAttribute = SizeAttribute(name)

        public fun hasType(type: AttributeType) {
            attributeType(name, type)
        }

        public fun isNull() {
            isNull(name)
        }

        public fun isNotNull() {
            isNotNull(name)
        }

        public fun isEmpty() {
            isEmpty(name)
        }

        public fun isNotEmpty() {
            isNotEmpty(name)
        }
    }

    public fun attribute(attribute: String): FilterAttribute = FilterAttribute(attribute)
}

/**
 * A built filter: the expression plus the name and value maps it refers to.
 *
 * The three travel together — an expression referencing `#a` or `:v` is meaningless without the
 * corresponding map — so returning them as one value removes the class of bug where a caller copies
 * the expression and forgets a map.
 */
public data class FilterExpression(
    public val expression: String,
    public val names: Map<String, String>,
    public val values: Map<String, AttributeValue>,
)

/**
 * Builds the filter, or null when nothing was specified.
 *
 * Replaces `fun ExpressionBuilder.apply(scan: ScanRequest.Builder)`, which existed only because the
 * AWS SDK exposed a mutable request builder to push into. It had **zero callers anywhere in this
 * repo**, and its `nameMap`/`valueMap` arguments were already `internal`, so the only thing an
 * outside caller could ever do with it was hand it an SDK type this library no longer has in its
 * API. Returning a value the caller applies is both the honest replacement and a smaller one.
 */
public fun ExpressionBuilder.build(): FilterExpression? =
    expression()?.let { FilterExpression(it, nameMap.toMap(), valueMap.toMap()) }

/**
 * Build a filter from a query.
 */
public fun Query.buildFilter(builder: ExpressionBuilder.() -> Unit) {
    val expressionBuilder = ExpressionBuilder()

    expressionBuilder.builder()

    val fullFilter = expressionBuilder.expression()
    if (fullFilter != null) {
        filter(fullFilter, expressionBuilder.nameMap, expressionBuilder.valueMap)
    }
}
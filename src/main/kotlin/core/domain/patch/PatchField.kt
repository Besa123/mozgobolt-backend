/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.patch

/**
 * Three-state wrapper for partial (`PATCH`) update fields:
 * - [Omitted]: absent from the payload; preserve the current stored value.
 * - [Null]: explicitly set to `null`; clear a nullable value or fail validation on non-nullable fields.
 * - [Value]: explicitly provided with a non-null [value].
 */
sealed interface PatchField<out T : Any> {
    /** Indicates the field was omitted from the patch payload. */
    data object Omitted : PatchField<Nothing>

    /** Indicates the field was explicitly set to `null` in the patch payload. */
    data object Null : PatchField<Nothing>

    /**
     * Indicates the field was provided with a concrete [value].
     *
     * @param T The concrete field value type.
     * @property value The supplied non-null field value.
     */
    data class Value<out T : Any>(
        val value: T,
    ) : PatchField<T>
}

/** Applies this patch field to a nullable [current] value. */
fun <T : Any> PatchField<T>.applyTo(current: T?): T? =
    when (this) {
        PatchField.Omitted -> current
        PatchField.Null -> null
        is PatchField.Value -> value
    }

/**
 * Applies this patch field to a non-nullable [current] value.
 *
 * Callers must validate and reject [PatchField.Null] before applying; hitting [PatchField.Null] here
 * throws [IllegalArgumentException].
 */
fun <T : Any> PatchField<T>.applyNonNullTo(current: T): T =
    when (this) {
        PatchField.Omitted -> current
        PatchField.Null -> throw IllegalArgumentException("PatchField.Null cannot be applied to a non-null field")
        is PatchField.Value -> value
    }

/** Transforms the inner value when [PatchField.Value], preserving [PatchField.Omitted] and [PatchField.Null]. */
inline fun <T : Any, R : Any> PatchField<T>.map(transform: (T) -> R): PatchField<R> =
    when (this) {
        PatchField.Omitted -> PatchField.Omitted
        PatchField.Null -> PatchField.Null
        is PatchField.Value -> PatchField.Value(transform(value))
    }

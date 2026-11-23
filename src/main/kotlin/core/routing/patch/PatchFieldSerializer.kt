/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.routing.patch

import com.mozgobolt.core.domain.patch.PatchField
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * `kotlinx.serialization` [KSerializer] for three-state [PatchField] properties.
 *
 * Pair with a property default of `= PatchField.Omitted` so omitted JSON keys decode to [PatchField.Omitted]
 * and are skipped on serialization when `encodeDefaults = false`, explicit `null` decodes to [PatchField.Null],
 * and present values decode to [PatchField.Value].
 */
class PatchFieldSerializer<T : Any>(
    private val valueSerializer: KSerializer<T>,
) : KSerializer<PatchField<T>> {
    override val descriptor: SerialDescriptor = valueSerializer.descriptor.nullable

    @OptIn(ExperimentalSerializationApi::class)
    override fun deserialize(decoder: Decoder): PatchField<T> =
        if (!decoder.decodeNotNullMark()) {
            decoder.decodeNull()
            PatchField.Null
        } else {
            PatchField.Value(decoder.decodeSerializableValue(valueSerializer))
        }

    @OptIn(ExperimentalSerializationApi::class)
    override fun serialize(
        encoder: Encoder,
        value: PatchField<T>,
    ) {
        when (value) {
            PatchField.Omitted -> {
                throw SerializationException(
                    "PatchField.Omitted cannot be serialized; " +
                        "configure encodeDefaults = false so omitted fields are skipped",
                )
            }

            PatchField.Null -> {
                encoder.encodeNull()
            }

            is PatchField.Value -> {
                encoder.encodeSerializableValue(valueSerializer, value.value)
            }
        }
    }
}

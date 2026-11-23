/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.routing.patch

import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.patch.applyNonNullTo
import com.mozgobolt.core.domain.patch.applyTo
import com.mozgobolt.core.domain.patch.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Serializable
private data class SamplePatchDto(
    @Serializable(with = PatchFieldSerializer::class)
    val label: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val active: PatchField<Boolean> = PatchField.Omitted,
)

class PatchFieldSerializerTest {
    private val appJson =
        Json {
            prettyPrint = true
            ignoreUnknownKeys = true
        }

    @Test
    fun `omitted null and value JSON fields decode into distinct PatchField states`() {
        val omitted = appJson.decodeFromString<SamplePatchDto>("""{}""")
        assertEquals(PatchField.Omitted, omitted.label)
        assertEquals(PatchField.Omitted, omitted.active)

        val nulls = appJson.decodeFromString<SamplePatchDto>("""{"label":null,"active":null}""")
        assertEquals(PatchField.Null, nulls.label)
        assertEquals(PatchField.Null, nulls.active)

        val values = appJson.decodeFromString<SamplePatchDto>("""{"label":"Truck","active":true}""")
        assertEquals(PatchField.Value("Truck"), values.label)
        assertEquals(PatchField.Value(true), values.active)

        val mixed = appJson.decodeFromString<SamplePatchDto>("""{"label":null}""")
        assertEquals(PatchField.Null, mixed.label)
        assertEquals(PatchField.Omitted, mixed.active)
    }

    @Test
    fun `serialize skips omitted defaults and emits null or value when present`() {
        val compactJson = Json
        val omittedEncoded = compactJson.encodeToString(SamplePatchDto())
        assertEquals("""{}""", omittedEncoded)

        val nullAndValueEncoded =
            compactJson.encodeToString(
                SamplePatchDto(
                    label = PatchField.Null,
                    active = PatchField.Value(false),
                ),
            )
        assertEquals("""{"label":null,"active":false}""", nullAndValueEncoded)

        val explicitDefaultsJson = Json { encodeDefaults = true }
        assertFailsWith<SerializationException> {
            explicitDefaultsJson.encodeToString(SamplePatchDto())
        }
    }

    @Test
    fun `PatchField helper extensions apply and transform all three states`() {
        assertEquals("existing", PatchField.Omitted.applyTo("existing"))
        assertEquals(null, PatchField.Null.applyTo("existing"))
        assertEquals("next", PatchField.Value("next").applyTo("existing"))

        assertEquals(true, PatchField.Omitted.applyNonNullTo(true))
        assertEquals(false, PatchField.Value(false).applyNonNullTo(true))
        assertFailsWith<IllegalArgumentException> {
            PatchField.Null.applyNonNullTo(true)
        }

        assertEquals(PatchField.Omitted, (PatchField.Omitted as PatchField<String>).map(String::trim))
        assertEquals(PatchField.Null, (PatchField.Null as PatchField<String>).map(String::trim))
        assertEquals(PatchField.Value("abc"), PatchField.Value("  abc  ").map(String::trim))
    }
}

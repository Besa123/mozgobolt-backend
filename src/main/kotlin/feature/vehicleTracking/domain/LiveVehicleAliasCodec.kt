/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Rotation interval in seconds for ephemeral live-map vehicle aliases. */
const val LIVE_VEHICLE_ALIAS_WINDOW_SECONDS = 900L
private const val ALIAS_BYTE_LENGTH = 8
private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"
private const val ALIAS_DOMAIN = "mozgobolt:live-vehicle-alias:v1"
private const val SUBKEY_DOMAIN = "mozgobolt:live-vehicle-alias-subkey:v1"

/**
 * Derives ephemeral, rotating, unlinkable 16-hex-char vehicle aliases for the public buyer live map
 * using domain-separated HMAC-SHA256 over `(vehicleId, assignmentId, epochBucket)` where
 * `epochBucket = asOf.epochSecond / 900L` (15-minute window).
 */
class LiveVehicleAliasCodec(
    secret: String,
) {
    private val keySpec: SecretKeySpec

    init {
        require(secret.isNotBlank()) { "Live vehicle alias secret must not be blank" }
        keySpec = SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), HMAC_SHA256_ALGORITHM)
    }

    private val macThreadLocal =
        ThreadLocal.withInitial {
            Mac.getInstance(HMAC_SHA256_ALGORITHM).apply { init(keySpec) }
        }

    /** Derives a rotating 16-hex-char alias for ([vehicleId], [assignmentId]) at [asOf]. */
    fun encode(
        vehicleId: Long,
        assignmentId: Long?,
        asOf: Instant,
    ): String {
        val epochBucket = Math.floorDiv(asOf.epochSecond, LIVE_VEHICLE_ALIAS_WINDOW_SECONDS)
        val assignmentPart = assignmentId?.toString() ?: "none"
        val payload = "$ALIAS_DOMAIN\u0000$vehicleId\u0000$assignmentPart\u0000$epochBucket"
        val digest = macThreadLocal.get().doFinal(payload.toByteArray(StandardCharsets.UTF_8))
        return HexFormat.of().formatHex(digest, 0, ALIAS_BYTE_LENGTH)
    }

    /** Factory helpers for [LiveVehicleAliasCodec]. */
    companion object {
        /** Derives a dedicated domain-separated subkey when no explicit alias secret is set. */
        fun fromParentKey(parentSecret: String): LiveVehicleAliasCodec {
            require(parentSecret.isNotBlank()) { "Parent secret must not be blank" }
            val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
            mac.init(SecretKeySpec(parentSecret.toByteArray(StandardCharsets.UTF_8), HMAC_SHA256_ALGORITHM))
            val subkey = HexFormat.of().formatHex(mac.doFinal(SUBKEY_DOMAIN.toByteArray(StandardCharsets.UTF_8)))
            return LiveVehicleAliasCodec(subkey)
        }

        /** Ephemeral per-instance fallback for isolated route/unit tests that omit DI wiring. */
        fun ephemeralFallback(): LiveVehicleAliasCodec = LiveVehicleAliasCodec(UUID.randomUUID().toString())
    }
}

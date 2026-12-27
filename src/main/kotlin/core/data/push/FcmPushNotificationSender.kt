/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.push

import com.google.firebase.messaging.AndroidConfig
import com.google.firebase.messaging.ApnsConfig
import com.google.firebase.messaging.Aps
import com.google.firebase.messaging.FirebaseMessagingException
import com.google.firebase.messaging.Message
import com.google.firebase.messaging.MessagingErrorCode
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_TYPE
import com.mozgobolt.core.domain.push.PushEventType
import com.mozgobolt.core.domain.push.PushNotificationSender
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.io.IOException

// UNREGISTERED and INVALID_ARGUMENT both prove the FID cannot accept pushes and should be
// pruned immediately. SENDER_ID_MISMATCH can indicate a server/project credential mismatch.
private val INVALID_TARGET_CODES = setOf(MessagingErrorCode.UNREGISTERED, MessagingErrorCode.INVALID_ARGUMENT)
private val TRANSIENT_CODES =
    setOf(MessagingErrorCode.UNAVAILABLE, MessagingErrorCode.INTERNAL, MessagingErrorCode.QUOTA_EXCEEDED)

// Pings and proximity alerts are time-sensitive, user-facing events. Sync wake-ups are explicitly
// normal priority and collapsible: Android recommends normal priority for background data sync.
private val HIGH_PRIORITY_ANDROID_CONFIG = AndroidConfig.builder().setPriority(AndroidConfig.Priority.HIGH).build()
private val SYNC_ANDROID_CONFIG =
    AndroidConfig
        .builder()
        .setPriority(AndroidConfig.Priority.NORMAL)
        .setCollapseKey("sync")
        .build()
private val SYNC_APNS_CONFIG =
    ApnsConfig
        .builder()
        .putHeader("apns-push-type", "background")
        .putHeader("apns-priority", "5")
        .putHeader("apns-collapse-id", "sync")
        .setAps(Aps.builder().setContentAvailable(true).build())
        .build()

/**
 * The real FCM sender, backed by the official firebase-admin SDK (see [FcmMessageSender] for why
 * the actual [com.google.firebase.messaging.FirebaseMessaging.send] call sits behind a seam) —
 * the SDK owns the OAuth2 service-account token exchange and the HTTP transport internally, so
 * this class only builds the message and classifies whatever [FirebaseMessagingException] comes
 * back into this codebase's own [PushDeliveryException] hierarchy, exactly like
 * [com.mozgobolt.core.data.email.ResendEmailService] does for its SDK.
 *
 * Targets a Firebase Installation ID (FID) via [Message.Builder.setFid], not the older FCM
 * registration-token API ([Message.Builder.setToken], deprecated in firebase-admin 9.10.0 in
 * favor of `fid`) — this project adopted the FID model from the start since it had no released
 * client yet to migrate.
 *
 * Sends a pure FCM *data* message — never a [com.google.firebase.messaging.Notification] block —
 * so the OS never renders anything on the backend's behalf; the client receives the data payload
 * in its own message handler and builds whatever it displays, per product decision (the backend
 * sends structured facts, never copy).
 *
 * Honesty check, unchanged from the hand-rolled version this replaced: never exercised against a
 * real Firebase project in this session — no live credentials available here.
 */
class FcmPushNotificationSender(
    private val messageSender: FcmMessageSender,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PushNotificationSender {
    override suspend fun send(
        installationId: String,
        data: Map<String, String>,
    ) {
        val builder =
            Message
                .builder()
                .setFid(installationId)
                .putAllData(data)
                .setAndroidConfig(androidConfigFor(data))
        if (data[PUSH_DATA_KEY_TYPE] == PushEventType.SYNC_CHANGED.name) {
            builder.setApnsConfig(SYNC_APNS_CONFIG)
        }
        val message = builder.build()

        try {
            runInterruptible(ioDispatcher) { messageSender.send(message) }
        } catch (failure: FirebaseMessagingException) {
            throw failure.toPushDeliveryException()
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            throw TransientPushDeliveryException("Network failure sending FCM push", failure)
        }
    }
}

internal fun androidPriorityFor(data: Map<String, String>): AndroidConfig.Priority =
    if (data[PUSH_DATA_KEY_TYPE] == PushEventType.SYNC_CHANGED.name) {
        AndroidConfig.Priority.NORMAL
    } else {
        AndroidConfig.Priority.HIGH
    }

internal fun androidConfigFor(data: Map<String, String>): AndroidConfig =
    if (androidPriorityFor(data) == AndroidConfig.Priority.NORMAL) SYNC_ANDROID_CONFIG else HIGH_PRIORITY_ANDROID_CONFIG

private fun FirebaseMessagingException.toPushDeliveryException(): PushDeliveryException =
    messagingErrorCode.toPushDeliveryException(message ?: toString(), this)

internal fun MessagingErrorCode?.toPushDeliveryException(
    message: String,
    cause: Throwable? = null,
): PushDeliveryException =
    when {
        this in INVALID_TARGET_CODES -> {
            InvalidPushTargetException(
                "FCM reported installation as $this: $message",
                cause,
            )
        }

        this in TRANSIENT_CODES -> {
            TransientPushDeliveryException(
                "FCM send failed transiently ($this): $message",
                cause,
            )
        }

        else -> {
            PermanentPushDeliveryException("FCM send failed permanently ($this): $message", cause)
        }
    }

package com.alignapps.flutter

import android.net.Uri
import android.util.Log

enum class AlignappsLogLevel(val priority: Int) {
    NONE(0),
    ERROR(1),
    WARN(2),
    INFO(3),
    DEBUG(4),
}

data class AlignappsConsent(
    val analytics: Boolean = true,
    val advertisingId: Boolean = false,
    val adUserData: Boolean? = null,
    val adPersonalization: Boolean? = null,
    val eea: Boolean? = null,
) {
    fun toMap(): Map<String, Any> {
        val map = mutableMapOf<String, Any>(
            "analytics" to analytics,
            "advertisingId" to advertisingId,
        )
        adUserData?.let { map["adUserData"] = it }
        adPersonalization?.let { map["adPersonalization"] = it }
        eea?.let { map["eea"] = it }
        return map
    }

    fun toAdConsentMap(): Map<String, Any> {
        val map = mutableMapOf<String, Any>(
            "ad_user_data" to (adUserData ?: (analytics && advertisingId)),
            "ad_personalization" to (adPersonalization ?: advertisingId),
        )
        eea?.let { map["eea"] = it }
        return map
    }

    companion object {
        fun fromMap(map: Map<*, *>?): AlignappsConsent {
            if (map == null) return AlignappsConsent()
            return AlignappsConsent(
                analytics = map["analytics"] as? Boolean ?: true,
                advertisingId = map["advertisingId"] as? Boolean ?: false,
                adUserData = map["adUserData"] as? Boolean,
                adPersonalization = map["adPersonalization"] as? Boolean,
                eea = map["eea"] as? Boolean,
            )
        }
    }
}

data class AlignappsConfig(
    val appKey: String,
    val serverUrl: String,
    val trackingServerUrl: String? = null,
    val sdkPathPrefix: String = DEFAULT_SDK_PATH_PREFIX,
    val logLevel: AlignappsLogLevel = AlignappsLogLevel.WARN,
    val enableInstallReferrer: Boolean = true,
    val autoTrackSessions: Boolean = true,
    val sessionTimeoutSeconds: Long = 1_800,
    val flushIntervalSeconds: Long = 15,
    val maxQueueSize: Int = 500,
    val requestTimeoutSeconds: Long = 15,
    val debug: Boolean = false,
    val initialConsent: AlignappsConsent = AlignappsConsent(),
    val installToken: String? = null,
) {
    companion object {
        const val DEFAULT_SDK_PATH_PREFIX = "/api/v1/sdk"

        fun fromArgs(args: Map<*, *>): AlignappsConfig {
            val appKey = (args["appKey"] as? String)?.trim().orEmpty()
            require(appKey.isNotEmpty()) { "appKey must not be blank" }

            val rawServerUrl = (args["serverUrl"] as? String)?.trim().orEmpty().trimEnd('/')
            val serverUri = runCatching { Uri.parse(rawServerUrl) }.getOrNull()
            require(rawServerUrl.isNotEmpty() && serverUri?.scheme != null && !serverUri.host.isNullOrBlank()) {
                "serverUrl must be a valid URL"
            }

            val rawTrackingUrl = (args["trackingServerUrl"] as? String)?.trim()?.trimEnd('/')
            val trackingUri = rawTrackingUrl?.let { runCatching { Uri.parse(it) }.getOrNull() }
            val trackingServerUrl = if (
                !rawTrackingUrl.isNullOrEmpty() &&
                trackingUri?.scheme != null &&
                !trackingUri.host.isNullOrBlank()
            ) {
                rawTrackingUrl
            } else {
                null
            }

            val rawPrefix = (args["sdkPathPrefix"] as? String)?.trim()?.trim('/').orEmpty()
            val sdkPathPrefix = if (rawPrefix.isNotEmpty()) "/$rawPrefix" else DEFAULT_SDK_PATH_PREFIX

            val logLevel = runCatching {
                AlignappsLogLevel.valueOf(
                    (args["logLevel"] as? String)?.uppercase() ?: AlignappsLogLevel.WARN.name,
                )
            }.getOrDefault(AlignappsLogLevel.WARN)

            return AlignappsConfig(
                appKey = appKey,
                serverUrl = rawServerUrl,
                trackingServerUrl = trackingServerUrl,
                sdkPathPrefix = sdkPathPrefix,
                logLevel = logLevel,
                enableInstallReferrer = args["enableInstallReferrer"] as? Boolean ?: true,
                autoTrackSessions = args["autoTrackSessions"] as? Boolean ?: true,
                sessionTimeoutSeconds = (args["sessionTimeoutSeconds"] as? Number)?.toLong()?.coerceAtLeast(1) ?: 1_800,
                flushIntervalSeconds = (args["flushIntervalSeconds"] as? Number)?.toLong()?.coerceAtLeast(1) ?: 15,
                maxQueueSize = (args["maxQueueSize"] as? Number)?.toInt()?.coerceIn(10, 5_000) ?: 500,
                requestTimeoutSeconds = (args["requestTimeoutSeconds"] as? Number)?.toLong()?.coerceIn(3, 120) ?: 15,
                debug = args["debug"] as? Boolean ?: false,
                initialConsent = AlignappsConsent.fromMap(args["initialConsent"] as? Map<*, *>),
                installToken = (args["installToken"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

internal class AlignappsLogger(private var level: AlignappsLogLevel) {
    fun setLevel(newLevel: AlignappsLogLevel) {
        level = newLevel
    }

    fun warn(message: String) = log(AlignappsLogLevel.WARN, message)

    fun info(message: String) = log(AlignappsLogLevel.INFO, message)

    fun debug(message: String) = log(AlignappsLogLevel.DEBUG, message)

    private fun log(target: AlignappsLogLevel, message: String) {
        if (target.priority <= level.priority && level != AlignappsLogLevel.NONE) {
            Log.d("AlignApps", "[${target.name}] $message")
        }
    }
}

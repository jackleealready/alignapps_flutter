package com.alignapps.flutter

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import com.google.android.gms.ads.identifier.AdvertisingIdClient
import com.google.android.gms.appset.AppSet
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object AlignappsCore {
    const val SDK_VERSION = "0.5.2"
    private const val PREFS_NAME = "alignapps_flutter_state"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val TOKEN_REGEX = Regex("^[A-Za-z0-9._~-]+$")
    private val ATTRIBUTION_KEYS = setOf(
        "install_token",
        "click_id",
        "aa_click_id",
        "alignapps_click_id",
        "utm_source",
        "utm_medium",
        "utm_campaign",
        "utm_term",
        "utm_content",
        "fbclid",
        "ttclid",
        "gclid",
    )

    private val lock = Any()
    private val referrerFetching = AtomicBoolean(false)
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "alignapps-sdk").apply { isDaemon = true }
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeConfig: AlignappsConfig? = null

    @Volatile
    private var logger: AlignappsLogger = AlignappsLogger(AlignappsLogLevel.WARN)

    @Volatile
    private var httpClient: OkHttpClient? = null

    @Volatile
    private var flushFuture: ScheduledFuture<*>? = null

    @Volatile
    private var lifecycleRegistered = false

    @Volatile
    private var cachedAppSetId: String? = null

    @Volatile
    private var cachedAdvertisingId: String? = null

    @Volatile
    private var cachedLat: Boolean? = null

    @Volatile
    private var flushing = false

    fun initialize(context: Context, config: AlignappsConfig): String {
        val appCtx = context.applicationContext
        val shouldFetchReferrer: Boolean
        val shouldStartSession: Boolean
        val shouldFetchAdvertisingId: Boolean
        val installId: String

        synchronized(lock) {
            appContext = appCtx
            activeConfig = config
            logger = AlignappsLogger(config.logLevel)
            httpClient = OkHttpClient.Builder()
                .connectTimeout(config.requestTimeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(config.requestTimeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(config.requestTimeoutSeconds, TimeUnit.SECONDS)
                .build()

            val prefs = prefs(appCtx)
            if (!prefs.contains("has_consent")) {
                saveConsent(prefs, config.initialConsent)
            }
            if (!config.installToken.isNullOrBlank() && TOKEN_REGEX.matches(config.installToken)) {
                prefs.edit().putString("install_token", config.installToken).apply()
            }
            installId = ensureInstallId(prefs)
            if (!prefs.contains("first_launch_at")) {
                prefs.edit().putLong("first_launch_at", System.currentTimeMillis()).apply()
            }

            val firstSession = prefs.getLong("session_started_at", 0L) == 0L
            if (firstSession) {
                prefs.edit()
                    .putString("session_id", UUID.randomUUID().toString().lowercase(Locale.US))
                    .putLong("session_started_at", System.currentTimeMillis())
                    .apply()
            }

            if (prefs.getString("install_event_id", null).isNullOrBlank()) {
                val event = buildInstallEvent(appCtx, prefs)
                prefs.edit().putString("install_event_id", event.optString("event_id")).apply()
                enqueueEvent(prefs, event, config.maxQueueSize)
            }

            shouldStartSession = config.autoTrackSessions && firstSession
            if (shouldStartSession) {
                enqueueEvent(
                    prefs,
                    buildEvent(appCtx, prefs, "open", "open", emptyMap(), null, null, null),
                    config.maxQueueSize,
                )
            } else if (config.autoTrackSessions) {
                startSessionIfNeededLocked(appCtx, prefs, config)
            }

            shouldFetchReferrer = config.enableInstallReferrer && !prefs.getBoolean("referrer_fetched", false)
            shouldFetchAdvertisingId = prefs.getBoolean("has_consent", false) && readConsent(prefs).advertisingId
            registerLifecycle(appCtx)
            scheduleFlush(config.flushIntervalSeconds)
        }

        fetchAppSetIdAsync(appCtx)
        if (shouldFetchAdvertisingId) {
            fetchAdvertisingIdAsync(appCtx)
        }
        if (shouldFetchReferrer) {
            fetchInstallReferrerAsync(appCtx)
            executor.schedule({ flush() }, 1500, TimeUnit.MILLISECONDS)
        } else {
            flush()
        }
        logger.info("AlignApps initialized installId=$installId prefix=${config.sdkPathPrefix}")
        return installId
    }

    fun isInitialized(): Boolean = activeConfig != null

    fun getInstallId(): String? = appContext?.let { prefs(it).getString("install_id", null) }

    fun getConsent(): AlignappsConsent {
        val ctx = appContext ?: return AlignappsConsent()
        return readConsent(prefs(ctx))
    }

    fun setConsent(consent: AlignappsConsent) {
        val ctx = appContext ?: return
        synchronized(lock) {
            val prefs = prefs(ctx)
            saveConsent(prefs, consent)
            if (!consent.advertisingId) {
                cachedAdvertisingId = null
                cachedLat = null
            }
            updateAllQueuedEvents(prefs) { event ->
                event.put("consent", toJsonObject(consent.toAdConsentMap()))
                if (!consent.advertisingId) {
                    event.optJSONObject("device")?.apply {
                        remove("advertising_id")
                        remove("lat")
                    }
                }
            }
        }
        if (consent.advertisingId) {
            fetchAdvertisingIdAsync(ctx)
        }
        if (consent.analytics) {
            flush()
        }
    }

    fun setUserId(userId: String?) {
        val ctx = appContext ?: return
        val normalized = userId?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            val editor = prefs(ctx).edit()
            if (normalized == null) editor.remove("user_id") else editor.putString("user_id", normalized)
            editor.apply()
        }
    }

    fun setInstallToken(token: String) {
        val normalized = token.trim()
        if (normalized.isEmpty() || normalized.length > 256 || !TOKEN_REGEX.matches(normalized)) {
            logger.warn("Invalid install token")
            return
        }
        val ctx = appContext ?: return
        synchronized(lock) {
            val prefs = prefs(ctx)
            prefs.edit().putString("install_token", normalized).apply()
            val installEventId = prefs.getString("install_event_id", null)
            if (!installEventId.isNullOrBlank()) {
                updateQueuedEvent(prefs, installEventId) { event ->
                    val attribution = event.optJSONObject("attribution") ?: JSONObject()
                    attribution.put("install_token", normalized)
                    if (!attribution.has("click_id")) {
                        attribution.put("click_id", normalized)
                    }
                    event.put("attribution", attribution)
                }
            }
        }
        flush()
    }

    fun setLogLevel(level: AlignappsLogLevel) {
        logger.setLevel(level)
    }

    fun track(eventName: String, properties: Map<String, Any?>) {
        val ctx = appContext ?: return
        val config = activeConfig ?: return
        val normalizedName = eventName.trim()
        if (normalizedName.isEmpty()) return

        synchronized(lock) {
            val prefs = prefs(ctx)
            val event = buildEvent(ctx, prefs, normalizedName, normalizedName, properties, null, null, null)
            enqueueEvent(prefs, event, config.maxQueueSize)
        }
        flush()
    }

    fun trackPurchase(orderId: String, revenue: Double, currency: String, properties: Map<String, Any?>) {
        val ctx = appContext ?: return
        val config = activeConfig ?: return
        val enriched = properties.toMutableMap()
        enriched["order_id"] = orderId

        synchronized(lock) {
            val prefs = prefs(ctx)
            val event = buildEvent(ctx, prefs, "purchase", "purchase", enriched, revenue, currency, null)
            enqueueEvent(prefs, event, config.maxQueueSize)
        }
        flush()
    }

    fun handleIntent(intent: Intent?): Boolean {
        val data = intent?.data ?: return false
        return handleDeepLink(data)
    }

    fun handleDeepLink(uri: Uri?): Boolean {
        if (uri == null) return false
        val params = mutableMapOf<String, String>()
        for (name in uri.queryParameterNames) {
            if (!ATTRIBUTION_KEYS.contains(name)) continue
            val value = uri.getQueryParameter(name)?.trim()
            if (!value.isNullOrEmpty()) {
                params[name] = value
            }
        }
        if (params.isEmpty()) return false

        val ctx = appContext ?: return true
        synchronized(lock) {
            val prefs = prefs(ctx)
            params["install_token"]?.let { token ->
                if (TOKEN_REGEX.matches(token)) {
                    prefs.edit().putString("install_token", token).apply()
                }
            }
            val installEventId = prefs.getString("install_event_id", null)
            if (!installEventId.isNullOrBlank()) {
                updateQueuedEvent(prefs, installEventId) { event ->
                    val attribution = event.optJSONObject("attribution") ?: JSONObject()
                    for ((k, v) in params) {
                        attribution.put(k, v)
                    }
                    if (!attribution.has("click_id")) {
                        val fallbackClickId = params["aa_click_id"] ?: params["alignapps_click_id"]
                        if (fallbackClickId != null) {
                            attribution.put("click_id", fallbackClickId)
                        }
                    }
                    event.put("attribution", attribution)
                }
            }
        }
        flush()
        return true
    }

    fun deviceInfoSnapshot(context: Context): Map<String, Any?> {
        val consent = getConsent()
        val cachedReferrer = prefs(context).getString("install_referrer", null)
        if (cachedReferrer.isNullOrEmpty() &&
            !prefs(context).getBoolean("referrer_fetched", false) &&
            activeConfig?.enableInstallReferrer == true
        ) {
            fetchInstallReferrerAsync(context.applicationContext)
        }
        val info = mutableMapOf<String, Any?>(
            "platform" to "android",
            "install_id" to prefs(context).getString("install_id", null),
            "sdk_version" to SDK_VERSION,
            "os_version" to Build.VERSION.RELEASE,
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "locale" to Locale.getDefault().toString(),
            "timezone" to TimeZone.getDefault().id,
            "app_version" to resolveAppVersion(context),
            "app_set_id" to cachedAppSetId,
            "install_referrer" to cachedReferrer,
        )
        if (consent.advertisingId) {
            try {
                val adInfo = AdvertisingIdClient.getAdvertisingIdInfo(context)
                val rawAdId = adInfo.id?.trim()
                val allowed = !adInfo.isLimitAdTrackingEnabled &&
                    !rawAdId.isNullOrEmpty() &&
                    rawAdId != "00000000-0000-0000-0000-000000000000"
                info["advertising_id"] = if (allowed) rawAdId else null
                info["lat"] = adInfo.isLimitAdTrackingEnabled
            } catch (_: Throwable) {
                info["advertising_id"] = null
                info["lat"] = null
            }
        } else {
            info["advertising_id"] = null
            info["lat"] = null
        }
        return info
    }

    fun flush() {
        val ctx = appContext ?: return
        val config = activeConfig ?: return
        val client = httpClient ?: return
        executor.execute {
            if (flushing) return@execute
            flushing = true
            try {
                val consent: AlignappsConsent
                val installId: String
                val batch: List<JSONObject>
                synchronized(lock) {
                    val prefs = prefs(ctx)
                    consent = readConsent(prefs)
                    if (!consent.analytics) return@execute
                    installId = ensureInstallId(prefs)
                    batch = readQueue(prefs)
                }
                if (batch.isEmpty()) return@execute

                val baseUrl = activeBaseUrl(config, consent.analytics && consent.advertisingId)
                val endpoint = baseUrl + config.sdkPathPrefix + "/events"
                val eventsArray = JSONArray()
                batch.forEach { eventsArray.put(it) }

                val body = JSONObject().apply {
                    put("app_key", config.appKey)
                    put("install_id", installId)
                    put("sdk_version", SDK_VERSION)
                    put("platform", "android")
                    put("sent_at", iso8601Now())
                    put("events", eventsArray)
                }

                val request = Request.Builder()
                    .url(endpoint)
                    .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("X-App-Key", config.appKey)
                    .header("X-SDK-Version", SDK_VERSION)
                    .header("X-Platform", "android")
                    .header("X-Request-Id", UUID.randomUUID().toString())
                    .header("Accept", "application/json")
                    .header("User-Agent", "AlignApps-Android/$SDK_VERSION")
                    .build()

                client.newCall(request).execute().use { response ->
                    val code = response.code
                    val shouldDrop = code in 200..299 ||
                        code !in setOf(408, 425, 429, 500, 501, 502, 503, 504, 507, 509)
                    if (shouldDrop) {
                        val sentIds = batch.mapNotNull { it.optString("event_id").takeIf(String::isNotEmpty) }.toSet()
                        synchronized(lock) {
                            removeQueueIds(prefs(ctx), sentIds)
                        }
                    } else {
                        logger.warn("Flush deferred HTTP $code")
                    }
                }
            } catch (error: Throwable) {
                logger.debug("Flush failed: ${error.message}")
            } finally {
                flushing = false
            }
        }
    }

    private fun activeBaseUrl(config: AlignappsConfig, trackingAllowed: Boolean): String {
        val trackingUrl = config.trackingServerUrl?.trim()?.trimEnd('/')
        if (trackingAllowed && !trackingUrl.isNullOrEmpty()) {
            return trackingUrl
        }
        return config.serverUrl.trimEnd('/')
    }

    private fun registerLifecycle(appCtx: Context) {
        if (lifecycleRegistered) return
        val app = appCtx as? Application ?: return
        lifecycleRegistered = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                val config = activeConfig ?: return
                if (!config.autoTrackSessions) return
                var added = false
                synchronized(lock) {
                    added = startSessionIfNeededLocked(appCtx, prefs(appCtx), config)
                }
                if (added) flush()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun scheduleFlush(intervalSeconds: Long) {
        flushFuture?.cancel(false)
        flushFuture = executor.scheduleWithFixedDelay(
            { flush() },
            intervalSeconds,
            intervalSeconds,
            TimeUnit.SECONDS,
        )
    }

    private fun startSessionIfNeededLocked(
        ctx: Context,
        prefs: SharedPreferences,
        config: AlignappsConfig,
    ): Boolean {
        val now = System.currentTimeMillis()
        val last = prefs.getLong("session_started_at", 0L)
        if (last > 0L && now - last <= config.sessionTimeoutSeconds * 1_000L) {
            return false
        }
        prefs.edit()
            .putString("session_id", UUID.randomUUID().toString().lowercase(Locale.US))
            .putLong("session_started_at", now)
            .apply()
        enqueueEvent(
            prefs,
            buildEvent(ctx, prefs, "open", "open", emptyMap(), null, null, null),
            config.maxQueueSize,
        )
        return true
    }

    private fun fetchAppSetIdAsync(ctx: Context) {
        runCatching {
            AppSet.getClient(ctx).appSetIdInfo.addOnSuccessListener { info ->
                cachedAppSetId = info.id
            }
        }
    }

    private fun fetchAdvertisingIdAsync(ctx: Context) {
        executor.execute {
            runCatching {
                val adInfo = AdvertisingIdClient.getAdvertisingIdInfo(ctx)
                val rawAdId = adInfo.id?.trim()
                val valid = !adInfo.isLimitAdTrackingEnabled &&
                    !rawAdId.isNullOrEmpty() &&
                    rawAdId != "00000000-0000-0000-0000-000000000000"
                val adId = if (valid) rawAdId else null
                val lat = adInfo.isLimitAdTrackingEnabled
                var shouldFlush = false
                synchronized(lock) {
                    val prefs = prefs(ctx)
                    val consent = readConsent(prefs)
                    if (!consent.advertisingId) {
                        cachedAdvertisingId = null
                        cachedLat = null
                        return@synchronized
                    }
                    cachedAdvertisingId = adId
                    cachedLat = lat
                    val installEventId = prefs.getString("install_event_id", null)
                    if (!installEventId.isNullOrBlank()) {
                        updateQueuedEvent(prefs, installEventId) { event ->
                            val device = event.optJSONObject("device") ?: JSONObject()
                            if (adId != null) {
                                device.put("advertising_id", adId)
                            }
                            device.put("lat", lat)
                            event.put("device", device)
                        }
                        shouldFlush = consent.analytics
                    }
                }
                if (shouldFlush) {
                    flush()
                }
            }
        }
    }

    private fun fetchInstallReferrerAsync(ctx: Context) {
        if (!referrerFetching.compareAndSet(false, true)) return
        executor.execute {
            val started = runCatching {
                val client = InstallReferrerClient.newBuilder(ctx).build()
                client.startConnection(object : InstallReferrerStateListener {
                    override fun onInstallReferrerSetupFinished(responseCode: Int) {
                        var markFetched = false
                        if (responseCode == InstallReferrerClient.InstallReferrerResponse.OK) {
                            markFetched = runCatching {
                                val referrer = client.installReferrer.installReferrer
                                applyInstallReferrer(ctx, referrer)
                                true
                            }.getOrDefault(false)
                        } else if (responseCode == InstallReferrerClient.InstallReferrerResponse.FEATURE_NOT_SUPPORTED) {
                            markFetched = true
                        }
                        if (markFetched) {
                            synchronized(lock) {
                                prefs(ctx).edit().putBoolean("referrer_fetched", true).apply()
                            }
                        }
                        runCatching { client.endConnection() }
                        referrerFetching.set(false)
                    }

                    override fun onInstallReferrerServiceDisconnected() {
                        referrerFetching.set(false)
                    }
                })
                true
            }.getOrDefault(false)
            if (!started) {
                referrerFetching.set(false)
            }
        }
    }

    private fun applyInstallReferrer(ctx: Context, rawReferrer: String?) {
        val referrer = rawReferrer?.trim().orEmpty()
        if (referrer.isEmpty()) return
        val fakeUri = Uri.parse("https://referrer.invalid/?$referrer")
        synchronized(lock) {
            val prefs = prefs(ctx)
            prefs.edit().putString("install_referrer", referrer).apply()
            val installEventId = prefs.getString("install_event_id", null)
            if (!installEventId.isNullOrBlank()) {
                updateQueuedEvent(prefs, installEventId) { event ->
                    val attribution = event.optJSONObject("attribution") ?: JSONObject()
                    attribution.put("install_referrer", referrer)
                    for (name in fakeUri.queryParameterNames) {
                        if (!ATTRIBUTION_KEYS.contains(name)) continue
                        val value = fakeUri.getQueryParameter(name)?.trim()
                        if (!value.isNullOrEmpty() && !attribution.has(name)) {
                            attribution.put(name, value)
                        }
                    }
                    event.put("attribution", attribution)
                }
            }
        }
        flush()
    }

    private fun buildInstallEvent(ctx: Context, prefs: SharedPreferences): JSONObject {
        val attribution = mutableMapOf<String, Any?>()
        prefs.getString("install_token", null)?.takeIf { it.isNotEmpty() }?.let { token ->
            attribution["install_token"] = token
            attribution["click_id"] = token
        }
        prefs.getString("install_referrer", null)?.takeIf { it.isNotEmpty() }?.let { ref ->
            attribution["install_referrer"] = ref
        }
        return buildEvent(
            ctx = ctx,
            prefs = prefs,
            name = "install",
            type = "install",
            properties = mapOf("first_open" to true),
            revenue = null,
            currency = null,
            attribution = attribution.takeIf { it.isNotEmpty() },
        )
    }

    private fun buildEvent(
        ctx: Context,
        prefs: SharedPreferences,
        name: String,
        type: String,
        properties: Map<String, Any?>,
        revenue: Double?,
        currency: String?,
        attribution: Map<String, Any?>?,
    ): JSONObject {
        val nowMs = System.currentTimeMillis()
        val consent = readConsent(prefs)
        return JSONObject().apply {
            put("event_id", UUID.randomUUID().toString().lowercase(Locale.US))
            put("event_name", name)
            put("event_type", type)
            put("occurred_at", iso8601(Date(nowMs)))
            put("timestamp_ms", nowMs)
            put("session_id", prefs.getString("session_id", null) ?: UUID.randomUUID().toString().lowercase(Locale.US))
            put("install_id", ensureInstallId(prefs))
            put("properties", toJsonObject(properties))
            val deviceMap = mutableMapOf<String, Any?>(
                "platform" to "android",
                "os_version" to Build.VERSION.RELEASE,
                "manufacturer" to Build.MANUFACTURER,
                "model" to Build.MODEL,
                "locale" to Locale.getDefault().toString(),
                "timezone" to TimeZone.getDefault().id,
                "app_version" to resolveAppVersion(ctx),
                "app_package" to ctx.packageName,
                "app_set_id" to cachedAppSetId,
            )
            if (consent.advertisingId && cachedLat != true && !cachedAdvertisingId.isNullOrEmpty()) {
                deviceMap["advertising_id"] = cachedAdvertisingId
            }
            if (cachedLat != null) {
                deviceMap["lat"] = cachedLat
            }
            put("device", toJsonObject(deviceMap))
            prefs.getString("user_id", null)?.takeIf { it.isNotEmpty() }?.let { put("user_id", it) }
            if (revenue != null) put("revenue", revenue)
            if (!currency.isNullOrBlank()) put("currency", currency)
            if (!attribution.isNullOrEmpty()) put("attribution", toJsonObject(attribution))
            put("consent", toJsonObject(consent.toAdConsentMap()))
        }
    }

    private fun resolveAppVersion(ctx: Context): String? = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
    }.getOrNull()

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun ensureInstallId(prefs: SharedPreferences): String {
        val existing = prefs.getString("install_id", null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString().lowercase(Locale.US)
        prefs.edit().putString("install_id", created).apply()
        return created
    }

    private fun readConsent(prefs: SharedPreferences): AlignappsConsent = AlignappsConsent(
        analytics = prefs.getBoolean("consent_analytics", true),
        advertisingId = prefs.getBoolean("consent_advertising_id", false),
        adUserData = if (prefs.getBoolean("has_consent_ad_user_data", false)) {
            prefs.getBoolean("consent_ad_user_data", false)
        } else {
            null
        },
        adPersonalization = if (prefs.getBoolean("has_consent_ad_personalization", false)) {
            prefs.getBoolean("consent_ad_personalization", false)
        } else {
            null
        },
        eea = if (prefs.getBoolean("has_consent_eea", false)) {
            prefs.getBoolean("consent_eea", false)
        } else {
            null
        },
    )

    private fun saveConsent(prefs: SharedPreferences, consent: AlignappsConsent) {
        val editor = prefs.edit()
            .putBoolean("has_consent", true)
            .putBoolean("consent_analytics", consent.analytics)
            .putBoolean("consent_advertising_id", consent.advertisingId)
        if (consent.adUserData != null) {
            editor.putBoolean("has_consent_ad_user_data", true)
                .putBoolean("consent_ad_user_data", consent.adUserData)
        } else {
            editor.remove("has_consent_ad_user_data").remove("consent_ad_user_data")
        }
        if (consent.adPersonalization != null) {
            editor.putBoolean("has_consent_ad_personalization", true)
                .putBoolean("consent_ad_personalization", consent.adPersonalization)
        } else {
            editor.remove("has_consent_ad_personalization").remove("consent_ad_personalization")
        }
        if (consent.eea != null) {
            editor.putBoolean("has_consent_eea", true)
                .putBoolean("consent_eea", consent.eea)
        } else {
            editor.remove("has_consent_eea").remove("consent_eea")
        }
        editor.apply()
    }

    private fun readQueue(prefs: SharedPreferences): MutableList<JSONObject> {
        val raw = prefs.getString("event_queue", null) ?: return mutableListOf()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return mutableListOf()
        val list = mutableListOf<JSONObject>()
        for (i in 0 until array.length()) {
            array.optJSONObject(i)?.let { list.add(it) }
        }
        return list
    }

    private fun writeQueue(prefs: SharedPreferences, items: List<JSONObject>) {
        val array = JSONArray()
        items.forEach { array.put(it) }
        prefs.edit().putString("event_queue", array.toString()).apply()
    }

    private fun enqueueEvent(prefs: SharedPreferences, event: JSONObject, maxQueueSize: Int) {
        val items = readQueue(prefs)
        items.add(event)
        while (items.size > maxQueueSize) {
            items.removeAt(0)
        }
        writeQueue(prefs, items)
    }

    private fun updateQueuedEvent(prefs: SharedPreferences, eventId: String, updater: (JSONObject) -> Unit) {
        val items = readQueue(prefs)
        var changed = false
        for (item in items) {
            if (item.optString("event_id") == eventId) {
                updater(item)
                changed = true
            }
        }
        if (changed) writeQueue(prefs, items)
    }

    private fun updateAllQueuedEvents(prefs: SharedPreferences, updater: (JSONObject) -> Unit) {
        val items = readQueue(prefs)
        if (items.isEmpty()) return
        items.forEach(updater)
        writeQueue(prefs, items)
    }

    private fun removeQueueIds(prefs: SharedPreferences, ids: Set<String>) {
        if (ids.isEmpty()) return
        val remaining = readQueue(prefs).filterNot { ids.contains(it.optString("event_id")) }
        writeQueue(prefs, remaining)
    }

    private fun toJsonObject(map: Map<*, *>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) {
            if (k == null) continue
            obj.put(k.toString(), toJsonValue(v))
        }
        return obj
    }

    private fun toJsonValue(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is JSONObject, is JSONArray, is Boolean, is Int, is Long, is Double, is String -> value
        is Float -> value.toDouble()
        is Number -> value.toDouble()
        is Map<*, *> -> toJsonObject(value)
        is Iterable<*> -> JSONArray().apply { value.forEach { put(toJsonValue(it)) } }
        is Array<*> -> JSONArray().apply { value.forEach { put(toJsonValue(it)) } }
        else -> value.toString()
    }

    private fun iso8601Now(): String = iso8601(Date())

    private fun iso8601(date: Date): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(date)
    }
}

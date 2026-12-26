package app.noscroll.usage

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/** Small string-only storage seam so the store can be tested without Android. */
internal interface UsagePreferenceValues {
    fun get(key: String): String?
    fun put(key: String, value: String): Boolean
    fun clear(): Boolean
}

internal class UsagePersistenceException(
    message: String,
    /** True only when the pending serialized state already contains this call's usage piece. */
    val attemptedUsageIsPending: Boolean,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

private class SharedPreferencesUsageValues(context: Context) : UsagePreferenceValues {
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    override fun get(key: String): String? = preferences.getString(key, null)

    // A checkpoint is considered successful only after SharedPreferences has
    // reported that the value reached disk. Callers should invoke checkpoints
    // from a serialized background dispatcher during Activity integration.
    override fun put(key: String, value: String): Boolean =
        preferences.edit().putString(key, value).commit()

    override fun clear(): Boolean = preferences.edit().clear().commit()

    private companion object {
        const val PREFERENCES_NAME = "noscroll.daily-usage"
    }
}

/**
 * Persists one independent [ServiceDailyLimitState] record for each supported
 * NoScroll service. It does not use or share the original-app ShieldSettings.
 */
class ServiceUsageStore internal constructor(
    private val values: UsagePreferenceValues,
) {
    constructor(context: Context) : this(SharedPreferencesUsageValues(context))

    // One Store must be shared by the process-wide Controller. SharedPreferences
    // commit is synchronous, and multiple Store instances have no shared
    // read/modify/write lock; separate controllers can otherwise lose updates.
    private val pendingWrites = mutableMapOf<String, String>()

    @Synchronized
    fun stateFor(serviceId: String, day: ServiceDailyLimitDay): ServiceDailyLimitState {
        requireSupportedService(serviceId)
        retryPending(serviceId)
        val stored = values.get(keyFor(serviceId))?.let(::decode)
        val current = stored ?: ServiceDailyLimitState(
            serviceId = serviceId,
            dailyLimitEnabled = false,
            dailyLimitSeconds = 0,
            localDayKey = day.localDayKey,
            daySequence = day.daySequence,
        )
        check(current.serviceId == serviceId) { "Stored service id does not match its key" }

        val advanced = current.advanceTo(day)
        if (advanced != current) save(advanced)
        return advanced
    }

    @Synchronized
    fun configureLimit(
        serviceId: String,
        day: ServiceDailyLimitDay,
        enabled: Boolean,
        limitSeconds: Long,
    ): ServiceDailyLimitState {
        retryPending(serviceId)
        val updated = stateFor(serviceId, day).configureLimit(enabled, limitSeconds)
        if (updated != values.get(keyFor(serviceId))?.let(::decode)) save(updated)
        return updated
    }

    @Synchronized
    fun recordUsage(
        serviceId: String,
        day: ServiceDailyLimitDay,
        milliseconds: Long,
    ): ServiceDailyLimitState {
        retryPending(serviceId)
        val current = stateFor(serviceId, day)
        val updated = current.recordUsage(milliseconds)
        if (updated != current) save(updated, attemptedUsage = milliseconds > 0)
        return updated
    }

    @Synchronized
    fun unlockForCurrentDay(
        serviceId: String,
        day: ServiceDailyLimitDay,
    ): ServiceDailyLimitState {
        retryPending(serviceId)
        val current = stateFor(serviceId, day)
        val updated = current.unlockForCurrentDay()
        if (updated != current) save(updated)
        return updated
    }

    /**
     * Retries every pending record before clearing the dedicated usage store.
     * A failed clear restores the previous service records and reports failure.
     */
    @Synchronized
    fun clearAll() {
        retryAllPending()
        val previous = listOf(INSTAGRAM, YOUTUBE).mapNotNull { serviceId ->
            val key = keyFor(serviceId)
            values.get(key)?.let { key to it }
        }.toMap()

        val cleared = try {
            values.clear()
        } catch (failure: RuntimeException) {
            restoreAfterFailedClear(previous, failure)
        }
        if (!cleared) restoreAfterFailedClear(previous)

        pendingWrites.clear()
    }

    private fun retryAllPending() {
        pendingWrites.keys.toList().forEach { key ->
            val serialized = checkNotNull(pendingWrites[key])
            if (!values.put(key, serialized)) throw UsagePersistenceException(
                "Could not retry pending daily usage before clearing",
                attemptedUsageIsPending = false,
            )
            pendingWrites.remove(key)
        }
    }

    private fun restoreAfterFailedClear(
        previous: Map<String, String>,
        clearFailure: RuntimeException? = null,
    ): Nothing {
        var restorationFailure: Throwable? = null
        previous.forEach { (key, serialized) ->
            val restored = runCatching { values.put(key, serialized) }.getOrDefault(false)
            if (restored) pendingWrites.remove(key)
            else {
                pendingWrites[key] = serialized
                if (restorationFailure == null) {
                    restorationFailure = IllegalStateException("Could not restore a daily usage record after clear failed")
                }
            }
        }

        val cause = restorationFailure ?: clearFailure
        val message = if (restorationFailure == null) {
            "Could not clear daily usage; previous records were restored"
        } else {
            "Could not clear daily usage; restoring previous records remains pending"
        }
        throw UsagePersistenceException(message, attemptedUsageIsPending = false, cause = cause)
    }

    private fun save(state: ServiceDailyLimitState, attemptedUsage: Boolean = false) {
        val key = keyFor(state.serviceId)
        val serialized = encode(state)
        if (values.put(key, serialized)) pendingWrites.remove(key)
        else {
            pendingWrites[key] = serialized
            throw UsagePersistenceException(
                "Could not persist daily usage for ${state.serviceId}; retry is pending",
                attemptedUsageIsPending = attemptedUsage,
            )
        }
    }

    private fun retryPending(serviceId: String) {
        val key = keyFor(serviceId)
        val serialized = pendingWrites[key] ?: return
        if (!values.put(key, serialized)) throw UsagePersistenceException(
            "Could not retry pending daily usage for $serviceId",
            attemptedUsageIsPending = false,
        )
        pendingWrites.remove(key)
    }

    private fun keyFor(serviceId: String): String {
        requireSupportedService(serviceId)
        return "service.$serviceId"
    }

    private fun requireSupportedService(serviceId: String) {
        require(serviceId == INSTAGRAM || serviceId == YOUTUBE) {
            "Unsupported service: $serviceId"
        }
    }

    private fun encode(state: ServiceDailyLimitState): String = JSONObject()
        .put("version", FORMAT_VERSION)
        .put("serviceId", state.serviceId)
        .put("dailyLimitEnabled", state.dailyLimitEnabled)
        .put("dailyLimitSeconds", state.dailyLimitSeconds)
        .put("localDayKey", state.localDayKey)
        .put("daySequence", state.daySequence)
        .put("usedMilliseconds", state.usedMilliseconds)
        .put("limitReachedDayKey", state.limitReachedDayKey ?: JSONObject.NULL)
        .put("warningShownDayKey", state.warningShownDayKey ?: JSONObject.NULL)
        .put("unlockedDayKey", state.unlockedDayKey ?: JSONObject.NULL)
        .toString()

    private fun decode(serialized: String): ServiceDailyLimitState {
        val json = JSONObject(serialized)
        require(json.getInt("version") == FORMAT_VERSION) { "Unsupported usage record version" }
        return ServiceDailyLimitState(
            serviceId = json.getString("serviceId"),
            dailyLimitEnabled = json.getBoolean("dailyLimitEnabled"),
            dailyLimitSeconds = json.getLong("dailyLimitSeconds"),
            localDayKey = json.getString("localDayKey"),
            daySequence = json.getLong("daySequence"),
            usedMilliseconds = json.getLong("usedMilliseconds"),
            limitReachedDayKey = json.nullableString("limitReachedDayKey"),
            warningShownDayKey = json.nullableString("warningShownDayKey"),
            unlockedDayKey = json.nullableString("unlockedDayKey"),
        )
    }

    private fun JSONObject.nullableString(name: String): String? {
        val value = opt(name)
        return if (value == null || value === JSONObject.NULL) null else value as String
    }

    companion object {
        const val INSTAGRAM = "instagram"
        const val YOUTUBE = "youtube"
        private const val FORMAT_VERSION = 1
    }
}

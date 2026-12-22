package com.jtn.frigateviewer.update

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Persists the last GitHub update check timestamp and available update inside SettingsStore. */
internal class UpdatePreferences(
    private val dataStore: DataStore<Preferences>,
    preferences: Flow<Preferences>,
) {
    private val lastCheckKey = longPreferencesKey("update_last_check_ms")
    private val retryIntervalKey = longPreferencesKey("update_retry_interval_ms")
    private val failureKey = stringPreferencesKey("update_last_failure")
    private val availableKey = stringPreferencesKey("update_available_json")

    val record: Flow<UpdateRecord> = preferences.map { p ->
        val raw = p[availableKey]
        val available = if (raw.isNullOrEmpty()) null else decodeUpdate(raw)
        val retryInterval = p[retryIntervalKey]?.takeIf { it > 0L } ?: AppUpdater.CHECK_INTERVAL_MS
        UpdateRecord(
            lastCheckMs = p[lastCheckKey] ?: 0L,
            available = available,
            retryIntervalMs = retryInterval,
            failure = UpdateFailure.entries.firstOrNull { it.name == p[failureKey] },
        )
    }

    suspend fun saveCheck(checkedAtMs: Long, available: AvailableUpdate?) {
        dataStore.edit { p ->
            p[lastCheckKey] = checkedAtMs
            p[retryIntervalKey] = AppUpdater.CHECK_INTERVAL_MS
            p.remove(failureKey)
            if (available == null) {
                p.remove(availableKey)
            } else {
                p[availableKey] = updateJson.encodeToString(available)
            }
        }
    }

    /** Records an attempt and retry backoff without altering any stored update. */
    suspend fun saveAttemptTime(
        checkedAtMs: Long,
        retryIntervalMs: Long = AppUpdater.CHECK_INTERVAL_MS,
        failure: UpdateFailure? = null,
    ) {
        dataStore.edit { p ->
            p[lastCheckKey] = checkedAtMs
            p[retryIntervalKey] = retryIntervalMs
            if (failure == null) p.remove(failureKey) else p[failureKey] = failure.name
        }
    }

    suspend fun clearAvailable() {
        dataStore.edit { p -> p.remove(availableKey) }
    }

    private fun decodeUpdate(raw: String): AvailableUpdate? = try {
        updateJson.decodeFromString<AvailableUpdate>(raw)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        val updateJson = Json { ignoreUnknownKeys = true }
    }
}

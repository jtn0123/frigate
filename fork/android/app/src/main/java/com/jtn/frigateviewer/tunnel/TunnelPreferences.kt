package com.jtn.frigateviewer.tunnel

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal val TUNNEL_IDLE_MINUTES = listOf(1, 5, 15)

internal class TunnelPreferences(private val dataStore: DataStore<Preferences>, preferences: Flow<Preferences>) {
    private val externalVpnKey = booleanPreferencesKey("external_vpn")
    private val idleMinutesKey = intPreferencesKey("tunnel_idle_minutes")

    val externalVpn = preferences.map { it[externalVpnKey] ?: false }
    val idleMinutes = preferences.map { it[idleMinutesKey] ?: 1 }

    suspend fun setExternalVpn(on: Boolean) {
        dataStore.edit { it[externalVpnKey] = on }
    }

    suspend fun setIdleMinutes(minutes: Int) {
        require(minutes in TUNNEL_IDLE_MINUTES)
        dataStore.edit { it[idleMinutesKey] = minutes }
    }
}

package com.jtn.frigateviewer.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jtn.frigateviewer.ui.testSessionMarker
import com.jtn.frigateviewer.withinDeadline
import java.io.File
import java.io.IOException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionPersistenceTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val cipher = TokenCipher { key }
    private val login = ServerSettings(baseUrl = "http://nvr", username = "viewer", token = "first")

    private fun db(scope: CoroutineScope) = PreferenceDataStoreFactory.create(scope = scope) { File(temp.root, "saved.preferences_pb") }

    @Test
    fun aFailedClearOrReplacementCannotResumeTheOldAccountAfterProcessDeath() = runBlocking {
        for (replace in listOf(false, true)) {
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val primary = db(scope)
            val marker = testSessionMarker(temp.root, scope)
            val saved = SettingsStore(primary, cipher, marker).save(login)
            val unwritable = object : DataStore<Preferences> by primary {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw IOException()
            }
            val store = SettingsStore(unwritable, cipher, marker)
            val error = runCatching {
                if (replace) store.save(saved.copy(username = "other")) else store.clearSession()
            }.exceptionOrNull()
            assertTrue(error is IOException)
            assertTrue(withinDeadline("persisted session") { store.settings.first() }.signedOut)
            assertNotNull(withinDeadline("persisted session") { primary.data.first() }[stringPreferencesKey("token")])
            withinDeadline("DataStore shutdown") { scope.coroutineContext.job.cancelAndJoin() }

            val reopenedScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val reopened = SettingsStore(db(reopenedScope), cipher, testSessionMarker(temp.root, reopenedScope))
            assertFalse(withinDeadline("persisted session") { reopened.settings.first() }.canResume)
            val next = reopened.save(login.copy(username = "new"))
            assertTrue(next.generation > saved.generation)
            assertEquals(next, withinDeadline("persisted session") { reopened.settings.first() })
            withinDeadline("DataStore shutdown") { reopenedScope.coroutineContext.job.cancelAndJoin() }
        }
    }

    @Test
    fun aReadableTunnelIsReencryptedBeforeTheOldKeyIsRetired() = runTest {
        val primary = db(backgroundScope)
        val marker = testSessionMarker(temp.root, backgroundScope)
        val second = TokenCipher { KeyGenerator.getInstance("AES").generateKey() }
        val spare = TokenCipher { KeyGenerator.getInstance("AES").generateKey() }
        val store = SettingsStore(primary, cipher, marker, recoveryCipher = second, spareCipher = spare)
        val config = TunnelSettings("fixture", "home", false)
        store.saveTunnel(config)
        val storedKey = stringPreferencesKey("tunnel_config")
        for (replacement in listOf(second, spare, second)) {
            val old = primary.data.first()[storedKey]
            assertEquals(SignOutReason.UNREADABLE, store.replaceSessionKey())
            val ciphertext = checkNotNull(primary.data.first()[storedKey])
            assertFalse(old == ciphertext)
            assertEquals("fixture", replacement.readToken(ciphertext))
            val tunnel = checkNotNull(store.tunnel.first())
            assertEquals("fixture", tunnel.config)
            assertEquals("home", tunnel.name)
            assertFalse(tunnel.enabled)
        }
    }

    @Test
    fun aTemporaryTunnelReadDuringKeyReplacementLeavesItsCiphertextAndSettingsIntact() = runTest {
        val primary = db(backgroundScope)
        val marker = testSessionMarker(temp.root, backgroundScope)
        val original = SettingsStore(primary, cipher, marker)
        original.save(login)
        original.saveTunnel(TunnelSettings("working-config", "home", false))
        val before = primary.data.first()
        val markerBefore = marker.data.first()
        var locked = true
        var rotations = 0
        val intermittent = TokenCipher { if (locked) throw ProviderException("locked") else key }
        val replacement = TokenCipher(deleteKey = { rotations++ }) { KeyGenerator.getInstance("AES").generateKey() }
        val store = SettingsStore(primary, intermittent, marker, recoveryCipher = replacement)
        val failure = runCatching { store.replaceSessionKey() }.exceptionOrNull() as StorageFailure
        assertEquals(StorageState.TEMPORARY, failure.state)
        assertEquals(0, rotations)
        assertEquals(before, primary.data.first())
        assertEquals(markerBefore, marker.data.first())
        locked = false
        assertTrue(store.settings.first().canResume)
        val tunnel = checkNotNull(store.tunnel.first())
        assertEquals("working-config", tunnel.config)
        assertEquals("home", tunnel.name)
        assertFalse(tunnel.enabled)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun busyStreamsShareOneRenewalRetryPerBackoffAndOneFailureHistoryEntry() = runTest {
        var attempts = 0
        val primary = db(backgroundScope)
        val failing = object : DataStore<Preferences> by primary {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                attempts++
                throw IOException()
            }
        }
        val store = SettingsStore(failing, cipher, testSessionMarker(temp.root, backgroundScope))
        val history = mutableListOf<StorageState>()
        val writer = RenewalWriter(backgroundScope, store, login, history::add)
        writer.renewed("new")
        runCurrent()
        for ((index, wait) in listOf(2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L).withIndex()) {
            repeat(20) { writer.retry() }
            advanceTimeBy(wait - 1)
            runCurrent()
            assertEquals(index + 1, attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(index + 2, attempts)
        }
        assertEquals(listOf(StorageState.TEMPORARY), history)
        advanceTimeBy(120000)
        assertEquals("No traffic, no more storage reads", 8, attempts)
    }
}

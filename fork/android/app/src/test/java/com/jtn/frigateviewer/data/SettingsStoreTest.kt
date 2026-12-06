package com.jtn.frigateviewer.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jtn.frigateviewer.ui.testSessionMarker
import com.jtn.frigateviewer.ui.testSettingsStore
import java.io.File
import java.io.IOException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The saved settings survive a damaged file, and signing out sticks. */
class SettingsStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private val file: File get() = File(temp.root, "server.preferences_pb")

    private fun TestScope.store() = testSettingsStore(file, backgroundScope, StandardTestDispatcher(testScheduler))

    /** A store over [data], as when the file cannot be read at all. */
    private fun TestScope.failing(data: Flow<Preferences>): SettingsStore {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val dataStore = object : DataStore<Preferences> {
            override val data = data

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw IOException("Not writable")
        }
        return SettingsStore(dataStore, TokenCipher { key }, testSessionMarker(temp.root, backgroundScope))
    }

    @Test
    fun aDamagedFileStartsOverSignedOutRatherThanCrashing() = runTest {
        file.writeBytes(byteArrayOf(0x7f, 0x00, 0x13, 0x37, 0x42))
        val store = store()

        assertEquals(ServerSettings(reason = SignOutReason.UNREADABLE), store.settings.first())
        assertNull(store.tunnel.first())

        // And it can be used again.
        store.save(ServerSettings(baseUrl = "http://nvr:5000/"))
        assertEquals("http://nvr:5000/", store.settings.first().baseUrl)
    }

    @Test
    fun anUnreadableFileReadsAsNoSettings() = runTest {
        val store = failing(flow { throw IOException("Read failed") })

        assertEquals(StorageState.TEMPORARY, store.settings.first().storage)
        assertNull(store.tunnel.first())
    }

    @Test
    fun failedEncryptionAbortsLoginRenewalAndLegacyMigration() = runTest {
        val db = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val marker = testSessionMarker(temp.root, backgroundScope)
        val working = SettingsStore(db, TokenCipher { key }, marker)
        val locked = SettingsStore(db, TokenCipher { throw ProviderException("locked") }, marker)
        val saved = working.save(ServerSettings(baseUrl = "http://nvr", username = "viewer", token = "original"))
        val tokenKey = stringPreferencesKey("token")
        val ciphertext = db.data.first()[tokenKey]
        assertEquals(StorageState.TEMPORARY, locked.settings.first().storage)
        assertEquals(StorageState.TEMPORARY, locked.update { it.copy(token = "renewal") })
        assertEquals(ciphertext, db.data.first()[tokenKey])
        val failure = runCatching { locked.save(saved.copy(token = "replacement")) }.exceptionOrNull() as StorageFailure
        assertEquals(StorageState.TEMPORARY, failure.state)
        assertFalse(working.settings.first().canResume)
        assertTrue(locked.settings.first().signedOut)
        assertEquals(ciphertext, db.data.first()[tokenKey])
        assertEquals(saved.generation, working.settings.first().generation)
        db.edit { it[tokenKey] = "legacy" }
        marker.edit { it.clear() } // Simulate a previous installation with no sign-out marker.
        assertEquals(StorageState.TEMPORARY, locked.encryptLegacyToken())
        assertEquals("legacy", db.data.first()[tokenKey])
    }

    @Test
    fun oldWorkerCannotRenewAnotherLoginEvenForTheSameAccountAndServer() = runTest {
        val store = store()
        val original = store.save(ServerSettings(baseUrl = "http://nvr", username = "viewer", token = "old"))
        var renewal: ((ServerSettings) -> ServerSettings)? = null
        val worker = Session.saving(original, com.jtn.frigateviewer.ui.testRoutes) { renewal = it }
        worker.acceptRenewal("old", "late-renewal")
        for (login in listOf(original.copy(username = "other"), original.copy(baseUrl = "http://other"), original)) {
            val newer = store.save(login.copy(token = "new"))
            store.update(checkNotNull(renewal))
            assertEquals(newer, store.settings.first())
        }
    }

    @Test
    fun cameraStreamChoicesSurviveTheSameLoginAndClearOnAnAccountChange() = runTest {
        val store = store()
        val login = store.save(ServerSettings(baseUrl = "https://nvr", username = "viewer", token = "one"))
        val choices = mapOf("driveway" to "main", "side" to "sub")
        store.updateSession(login) { it.copy(cameraStreams = choices) }
        assertEquals(choices, store.settings.first().cameraStreams)
        val renewed = store.save(login.copy(token = "two"))
        assertEquals(choices, renewed.cameraStreams)
        assertFalse(store.clearSession(expected = login))
        assertEquals(choices, store.settings.first().cameraStreams)
        assertTrue(store.clearSession(expected = renewed))
        assertTrue(store.settings.first().cameraStreams.isEmpty())
        val again = store.save(login)
        assertTrue(again.cameraStreams.isEmpty())
        store.updateSession(again) { it.copy(cameraStreams = choices) }
        assertTrue(store.save(login.copy(username = "other")).cameraStreams.isEmpty())
        assertTrue(store.settings.first().cameraStreams.isEmpty())
    }

    @Test
    fun aBugIsNotMistakenForAnUnreadableFile() = runTest {
        val store = failing(flow { throw IllegalStateException("A bug") })

        val failure = runCatching { store.settings.first() }.exceptionOrNull()

        assertTrue("Expected the bug, got $failure", failure is IllegalStateException)
    }

    @Test
    fun signingOutOfAServerWithNoLoginIsNotUndoneOnTheNextLaunch() = runTest {
        val store = store()
        val noLogin = ServerSettings(baseUrl = "http://192.168.1.20:5000/")
        store.save(noLogin)
        assertTrue(store.settings.first().canResume)

        store.clearSession()

        val signedOut = store.settings.first()
        assertTrue(signedOut.signedOut)
        assertFalse("Not resumed", signedOut.canResume)
        assertEquals("The address is kept for signing in again", noLogin.baseUrl, signedOut.baseUrl)

        // A preference saved meanwhile does not sign back in.
        store.update { it.copy(gridColumns = 2) }
        assertFalse(store.settings.first().canResume)

        // Signing in again clears it.
        store.save(signedOut.copy(signedOut = false))
        assertTrue(store.settings.first().canResume)
    }
}

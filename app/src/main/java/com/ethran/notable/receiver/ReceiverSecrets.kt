package com.ethran.notable.receiver

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The PDF receiver's secrets: the token a push sends, and the Wi-Fi Direct network's name and
 * password. Each is made the first time it is needed and kept until renewed.
 *
 * They are in app-private storage (`pdf_receiver.xml`), not in Notable's database: that is in
 * shared storage, where other apps with storage access, and copies made by sync tools, could read
 * them. Backups leave the file out (backup_rules.xml, data_extraction_rules.xml), so a restored
 * Notable makes new ones.
 *
 * One rule when the file can't be written: a secret just made is used anyway, until the receiver
 * restarts and makes another; a renewed one is not, and the old one stays.
 */
@Singleton
class ReceiverSecrets @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val logger = ShipBook.getLogger("ReceiverSecrets")
    private val prefs by lazy { context.getSharedPreferences("pdf_receiver", Context.MODE_PRIVATE) }
    private val mutex = Mutex()

    private val _token = MutableStateFlow<String?>(null)

    /** The token a push must send, once loaded. */
    val token: StateFlow<String?> = _token.asStateFlow()

    private val _directCredentials = MutableStateFlow<DirectCredentials?>(null)

    /** The Wi-Fi Direct network's name and password, once loaded or made. */
    val directCredentials: StateFlow<DirectCredentials?> = _directCredentials.asStateFlow()

    /** The stored token, made first if there is none. */
    suspend fun loadToken(): String = mutex.withLock {
        _token.value ?: withContext(Dispatchers.IO) {
            prefs.getString(TOKEN_KEY, null) ?: newToken().also { storeOrLog("token", mapOf(TOKEN_KEY to it)) }
        }.also { _token.value = it }
    }

    /** The stored network name and password; made first if [create] and there are none. */
    suspend fun loadDirectCredentials(create: Boolean): DirectCredentials? = mutex.withLock {
        _directCredentials.value ?: withContext(Dispatchers.IO) {
            val name = prefs.getString(NAME_KEY, null)
            val passphrase = prefs.getString(PASSPHRASE_KEY, null)
            if (name != null && passphrase != null) DirectCredentials(name, passphrase)
            else if (create) newCredentials().also { storeOrLog("network password", it.entries()) }
            else null
        }.also { _directCredentials.value = it }
    }

    /** Replaces the token, so computers with the old one are refused; false if it can't be stored. */
    suspend fun renewToken(): Boolean = mutex.withLock {
        val token = newToken()
        // Published in the same block as the commit: a cancelled return can't separate them.
        withContext(Dispatchers.IO) { storeOrRevert(mapOf(TOKEN_KEY to token)).also { if (it) _token.value = token } }
    }

    /**
     * Replaces the network's name and password, so computers with the old ones can't join; the
     * new ones, or null if they can't be stored.
     */
    suspend fun renewDirectCredentials(): DirectCredentials? = mutex.withLock {
        val credentials = newCredentials()
        withContext(Dispatchers.IO) {
            if (storeOrRevert(credentials.entries())) credentials.also { _directCredentials.value = it } else null
        }
    }

    private fun DirectCredentials.entries() = mapOf(NAME_KEY to name, PASSPHRASE_KEY to passphrase)

    /** Writes [values] (null removes a key); false when they couldn't be written to disk. */
    private fun store(values: Map<String, String?>): Boolean = prefs.edit().apply {
        values.forEach { (key, value) -> if (value == null) remove(key) else putString(key, value) }
    }.commit()

    /**
     * [store], putting the previous values back when it fails: a failed commit still changes the
     * values in memory, and the next write that succeeds would store them.
     */
    private fun storeOrRevert(values: Map<String, String?>): Boolean {
        val previous = values.keys.associateWith { prefs.getString(it, null) }
        if (store(values)) return true
        store(previous)
        return false
    }

    private fun storeOrLog(what: String, values: Map<String, String?>) {
        if (!store(values)) logger.e("Can't store the receiver's $what; a new one is made at the next start")
    }

    companion object {
        private const val TOKEN_KEY = "token"
        private const val NAME_KEY = "direct_name"
        private const val PASSPHRASE_KEY = "direct_passphrase"

        // No look-alikes (0/O, 1/l/I), so the password can be typed from the screen.
        private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"

        fun newToken(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(16).also { random.nextBytes(it) }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        /** Android requires the name to start with DIRECT- and two characters. */
        fun newCredentials(random: SecureRandom = SecureRandom()): DirectCredentials {
            fun pick(n: Int) = String(CharArray(n) { ALPHABET[random.nextInt(ALPHABET.length)] })
            return DirectCredentials("DIRECT-NT-${pick(4)}", pick(16))
        }
    }
}

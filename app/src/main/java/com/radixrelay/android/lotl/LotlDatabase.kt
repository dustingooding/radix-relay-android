package com.radixrelay.android.lotl

import com.radixrelay.android.identity.SecretStore
import com.radixrelay.android.nostr.hexToByteArray
import com.radixrelay.android.nostr.toHexString
import uniffi.lotl.Lotl
import uniffi.lotl.LotlConfig
import java.io.File
import java.io.IOException
import java.security.SecureRandom

/** The encrypted database that holds our lotl identity, sessions, and contacts */
class LotlDatabase(
    private val file: File,
    private val secrets: SecretStore,
    private val openLotl: (LotlConfig) -> Lotl = ::Lotl
) {

    fun open(): Lotl = openLotl(
        LotlConfig(
            dbPath = file.path,
            dbKey = loadKey() ?: createKey(),
            fingerprintSalt = RadixProtocol.FINGERPRINT_SALT,
            fingerprintPrefix = RadixProtocol.FINGERPRINT_PREFIX
        )
    )

    /** Deletes the key first, so that a crash leaves only unreadable files */
    fun delete() {
        secrets.remove(KEY_NAME)
        deleteFiles()
    }

    private fun loadKey(): ByteArray? = secrets.get(KEY_NAME)?.hexToByteArray()

    private fun createKey(): ByteArray {
        // Without its key, an existing database can never be read again
        deleteFiles()
        val key = ByteArray(KEY_LENGTH).also { SecureRandom().nextBytes(it) }
        secrets.put(KEY_NAME, key.toHexString())
        return key
    }

    private fun deleteFiles() {
        file.parentFile?.mkdirs()
        val undeleted = FILE_SUFFIXES
            .map { File(file.path + it) }
            .filter { it.exists() && !it.delete() }
        if (undeleted.isNotEmpty()) throw IOException("Could not delete $undeleted")
    }

    private companion object {
        const val KEY_NAME = "lotl_database_key"
        const val KEY_LENGTH = 32
        val FILE_SUFFIXES = listOf("", "-wal", "-shm", "-journal")
    }
}

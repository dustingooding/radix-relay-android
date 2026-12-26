package com.radixrelay.android.identity

/** Protected key-value storage whose writes are on disk when the call returns */
interface SecretStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(vararg keys: String)
}

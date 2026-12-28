package com.radixrelay.android.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageCheckTest {
    private var allowed = true
    private var awake = false
    private var receiving = false
    private var torReady = true

    private fun check(): List<String> {
        val actions = mutableListOf<String>()
        val environment = object : MessageCheckEnvironment {
            override fun isAllowed() = allowed
            override fun isAppAwake() = awake
            override fun isAppReceiving() = receiving
            override suspend fun awaitRequiredTor() = torReady
            override suspend fun wakeApp() { actions += "wake" }
            override suspend fun receiveOnce() { actions += "receive" }
        }
        runBlocking { MessageCheck(environment).run() }
        return actions
    }

    @Test
    fun `closed app receives once`() = assertEquals(listOf("receive"), check())

    @Test
    fun `nothing happens if the user turned checks off or has not finished onboarding`() {
        allowed = false
        assertEquals(emptyList<String>(), check())
    }

    @Test
    fun `app that is awake is left alone`() {
        awake = true
        assertEquals(emptyList<String>(), check())
    }

    @Test
    fun `nothing connects while Tor is required but not ready`() {
        torReady = false
        assertEquals(emptyList<String>(), check())

        receiving = true
        assertEquals(emptyList<String>(), check())
    }

    @Test
    fun `app that Android stopped in the background renews its own connections`() {
        receiving = true
        assertEquals(listOf("wake"), check())
    }
}

package io.github.vexato.chatgpt

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in only. Does not read the app vault or call an inference endpoint. */
class ProviderConnectivityTest {
    @Test
    fun publicDiscoveryAndKeys() = probe { http -> assertTrue(http.keys().containsKey("keys")) }

    @Test
    fun incompleteGrantIsRejectedByProvider() = probe { http ->
        // No client, code or other user data. An HTTP rejection confirms transport reachability.
        val status =
            try {
                http.exchange(mapOf("grant_type" to "authorization_code"))
                null
            } catch (e: ChatGPTException) {
                e.status ?: throw e
            }
        assertTrue("Expected a client error", status == 400 || status == 401)
    }

    private fun probe(action: suspend (Transport) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("checkProvider") == "true")
        val http = Transport(15)
        try {
            runBlocking { action(http) }
        } finally {
            http.close()
        }
    }
}

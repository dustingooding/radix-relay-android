package com.radixrelay.android.nostr

import org.junit.Assert.assertEquals
import org.junit.Test

class NostrFilterTest {
    private val gson = NostrRequest.createGson()

    private fun json(filter: NostrFilter) = gson.toJson(filter, NostrFilter::class.java)

    @Test
    fun `lotl message filter has no limit that could hide older messages`() {
        assertEquals("""{"kinds":[1059],"#p":["key"]}""", json(NostrFilter.lotlMessagesFor("key")))
    }

    @Test
    fun `bundle filter asks only for the given authors`() {
        assertEquals(
            """{"authors":["a","b"],"kinds":[30078],"#d":["tag"]}""",
            json(NostrFilter.preKeyBundles("tag", listOf("a", "b")))
        )
    }
}

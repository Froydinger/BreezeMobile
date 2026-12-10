package com.froydinger.breeze.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InputRouterTest {
    @Test fun defaultSearchAndLegacySpectraUseGoogle() {
        assertEquals(SearchEngine.GOOGLE, SearchEngine.fromId("spectra"))
        assertEquals(SearchEngine.GOOGLE, SearchEngine.fromId(null))
        assertEquals("https://www.google.com/search?q=C%2B%2B%20%26%20caf%C3%A9",
            (InputRouter.route(" C++ & café ") as InputRoute.Search).url)
    }

    @Test fun providerPreferenceAndNormalBrowserNavigationWork() {
        assertEquals("https://duckduckgo.com/?q=cat", (InputRouter.route("cat", SearchEngine.DUCKDUCKGO) as InputRoute.Search).url)
        assertEquals(InputRoute.OpenUrl("https://example.org/page"), InputRouter.route("example.org/page"))
        assertEquals(InputRoute.OpenUrl("http://localhost:8080/test"), InputRouter.route("http://localhost:8080/test"))
        assertNull(InputRouter.route("   "))
    }

    @Test fun formerAssistantCommandsAndUnsafeSchemesAreJustSearchText() {
        for (input in listOf("/research something", "javascript://example.com/run", "ask about this")) {
            assertEquals(input, (InputRouter.route(input) as InputRoute.Search).query)
        }
    }
}

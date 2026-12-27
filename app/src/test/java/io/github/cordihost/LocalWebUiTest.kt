package io.github.cordihost

import io.github.cordihost.ui.isLocalWebUiUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalWebUiTest {
    @Test fun onlyMappedLoopbackOriginIsAllowed() {
        assertTrue(isLocalWebUiUrl("http://127.0.0.1:8080/", 8080))
        assertTrue(isLocalWebUiUrl("http://127.0.0.1:8080/app?tab=1#home", 8080))
        assertFalse(isLocalWebUiUrl("http://127.0.0.1:8081/", 8080))
        assertFalse(isLocalWebUiUrl("https://127.0.0.1:8080/", 8080))
        assertFalse(isLocalWebUiUrl("http://localhost:8080/", 8080))
        assertFalse(isLocalWebUiUrl("http://127.0.0.1:8080@evil.example/", 8080))
        assertFalse(isLocalWebUiUrl("http://127.0.0.1:8080/", 80))
        assertFalse(isLocalWebUiUrl("http://127.0.0.1:80/", 80))
    }
}

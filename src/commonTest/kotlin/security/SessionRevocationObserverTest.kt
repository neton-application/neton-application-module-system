package security

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionRevocationObserverTest {
    @Test fun delayedLogoutNotificationDoesNotCloseNewGenerationOrAnotherRealm() = runBlocking {
        val revocation = SessionRevocation(null)
        val closed = mutableListOf<String>()
        val old = revocation.watch("admin", 42, "first", 0) { closed += "first" }
        val oldOther = revocation.watch("admin", 42, "second", 0) { closed += "second" }
        val replacement = revocation.watch("admin", 42, "new", 1) { closed += "new" }
        val account = revocation.watch("account", 42, "account", 0) { closed += "account" }

        revocation.notifyAccountRevoked("admin", 42, 1)
        revocation.notifyAccountRevoked("admin", 42, 1)
        assertEquals(setOf("first", "second"), closed.toSet())
        assertEquals(2, closed.size)
        old(); oldOther(); replacement(); account()
        revocation.notifyAccountRevoked("admin", 42, 2)
        assertEquals(2, closed.size)
    }
}

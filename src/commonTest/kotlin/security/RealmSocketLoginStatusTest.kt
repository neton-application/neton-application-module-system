package security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class RealmSocketLoginStatusTest {
    @Test fun authorityEvidenceExpiresAtTheStoredSessionBoundary() {
        val checkedAt = Instant.fromEpochSeconds(1_000)
        val idle = checkedAt + 45.seconds
        val absolute = checkedAt + 90.seconds
        val status = assertNotNull(socketLoginStatus(checkedAt, idle, absolute))
        assertEquals(45.seconds, status.remaining)
        assertEquals(idle, status.idleExpiresAt)
        assertEquals(90.seconds, assertNotNull(socketLoginStatus(checkedAt, idle + 90.seconds, absolute)).remaining)
        assertNull(socketLoginStatus(idle, idle, absolute))
        assertNull(socketLoginStatus(absolute, absolute + 45.seconds, absolute))
    }
}

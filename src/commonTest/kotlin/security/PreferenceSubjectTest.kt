package security

import controller.admin.user.requireProfileSubject
import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PreferenceSubjectTest {
    @Test
    fun `stale browser interaction cannot write the new session subject`() {
        requireProfileSubject("42", null)
        requireProfileSubject("42", "42")
        val failure = assertFailsWith<HttpException> { requireProfileSubject("43", "42") }
        assertEquals(NetonErrorCode.OPERATION_CONFLICT, failure.code)
    }
}

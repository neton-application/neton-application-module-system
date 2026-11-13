package audit

import neton.core.http.*
import kotlin.test.*

class OperationAuditPolicyTest {
    private fun event(method: HttpMethod, path: String, group: String = "admin") = RouteCompletion(
        RouteEndpoint(method, "/$group$path", group, path), "invocation", "42", "192.0.2.7",
        15, RoutePhase.RESPONSE, RouteResult.RESPONDED, 200, null, true,
    )

    @Test fun defaultRecordsWritesOnlyAndNeverOtherRealms() {
        assertEquals(AuditScope.WRITE, AuditScope.parse(null))
        val create = event(HttpMethod.POST, "/system/post/create")
        assertEquals(2, AuditWorker.attempt(AuditScope.WRITE, create, null)?.operateType)
        assertNull(AuditWorker.attempt(AuditScope.WRITE, event(HttpMethod.GET, "/system/post/page"), null))
        assertNull(AuditWorker.attempt(AuditScope.ALL, event(HttpMethod.POST, "/system/post/create", "app"), "forced.action"))
        assertFailsWith<IllegalStateException> { AuditScope.parse("anything") }
    }

    @Test fun scopesAndDangerFloorUseStableActionTypes() {
        val delete = event(HttpMethod.DELETE, "/system/post/delete/{id}")
        val update = event(HttpMethod.POST, "/system/post/update")
        val read = event(HttpMethod.GET, "/system/post/page")
        assertEquals(4, AuditWorker.attempt(AuditScope.DELETE, delete, null)?.operateType)
        assertNull(AuditWorker.attempt(AuditScope.DELETE, update, null))
        assertEquals(3, AuditWorker.attempt(AuditScope.UPDATE, update, null)?.operateType)
        assertEquals(1, AuditWorker.attempt(AuditScope.ALL, read, null)?.operateType)
        assertEquals(1, AuditWorker.attempt(AuditScope.OFF, update, "system.test.action")?.highRisk)
    }
}

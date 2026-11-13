@file:OptIn(neton.core.annotations.InternalNetonApi::class)

package logic

import audit.*
import init.generated.SystemMigrationResources
import kotlinx.coroutines.*
import neton.core.component.NetonContext
import neton.core.config.getEnv
import neton.core.http.HttpHeaders
import neton.core.http.adapter.HttpServerConfig
import neton.core.interfaces.*
import neton.core.module.MigrationDialect
import neton.core.security.DisabledAuthenticationContext
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.*
import neton.database.migration.*
import neton.http.client.*
import neton.http.engine.default.DefaultHttpAdapter
import neton.logging.*
import neton.module.system.generated.SystemRouteInitializer
import neton.security.identity.UserId
import security.RealmIdentity
import kotlin.test.*

/** Loopback native HTTP -> generated System route -> actual PostgreSQL, never a production DB. */
class OperationAuditHttpPostgresTest {
    @Test fun nativeHttpAuditAndRollback() = runBlocking<Unit> {
        val uri = getEnv("NETON_AUDIT_TEST_DATABASE_URI") ?: return@runBlocking
        val port = checkNotNull(getEnv("NETON_AUDIT_TEST_HTTP_PORT")).toInt()
        val config = DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)
        val address = config.parseUri() as PostgresUriInfo
        require(address.host == "127.0.0.1" && address.database == "audit_integration")
        val db = SqlxDatabase.initialize(config)
        val logger = object : Logger {
            override fun trace(msg: String, fields: Fields) {}
            override fun debug(msg: String, fields: Fields) {}
            override fun info(msg: String, fields: Fields) {}
            override fun warn(msg: String, fields: Fields, cause: Throwable?) {}
            override fun error(msg: String, fields: Fields, cause: Throwable?) {}
        }
        try {
            val migration = MigrationEngine(db, MigrationConfig(MigrationDialect.POSTGRESQL))
                .run(MigrationCommand.UP, SystemMigrationResources.sources)
            assertTrue(migration is MigrationResult.Up && migration.ok, migration.toString())
            val user = model.User(id = 91001, username = "audit-target", nickname = "Audit target", passwordHash = "fixture")
            suspend fun count(where: String) = db.fetchAll("SELECT count(*) AS n FROM system_operate_logs WHERE $where").single().long("n")

            suspend fun serve(scope: AuditScope, block: suspend (HttpClient) -> Unit) = coroutineScope {
                val routes = mutableListOf<RouteDefinition>()
                val ctx = NetonContext(emptyArray()).apply {
                    bind(DbContext::class, db)
                    bind(LogLogic::class, LogLogic(logger))
                    bind(PostLogic::class, PostLogic(logger))
                    bind(MfaLogic::class, MfaLogic(db, null, logger, { user }))
                    bind(RequestEngine::class, object : RequestEngine {
                        override fun registerRoute(route: RouteDefinition) { routes.add(route) }
                        override fun getRoutes() = routes.toList()
                    })
                    val auth = object : Authenticator {
                        override val name = "test-admin"
                        override suspend fun authenticate(context: RequestContext): Identity? {
                            val permissions = when (context.headers.entries.firstOrNull { it.key.equals("Authorization", true) }?.value) {
                                "Bearer fixture" -> setOf("system:post:create", "system:user:update-password", "system:operate-log:query")
                                "Bearer denied" -> emptySet()
                                else -> return null
                            }
                            return RealmIdentity(UserId(92001uL), emptySet(), permissions, "admin", null)
                        }
                    }
                    bind(SecurityConfiguration::class, SecurityConfiguration(true, 1, 0, DisabledAuthenticationContext(), auth))
                }
                SystemRouteInitializer.initialize(ctx)
                for (action in SystemAuditAction.entries) {
                    assertTrue(routes.any { it.routeGroup == "admin" && it.method == action.method && it.pattern == action.route },
                        "Dangerous operation declaration has no generated route: ${action.key}")
                }
                val worker = installOperationAudit(ctx, logger, scope)
                ctx.freeze()
                val server = DefaultHttpAdapter(HttpServerConfig(port, host = "127.0.0.1", enableCompression = false))
                val client = HttpClient.create { requestMillis = 5_000 }
                val started = CompletableDeferred<Unit>()
                worker.start()
                val job = launch { server.start(ctx) { started.complete(Unit) } }
                try {
                    withTimeout(10_000) { started.await() }
                    block(client)
                } finally {
                    withContext(NonCancellable) {
                        client.close()
                        server.stop()
                        job.join()
                        worker.stop()
                    }
                }
            }

            suspend fun HttpClient.call(method: HttpClientMethod, path: String, body: String? = null, token: String = "fixture") =
                request(HttpClientRequest(method, "http://127.0.0.1:$port$path",
                    HttpHeaders.of("Authorization" to "Bearer $token", "X-Forwarded-For" to "203.0.113.66",
                        "X-Request-Id" to "forged-id"), body?.let { HttpClientBody.Json(it) }))

            serve(AuditScope.WRITE) { client ->
                val response = client.call(HttpClientMethod.Post, "/admin/system/post/create?token=private-query",
                    """{"code":"audit-fixture","name":"private-body"}""")
                assertEquals(200, response.statusCode)
            }
            assertEquals(1L, count("record_kind='HTTP' AND operate_type=2 AND request_url='/admin/system/post/create' AND user_id=92001 AND user_ip='127.0.0.1'"))
            assertEquals(0L, count("request_params IS NOT NULL OR response_result IS NOT NULL OR invocation_id='forged-id'"))

            db.execute("INSERT INTO system_operate_logs (module,name,operate_type,request_params,response_result) VALUES ('legacy','legacy',0,'old-private-body','old-private-response')")
            serve(AuditScope.OFF) { client ->
                val response = client.call(HttpClientMethod.Get, "/admin/system/operate-log/page")
                assertEquals(200, response.statusCode)
                assertContains(response.body, "invocationId")
                assertFalse(response.body.contains("old-private"))
                val denied = client.call(HttpClientMethod.Post, "/admin/system/user/mfa/91001/reset", token = "denied")
                assertEquals(403, denied.statusCode)
                val reset = client.call(HttpClientMethod.Post, "/admin/system/user/mfa/91001/reset")
                assertEquals(200, reset.statusCode)
                assertEquals(1L, count("record_kind='COMMIT' AND action_key='system.mfa.reset' AND target_id=91001 AND high_risk=1"))

                // A real PostgreSQL error rejects only the transactional append; completion still works.
                db.execute("ALTER TABLE system_operate_logs ADD CONSTRAINT audit_test_reject_commit CHECK (record_kind <> 'COMMIT') NOT VALID")
                val failed = client.call(HttpClientMethod.Post, "/admin/system/user/mfa/91001/reset")
                assertEquals(500, failed.statusCode)
                assertEquals(1L, db.fetchAll("SELECT revision FROM system_mfa WHERE user_id=91001").single().long("revision"))
            }
            assertEquals(1L, count("record_kind='COMMIT'"))
            assertEquals(1L, count("record_kind='HTTP' AND http_status=403 AND outcome='REJECTED' AND user_id=92001"))
            assertEquals(1L, count("record_kind='HTTP' AND http_status=500 AND outcome='FAILED' AND high_risk=1"))
            assertEquals(1L, count("record_kind='COMMIT' AND invocation_id IN (SELECT invocation_id FROM system_operate_logs WHERE record_kind='HTTP' AND http_status=200)"))
            assertEquals(0L, count("record_kind='HTTP' AND request_method='GET'"))
            println("AUDIT_HTTP_POSTGRES_PASS crud=true readScope=true redaction=true denied=true durable=true rollback=true")
        } finally {
            SqlxDatabase.close()
        }
    }
}

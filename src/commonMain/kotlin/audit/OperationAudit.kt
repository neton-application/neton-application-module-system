package audit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import logic.LogLogic
import model.OperateLog
import neton.core.component.NetonContext
import neton.core.component.NetonLifecycle
import neton.core.config.ConfigLoader
import neton.core.http.HttpContext
import neton.core.http.HttpMethod
import neton.core.http.RouteEndpoint
import neton.core.http.RouteCompletion
import neton.core.http.RouteCompletionObserver
import neton.core.http.RouteLifecycleAttributes
import neton.core.http.RouteSelector
import neton.core.http.routeLifecycle
import neton.core.interfaces.SecurityAttributes
import neton.database.api.DbContext
import neton.logging.Logger
import security.AdminTokenRealm
import security.RealmIdentity
import kotlin.time.Clock

internal enum class AuditScope { OFF, DELETE, UPDATE, WRITE, ALL;
    companion object {
        fun parse(value: String?): AuditScope = when (value?.trim()?.lowercase()) {
            null, "write" -> WRITE
            "off" -> OFF
            "delete" -> DELETE
            "update" -> UPDATE
            "all" -> ALL
            else -> error("audit.operations must be off, delete, update, write or all")
        }
    }
}

internal enum class OperationKind(val code: Int) {
    OTHER(0), READ(1), CREATE(2), UPDATE(3), DELETE(4), ACTION(0);

    companion object {
        fun of(method: HttpMethod, route: String) = when (method) {
            HttpMethod.DELETE -> DELETE
            HttpMethod.PUT, HttpMethod.PATCH -> UPDATE
            HttpMethod.POST -> when {
                route.endsWith("/create") -> CREATE
                route.endsWith("/update") -> UPDATE
                route.endsWith("/delete") || route.endsWith("/delete-list") -> DELETE
                else -> ACTION
            }
            HttpMethod.GET, HttpMethod.HEAD -> READ
            else -> OTHER
        }
    }
}

/** Explicit business declaration. Products register equivalent facts at their own transaction boundaries. */
internal enum class SystemAuditAction(val key: String, val method: HttpMethod, val route: String) {
    MFA_POLICY("system.mfa.policy", HttpMethod.PUT, "/system/user/mfa/{id}"),
    MFA_RESET("system.mfa.reset", HttpMethod.POST, "/system/user/mfa/{id}/reset"),
    ASSIGN_ROLE_MENU("system.permission.assign-role-menu", HttpMethod.POST, "/system/permission/assign-role-menu"),
    ASSIGN_USER_ROLE("system.permission.assign-user-role", HttpMethod.POST, "/system/permission/assign-user-role"),
    USER_CREATE("system.user.create", HttpMethod.POST, "/system/user/create"),
    USER_DELETE("system.user.delete", HttpMethod.DELETE, "/system/user/delete/{id}"),
    USER_UPDATE("system.user.update", HttpMethod.PUT, "/system/user/update"),
    USER_STATUS("system.user.status", HttpMethod.PUT, "/system/user/update-status/{id}"),
    PASSWORD_RESET("system.user.password-reset", HttpMethod.PUT, "/system/user/update-password"),
    PASSWORD_CHANGE("system.user.password-change", HttpMethod.PUT, "/system/user/profile/update-password"),
    ROLE_UPDATE("system.role.update", HttpMethod.PUT, "/system/role/update"),
    ROLE_DELETE("system.role.delete", HttpMethod.DELETE, "/system/role/delete/{id}"),
    MENU_UPDATE("system.menu.update", HttpMethod.PUT, "/system/menu/update"),
    MENU_DELETE("system.menu.delete", HttpMethod.DELETE, "/system/menu/delete/{id}"),
    MENU_DELETE_LIST("system.menu.delete-list", HttpMethod.DELETE, "/system/menu/delete-list"),
    MENU_CREATE("system.menu.create", HttpMethod.POST, "/system/menu/create"),
    SETTINGS_UPDATE("system.setting.update", HttpMethod.POST, "/system/setting/update"),
}

/**
 * Domain modules inject this service and use their own stable, non-user-supplied action keys.
 * The effect and append must use the same DbContext. Never put remote I/O inside this transaction.
 */
class OperationAudit internal constructor(private val ctx: NetonContext, private val db: DbContext, private val logs: LogLogic) {
    private val actions = SystemAuditAction.entries.associate { (it.method to it.route) to it.key }.toMutableMap()

    /** Register a product-owned admin route before context freeze; use the unmounted template. */
    fun register(method: HttpMethod, routePattern: String, actionKey: String) {
        check(!ctx.isFrozen) { "Audit registration is closed" }
        require(routePattern.startsWith('/') && actionKey.length <= 96 && actionKey.matches(ACTION_KEY))
        require((method to routePattern) !in actions) { "Duplicate audit route: $method $routePattern" }
        actions[method to routePattern] = actionKey
    }

    internal fun action(endpoint: RouteEndpoint): String? = actions[endpoint.method to endpoint.routePattern]

    suspend fun <T> commit(
        http: HttpContext,
        actionKey: String,
        targetId: Long?,
        effect: suspend () -> T,
    ): T = commitWithTarget(http, actionKey, { targetId }, effect)

    /** For creates, obtain the identifier from the result before committing the new resource. */
    suspend fun commitCreated(http: HttpContext, actionKey: String, effect: suspend () -> Long): Long =
        commitWithTarget(http, actionKey, { it }, effect)

    private suspend fun <T> commitWithTarget(
        http: HttpContext,
        actionKey: String,
        target: (T) -> Long?,
        effect: suspend () -> T,
    ): T {
        val actor = (http.getAttribute(SecurityAttributes.IDENTITY) as? RealmIdentity)
            ?.takeIf { it.realm == AdminTokenRealm.NAME } ?: error("Operation audit requires an authenticated administrator")
        require(actionKey.length <= 96 && actionKey.matches(ACTION_KEY)) { "Invalid audit action key" }
        val invocationId = http.getAttribute(RouteLifecycleAttributes.INVOCATION_ID) as? String
            ?: error("Operation audit requires the route lifecycle observer")
        val endpoint = http.getAttribute(RouteLifecycleAttributes.ENDPOINT) as? RouteEndpoint
            ?: error("Operation audit requires matched route metadata")
        check(endpoint.group == AdminTokenRealm.NAME && action(endpoint) == actionKey) {
            "Dangerous operation is not registered for this admin route"
        }
        return db.transaction {
            val result = effect()
            logs.recordOperateLog(OperateLog(
                userId = actor.userId.value.toLong(), module = actionKey.substringBefore('.').take(64),
                name = actionKey.take(64), operateType = OperationKind.of(endpoint.method, endpoint.routePattern).code,
                requestMethod = endpoint.method.name, requestUrl = endpoint.pattern.take(512),
                userIp = http.request.clientAddress.take(64),
                invocationId = invocationId, recordKind = "COMMIT", outcome = "COMMITTED",
                actionKey = actionKey, targetId = target(result), highRisk = 1,
            ))
            result
        }
    }

    internal companion object {
        private val ACTION_KEY = Regex("[a-z][a-z0-9-]*(\\.[a-z0-9-]+){1,7}")
    }
}

internal suspend fun <T> HttpContext.auditCommit(
    action: SystemAuditAction, targetId: Long?, effect: suspend () -> T,
): T = checkNotNull(getApplicationContext()).get(OperationAudit::class).commit(this, action.key, targetId, effect)

internal suspend fun HttpContext.auditCreated(action: SystemAuditAction, effect: suspend () -> Long): Long =
    checkNotNull(getApplicationContext()).get(OperationAudit::class).commitCreated(this, action.key, effect)

internal class AuditWorker(
    private val scope: AuditScope,
    private val logger: Logger,
    private val action: (RouteEndpoint) -> String?,
    private val write: suspend (OperateLog) -> Unit,
) : RouteCompletionObserver, NetonLifecycle {
    private val queue = Channel<OperateLog>(256)
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var worker: Job? = null

    override fun observe(completion: RouteCompletion) {
        val entry = attempt(scope, completion, action(completion.endpoint)) ?: return
        if (queue.trySend(entry).isFailure) logger.warn("audit.operation.queue_rejected")
    }

    override suspend fun start() {
        worker = workerScope.launch {
            for (entry in queue) {
                try {
                    write(entry)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    logger.warn("audit.operation.write_failed", mapOf("invocationId" to entry.invocationId.orEmpty()))
                }
            }
        }
    }

    override suspend fun stop() {
        queue.close()
        try {
            if (withTimeoutOrNull(5_000) { worker?.join(); true } != true) logger.warn("audit.operation.drain_timeout")
        } finally {
            workerScope.cancel()
        }
    }

    companion object {
        fun attempt(scope: AuditScope, c: RouteCompletion, action: String?): OperateLog? {
            if (c.endpoint.group != AdminTokenRealm.NAME) return null
            val route = c.endpoint.routePattern
            val kind = OperationKind.of(c.endpoint.method, route)
            if (action == null && when (scope) {
                AuditScope.OFF -> true
                AuditScope.DELETE -> kind != OperationKind.DELETE
                AuditScope.UPDATE -> kind != OperationKind.UPDATE
                AuditScope.WRITE -> kind == OperationKind.READ || kind == OperationKind.OTHER
                AuditScope.ALL -> false
            }) return null
            return OperateLog(
                userId = c.actorId?.toLongOrNull(),
                module = route.trimStart('/').substringBefore('/').take(64),
                name = (action ?: kind.name).take(64), operateType = kind.code,
                requestMethod = c.endpoint.method.name, requestUrl = c.endpoint.pattern.take(512),
                userIp = c.clientAddress.take(64), duration = c.durationMillis.coerceAtMost(Int.MAX_VALUE.toLong()),
                resultCode = c.errorCode ?: 0, createdAt = Clock.System.now().toEpochMilliseconds(),
                invocationId = c.invocationId, recordKind = "HTTP", outcome = c.result.name,
                httpStatus = c.httpStatus, actionKey = action, highRisk = if (action != null) 1 else 0,
            )
        }
    }
}

internal fun installOperationAudit(ctx: NetonContext, logger: Logger, scopeOverride: AuditScope? = null): AuditWorker {
    val config = ConfigLoader.loadApplicationConfig("config", ConfigLoader.resolveEnvironment(ctx.args), ctx.args)
    val scope = scopeOverride ?: AuditScope.parse(ConfigLoader.getString(config, "audit.operations"))
    val logs = ctx.get(LogLogic::class)
    val audit = OperationAudit(ctx, ctx.get(DbContext::class), logs)
    ctx.bind(OperationAudit::class, audit)
    val worker = AuditWorker(scope, logger, audit::action) { logs.recordOperateLog(it) }
    ctx.routeLifecycle().observe("system.operation-audit", worker, RouteSelector(group = AdminTokenRealm.NAME))
    ctx.lifecycle.register("system-operation-audit", worker)
    return worker
}

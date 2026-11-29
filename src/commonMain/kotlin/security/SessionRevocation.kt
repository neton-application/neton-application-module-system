package security

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import neton.redis.RedisClient
import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * 会话级吊销与刷新令牌单次使用（spec application/identity-realm §4、评审 R04）。
 *
 * - 单会话退出：把 `ssn` 记为已吊销，保留到该会话最长的令牌过期为止。用户级的「全端退出」由各域的
 *   会话版本负责（管理员 `system_user_sessions`、账号 `session_version`），那份在数据库里，不依赖 Redis。
 * - 刷新令牌只能换一次：每张 refresh 的 `jti` 首次使用时登记。[CONCURRENT_WINDOW_SECONDS] 内再次使用
 *   视为客户端并发刷新：拒绝重复兑换但不吊销会话。超过窗口的重复兑换仍按重放处理。
 *
 * 无 Redis 时不能证明单次兑换，刷新失败；注销可按调用方策略退回到用户级会话版本。
 */
class SessionRevocation(private val redis: RedisClient?, private val idleSeconds: Long = 0) {
    init {
        require(idleSeconds == 0L || idleSeconds in 4..86_400) { "Sliding session idle seconds must be 0 or between 4 and 86400" }
        require(idleSeconds == 0L || redis != null) { "Sliding sessions require the existing Redis session authority" }
    }
    // Runtime subscriptions only. Redis and account generations remain authoritative.
    private data class ObservedLogin(val realm: String, val subject: Long, val session: String, val generation: Long)
    private val observersLock = Mutex()
    private val observers = mutableMapOf<ObservedLogin, MutableSet<() -> Unit>>()

    internal suspend fun watch(realm: String, subject: Long, session: String, generation: Long, invalidate: () -> Unit): suspend () -> Unit {
        val key = ObservedLogin(realm, subject, session, generation)
        observersLock.withLock { observers.getOrPut(key) { mutableSetOf() }.add(invalidate) }
        return {
            observersLock.withLock {
                observers[key]?.let { if (it.remove(invalidate) && it.isEmpty()) observers.remove(key) }
            }
        }
    }

    suspend fun notifyAccountRevoked(realm: String, subject: Long, generation: Long) = withContext(NonCancellable) {
        try {
            // Fence an already-sent Redis command even if its SQL-lock owner was cancelled.
            redis?.let { store ->
                val advanced = store.evalToLong(
                    """
                    local floor = tonumber(redis.call('GET', KEYS[1]) or '0')
                    local next = tonumber(ARGV[1])
                    if next > floor then redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2]) end
                    return 1
                    """.trimIndent(), listOf(generationKey(realm, subject)), listOf(generation.toString(), GENERATION_RETENTION_SECONDS.toString()),
                )
                if (advanced != 1L) unavailable()
            }
        } finally {
            publish(realm) { it.subject == subject && it.generation < generation }
        }
    }

    private suspend fun publish(realm: String, matches: (ObservedLogin) -> Boolean) = withContext(NonCancellable) {
        val notify = observersLock.withLock {
            val matching = mutableListOf<() -> Unit>()
            val entries = observers.iterator()
            while (entries.hasNext()) {
                val (key, callbacks) = entries.next()
                if (key.realm == realm && matches(key)) {
                    entries.remove()
                    matching.addAll(callbacks)
                }
            }
            matching
        }
        notify.forEach { it() }
    }

    enum class RefreshUse { FIRST, REUSED, INVALID }

    val available: Boolean get() = redis != null

    /** Only a real login can create an active record. Refresh and activity never create one. */
    suspend fun openSlidingSession(realm: String, sessionId: String, lifetimeSeconds: Long): Long? {
        if (idleSeconds == 0L) return null
        val absolute = Clock.System.now().epochSeconds + lifetimeSeconds
        val result = authority().evalToLong(
            """
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local cap = tonumber(ARGV[1])
            if now >= cap then return 0 end
            local deadline = math.min(cap, now + tonumber(ARGV[2]))
            if redis.call('SET', KEYS[1], 'idle:' .. string.format('%.0f', deadline), 'NX', 'PXAT', cap) then return 1 end
            return 0
            """.trimIndent(), listOf(revokedKey(realm, sessionId)), listOf((absolute * 1000).toString(), (idleSeconds * 1000).toString()),
        )
        if (result != 1L) unavailable()
        return absolute
    }

    /** Millisecond deadline, or null for an expired, revoked, or missing managed login. */
    suspend fun idleDeadline(realm: String, sessionId: String, absolute: Long, credential: Long): Long? =
        updateIdle(realm, sessionId, absolute, credential, null, 0)

    suspend fun touchIdle(realm: String, subject: Long, generation: Long, sessionId: String, absolute: Long, credential: Long): Long? =
        updateIdle(realm, sessionId, absolute, credential, subject, generation)

    private suspend fun updateIdle(realm: String, sessionId: String, absolute: Long, credential: Long, subject: Long?, generation: Long): Long? {
        val result = authority().evalToLong(
            activeIdleScript + """

            local interval = tonumber(ARGV[3])
            if interval > 0 and deadline < cap then
                local floor = tonumber(redis.call('GET', KEYS[2]) or '0')
                if tonumber(ARGV[4]) < floor then return 0 end
                local nextDeadline = math.min(cap, now + interval)
                if nextDeadline > deadline then
                    redis.call('SET', KEYS[1], 'idle:' .. string.format('%.0f', nextDeadline), 'XX', 'KEEPTTL')
                    deadline = nextDeadline
                end
            end
            return deadline
            """.trimIndent(), listOfNotNull(revokedKey(realm, sessionId), subject?.let { generationKey(realm, it) }),
            listOf((absolute * 1000).toString(), (credential * 1000).toString(),
                (if (subject != null) idleSeconds * 1000 else 0).toString(), generation.toString()),
        ) ?: unavailable()
        return result.takeIf { it > 0 }
    }

    val slidingEnabled: Boolean get() = idleSeconds > 0

    suspend fun revokeSession(realm: String, sessionId: String, ttlSeconds: Long) {
        val r = redis ?: return
        r.set(revokedKey(realm, sessionId), "1", ttl = ttlSeconds.coerceAtLeast(1).seconds)
        publish(realm) { it.session == sessionId }
    }

    /** Only the first caller installs the authoritative marker and may count this session. */
    suspend fun revokeSessionIfActive(realm: String, sessionId: String, ttlSeconds: Long): Boolean {
        val r = redis ?: throw HttpException(NetonErrorCode.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE")
        val installed = r.evalToLong(
            """
            if redis.call('GET', KEYS[1]) == '1' then return 0 end
            redis.call('SET', KEYS[1], '1', 'EX', ARGV[1])
            return 1
            """.trimIndent(), listOf(revokedKey(realm, sessionId)), listOf(ttlSeconds.coerceAtLeast(1).toString()),
        ) ?: unavailable()
        publish(realm) { it.session == sessionId }
        return installed == 1L
    }

    suspend fun isRevoked(realm: String, sessionId: String): Boolean =
        redis?.getValue(revokedKey(realm, sessionId)) == "1"

    suspend fun claimRefresh(realm: String, jti: String, ttlSeconds: Long, nowSeconds: Long,
                             sessionId: String? = null, absolute: Long? = null, credential: Long = 0): RefreshUse {
        val r = redis ?: throw HttpException(NetonErrorCode.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE")
        val script = (if (absolute != null) activeIdleScript else "") + """
            if #KEYS == 2 and redis.call('GET', KEYS[1]) == '1' then return 0 end
            local key = KEYS[#KEYS]
            local n = #ARGV
            local ok = redis.call('SET', key, ARGV[n-2], 'NX', 'EX', ARGV[n-1])
            if ok then return 1 end
            local first = tonumber(redis.call('GET', key) or ARGV[n-2])
            if tonumber(ARGV[n-2]) - first <= tonumber(ARGV[n]) then return 2 end
            return 3
        """.trimIndent()
        return when (r.evalToLong(
            script,
            listOfNotNull(sessionId?.let { revokedKey(realm, it) }, "auth:refresh:used:$realm:$jti"),
            (absolute?.let { listOf((it * 1000).toString(), (credential * 1000).toString()) } ?: emptyList()) +
                listOf(nowSeconds.toString(), ttlSeconds.coerceAtLeast(1).toString(), CONCURRENT_WINDOW_SECONDS.toString()),
        )) {
            0L -> RefreshUse.INVALID
            1L -> RefreshUse.FIRST
            2L -> throw HttpException(NetonErrorCode.OPERATION_CONFLICT, "OPERATION_CONFLICT")
            3L -> RefreshUse.REUSED
            else -> throw HttpException(NetonErrorCode.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE")
        }
    }

    private fun revokedKey(realm: String, sessionId: String) = "auth:session:revoked:$realm:$sessionId"
    private fun generationKey(realm: String, subject: Long) = "auth:session:generation:$realm:$subject"
    private fun authority(): RedisClient = redis ?: unavailable()
    private fun unavailable(): Nothing = throw HttpException(NetonErrorCode.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE")

    companion object {
        const val SESSION_CLAIM = "ssn"
        const val ABSOLUTE_CLAIM = "login_exp"
        const val TOKEN_ID_CLAIM = "jti"
        const val CONCURRENT_WINDOW_SECONDS = 30L
        // Longer than the longest supported absolute login lifetime plus clock leeway.
        private const val GENERATION_RETENTION_SECONDS = 31_536_060L

        private val activeIdleScript = """
            local value = redis.call('GET', KEYS[1]) or ''
            local deadline = tonumber(string.match(value, '^idle:(%d+)$'))
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local cap = tonumber(ARGV[1])
            if not deadline or now >= deadline or now >= cap or now >= tonumber(ARGV[2]) then return 0 end
        """.trimIndent() + "\n"

        /** 128 位随机 id，十六进制。 */
        fun newId(): String = Random.Default.nextBytes(16).joinToString("") {
            (it.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    }
}

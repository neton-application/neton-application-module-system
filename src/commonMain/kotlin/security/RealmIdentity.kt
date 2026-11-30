package security

import neton.security.identity.Identity
import neton.security.identity.UserId
import neton.security.jwt.VerifiedJwtToken
import neton.websocket.WebSocketLogin
import neton.websocket.WebSocketLoginStatus
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * 认证后的请求身份，额外带上所属身份域和会话 id，退出接口据此只吊销当前会话。
 */
data class RealmIdentity(
    override val userId: UserId,
    override val roles: Set<String>,
    override val permissions: Set<String>,
    val realm: String,
    /** 令牌的 `ssn` 声明；同一次登录签出的 access/refresh 共用，刷新后保持不变。 */
    val sessionId: String?,
) : Identity {
    internal var socketLogin: WebSocketLogin? = null
        private set

    /** Called on the newly authenticated identity before publication to the request. */
    fun bindSocketLogin(token: VerifiedJwtToken, revocation: SessionRevocation?, generation: Long,
                        touchManaged: (suspend () -> Long?)? = null, stillAuthorized: suspend () -> Boolean): RealmIdentity {
        val session = sessionId ?: return this
        val expiration = token.claimString("exp")?.toLongOrNull()?.let(Instant::fromEpochSeconds) ?: return this
        val absolute = token.claimString(SessionRevocation.ABSOLUTE_CLAIM)?.toLongOrNull()
        socketLogin = object : WebSocketLogin {
            override val credentialExpiresAt = expiration
            override val absoluteExpiresAt = absolute?.let(Instant::fromEpochSeconds) ?: expiration
            override val sliding = absolute != null && revocation?.slidingEnabled == true && touchManaged != null

            override suspend fun watchInvalidation(invalidate: () -> Unit): (suspend () -> Unit)? =
                revocation?.watch(realm, userId.value.toLong(), session, generation, invalidate)

            override suspend fun check(initial: Boolean): WebSocketLoginStatus? {
                val start = Clock.System.now()
                if (expiration <= start || !stillAuthorized()) return null
                val idle = if (absolute == null) expiration else {
                    val deadline = revocation?.idleDeadline(realm, session, absolute, expiration.epochSeconds) ?: return null
                    Instant.fromEpochMilliseconds(deadline)
                }
                return status(start, idle)
            }

            override suspend fun touch(): WebSocketLoginStatus? {
                val start = Clock.System.now()
                val deadline = touchManaged?.invoke() ?: return null
                return status(start, Instant.fromEpochMilliseconds(deadline))
            }

            private fun status(start: Instant, idle: Instant): WebSocketLoginStatus? {
                return socketLoginStatus(start, idle, absoluteExpiresAt)
            }
        }
        return this
    }
}

// The generic runtime applies the fixed access credential deadline independently.
internal fun socketLoginStatus(checkedAt: Instant, idle: Instant, absolute: Instant): WebSocketLoginStatus? {
    val remaining = minOf(absolute, idle) - checkedAt
    return if (remaining > Duration.ZERO) WebSocketLoginStatus(remaining, Duration.ZERO, idle) else null
}

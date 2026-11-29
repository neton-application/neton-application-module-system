package security

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import neton.core.component.NetonContext
import neton.core.http.HttpContext
import neton.core.interfaces.Identity
import neton.core.interfaces.PostAuthenticationHandler
import neton.core.interfaces.RequestContext
import neton.logging.Logger
import neton.security.identity.AuthenticationException
import neton.security.jwt.JwtAuthenticator
import config.SessionCookie
import kotlin.time.Clock

/**
 * Cookie 会话滑动续期（框架挂点 [PostAuthenticationHandler] 的 system 实现）。
 *
 * 后台页面（admincp）只在 HttpOnly Cookie 里持有 access 令牌，前端不接触 token、
 * 也从不走 refresh-token 接口——令牌一过绝对有效期，WebSocket 握手就会永久 401。
 * 这里让「带着仍然有效的会话 cookie 的任何请求」顺带给它续命：
 *
 * - 只认 **cookie 来源** 的认证：请求显式带了 [headerName]（移动端 / BFF / 服务间）一律跳过，
 *   那些客户端自己管令牌生命周期（refresh 单次使用，见 AuthLogic.refreshToken）。
 * - 只续 **本应用签发的 access 令牌**：`realm` + `type=access` 双 claim 齐全且本密钥验签通过才算，
 *   外部统一令牌（RS256/JWKS）用我们的密钥验不过，天然落空。
 * - 阈值：剩余有效期不足 [accessTtlSeconds] 的一半才重签——正常浏览每分钟几个请求，
 *   一半阈值把重签频率压到每小时至多一次（默认 2h TTL），代价可忽略。
 * - 重签保留 realm/ssn/sv/mfa_* 等全部业务 claim，只轮换 jti（旧令牌若被吊销，续出来的
 *   沿用同 ssn 同样被吊销——续期不能洗白死会话）、刷新 iat/exp。
 *
 * WebSocket 升级握手不续期；连接使用握手认证时的原凭据期限。
 */
class CookieSessionRenewal(
    private val ctx: NetonContext,
    private val jwt: JwtAuthenticator,
    private val cookieName: String,
    private val headerName: String,
    private val accessTtlSeconds: Long,
    private val log: Logger?,
) : PostAuthenticationHandler {

    override suspend fun onAuthenticated(context: HttpContext, identity: Identity, requestContext: RequestContext) {
        try {
            if (isWebSocketUpgrade(requestContext.headers)) return
            if (requestContext.headers.keys.any { it.equals(headerName, ignoreCase = true) }) return
            val cookieHeader = requestContext.headers.entries
                .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value ?: return
            val raw = SessionCookie.read(cookieHeader, cookieName) ?: return
            val verified = try { jwt.verifyToken(raw) } catch (_: AuthenticationException) { return }

            val claims = verified.claims
            if (verified.claimString(TokenRealm.CLAIM) == null) return
            if (verified.claimString(TokenRealm.TYPE_CLAIM) != TokenRealm.TYPE_ACCESS) return
            if (verified.claimString(SessionRevocation.ABSOLUTE_CLAIM) != null) return
            val remaining = (claims["exp"] as? JsonPrimitive)?.content?.toLongOrNull()
                ?.minus(Clock.System.now().toEpochMilliseconds() / 1000) ?: return
            if (remaining <= 0 || remaining * 2 >= accessTtlSeconds) return

            val fresh = jwt.createToken(
                verified.identity.userId,
                roles = stringSet(claims["roles"]),
                permissions = stringSet(claims["perms"]),
                expiresInSeconds = accessTtlSeconds,
                extraClaims = preservedClaims(claims) +
                    mapOf(SessionRevocation.TOKEN_ID_CLAIM to SessionRevocation.newId()),
            )
            SessionCookie.issue(ctx, context, fresh, accessTtlSeconds)
            log?.info(
                "security.session.renewed",
                mapOf("realm" to verified.claimString(TokenRealm.CLAIM), "userId" to verified.identity.userId.value.toString()),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 续期是增益路径：绝不让它拦住已认证的请求，但失败要留痕，不然「为什么没续」无从查起。
            log?.warn("security.session.renewal_failed", mapOf("error" to (e.message ?: e::class.simpleName.orEmpty())))
        }
    }

    private fun preservedClaims(claims: Map<String, JsonElement>): Map<String, Any> =
        claims.entries
            .filter { (name, _) -> name !in RESIGNED }
            .associate { (name, value) ->
                val primitive = value as? JsonPrimitive ?: return@associate name to value.toString()
                name to when {
                    primitive.isString -> primitive.content
                    else -> primitive.content.toLongOrNull()
                        ?: primitive.content.toBooleanStrictOrNull()
                        ?: primitive.content
                }
            }

    private fun stringSet(element: JsonElement?): Set<String> =
        (element as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }?.toSet() ?: emptySet()

    companion object {
        /** 重签时由 createToken 重新给出、或按新 jti 换掉的 claim，其余业务 claim 原样带走。 */
        private val RESIGNED = setOf("sub", "iat", "exp", "roles", "perms", SessionRevocation.TOKEN_ID_CLAIM)
    }
}

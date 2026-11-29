package config

import neton.core.component.NetonContext
import neton.core.config.ConfigLoader
import neton.core.config.ConfigOverrides
import neton.core.config.getEnv
import neton.security.jwt.JwtAuthenticator

private const val APP_CONFIG_PATH = "config"
private const val JWT_SECRET_PATH = "security.jwt.secretKey"
private const val JWT_HEADER_NAME_PATH = "security.jwt.headerName"
private const val JWT_TOKEN_PREFIX_PATH = "security.jwt.tokenPrefix"
private const val JWT_ACCESS_EXPIRES_PATH = "security.jwt.access_expires_seconds"
private const val SUPER_ADMIN_CODES_PATH = "security.super_admin_codes"
private val DEFAULT_SUPER_ADMIN_CODES = setOf("super_admin")

data class JwtRuntimeConfig(
    val secretKey: String,
    val headerName: String,
    val tokenPrefix: String,
    /**
     * access 令牌有效期（秒），`security.jwt.access_expires_seconds`，默认 7200。
     * 登录签发与 cookie 滑动续期共用这一个值：续期阈值（剩余不足一半）也由此推导。
     * 调小它是给测试留的后门——短 TTL 才能真实验证续期链路，别拿假断言当通过。
     */
    val accessExpiresSeconds: Long = logic.AuthLogic.ACCESS_TOKEN_EXPIRES
)

fun loadJwtRuntimeConfig(ctx: NetonContext): JwtRuntimeConfig {
    val appConfig = ConfigLoader.loadApplicationConfig(
        configPath = APP_CONFIG_PATH,
        environment = ConfigLoader.resolveEnvironment(ctx.args),
        args = ctx.args
    )

    val secretKey = requireUsableJwtSecret(ConfigLoader.getString(appConfig, JWT_SECRET_PATH))

    val headerName = ConfigLoader.getString(appConfig, JWT_HEADER_NAME_PATH)?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: "Authorization"

    val tokenPrefix = ConfigLoader.getString(appConfig, JWT_TOKEN_PREFIX_PATH)?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: "Bearer "

    val accessExpiresSeconds =
        if (ConfigLoader.hasConfig(appConfig, JWT_ACCESS_EXPIRES_PATH)) {
            ConfigLoader.getInt(appConfig, JWT_ACCESS_EXPIRES_PATH).toLong().also {
                require(it >= 30) { "$JWT_ACCESS_EXPIRES_PATH must be >= 30 seconds, got $it" }
            }
        } else logic.AuthLogic.ACCESS_TOKEN_EXPIRES

    return JwtRuntimeConfig(
        secretKey = secretKey,
        headerName = headerName,
        tokenPrefix = tokenPrefix,
        accessExpiresSeconds = accessExpiresSeconds,
    )
}

fun loadSessionIdleSeconds(ctx: NetonContext): Long {
    val config = ConfigLoader.loadApplicationConfig(APP_CONFIG_PATH, ConfigLoader.resolveEnvironment(ctx.args), ctx.args)
    val key = "security.session.idle_seconds"
    return if (ConfigLoader.hasConfig(config, key)) ConfigLoader.getInt(config, key).toLong() else 0
}

/**
 * JWT 签名密钥的启动校验（评审 R03）。
 *
 * 仓库里的配置示例只放占位值，真实密钥必须由环境变量 [JWT_SECRET_ENV] 注入。占位值本身是
 * 公开的，拿它签名等于谁都能伪造令牌，所以**任何环境**下检测到占位值或过短的密钥都拒绝启动，
 * 而不是只在「生产」拒绝 —— 环境名默认就是 dev，靠它区分会让漏配的生产照样带病启动。
 */
internal fun requireUsableJwtSecret(raw: String?): String {
    val secret = raw?.trim().orEmpty()
    check(secret.isNotEmpty()) { "JWT secret is not configured. Set $JWT_SECRET_ENV." }
    check(!secret.contains("REPLACE_ME", ignoreCase = true)) {
        "JWT secret is still the placeholder from the sample config. Set $JWT_SECRET_ENV to a random value of at least $MIN_JWT_SECRET_LENGTH characters."
    }
    check(secret.length >= MIN_JWT_SECRET_LENGTH) {
        "JWT secret is too short (${secret.length} characters). Use at least $MIN_JWT_SECRET_LENGTH random characters in $JWT_SECRET_ENV."
    }
    return secret
}

/** 与框架配置覆盖规则一致：`NETON_` 前缀，`__` 表示一级。 */
const val JWT_SECRET_ENV = "NETON_SECURITY__JWT__SECRETKEY"

/** HS256 的密钥至少要有哈希输出那么长（32 字节）。 */
const val MIN_JWT_SECRET_LENGTH = 32

fun buildJwtAuthenticator(ctx: NetonContext): JwtAuthenticator {
    val runtimeConfig = loadJwtRuntimeConfig(ctx)
    return JwtAuthenticator(
        secretKey = runtimeConfig.secretKey,
        headerName = runtimeConfig.headerName,
        tokenPrefix = runtimeConfig.tokenPrefix
    )
}

/**
 * 加载超级管理员角色 code 集合（rbac-spec §7）。
 *
 * 配置：`security.super_admin_codes = ["super_admin"]`
 *   - 未配置：返回默认 `["super_admin"]`
 *   - 空数组：返回空集合 —— 明确意味着**禁用超级管理员判定**（rbac-spec §7.4）
 *   - 类型错误（非字符串数组）：抛出，启动 fail-fast
 */
fun loadSuperAdminCodes(ctx: NetonContext): Set<String> {
    val appConfig = ConfigLoader.loadApplicationConfig(
        configPath = APP_CONFIG_PATH,
        environment = ConfigLoader.resolveEnvironment(ctx.args),
        args = ctx.args
    )
    val raw = ConfigLoader.getConfigValue(appConfig, SUPER_ADMIN_CODES_PATH)
        ?: return DEFAULT_SUPER_ADMIN_CODES

    val list = raw as? List<*>
        ?: throw IllegalStateException(
            "$SUPER_ADMIN_CODES_PATH must be an array of strings, got: ${raw::class.simpleName}"
        )

    return list.map {
        (it as? String)?.trim()
            ?: throw IllegalStateException(
                "$SUPER_ADMIN_CODES_PATH must contain only strings, got: ${it?.let { v -> v::class.simpleName } ?: "null"}"
            )
    }.filter { it.isNotEmpty() }.toSet()
}

/**
 * 验证码发送策略（`[security.verification]`）。
 *
 * - `simulate`：只存不发（模拟通道，spec auth-abuse-protection §5.2），仅供本地联调与 E2E；
 *   只有显式声明运行环境为 dev / local / test 时才允许打开，否则启动失败，见 [requireSimulationAllowed]。
 * - `resend_cooldown_seconds`：同一接收方两次发码的最短间隔，默认 60。
 * - `daily_limit_per_recipient`：同一接收方每天最多发码次数，默认 10。
 * - `daily_limit_global`：每个通道全站每天最多发码条数，0（默认）= 不限；生产建议按短信预算设置。
 */
fun loadVerificationSettings(ctx: NetonContext): logic.VerificationCodeService.Settings {
    val appConfig = ConfigLoader.loadApplicationConfig(
        configPath = APP_CONFIG_PATH,
        environment = ConfigLoader.resolveEnvironment(ctx.args),
        args = ctx.args
    )
    val defaults = logic.VerificationCodeService.Settings()
    fun long(path: String, fallback: Long): Long =
        if (ConfigLoader.hasConfig(appConfig, path)) ConfigLoader.getInt(appConfig, path).toLong() else fallback
    val simulate = ConfigLoader.hasConfig(appConfig, "security.verification.simulate") &&
        ConfigLoader.getBoolean(appConfig, "security.verification.simulate")
    requireSimulationAllowed(simulate, explicitEnvironment(ctx.args))
    return logic.VerificationCodeService.Settings(
        simulate = simulate,
        resendCooldownSeconds = long("security.verification.resend_cooldown_seconds", defaults.resendCooldownSeconds),
        dailyLimitPerRecipient = long("security.verification.daily_limit_per_recipient", defaults.dailyLimitPerRecipient),
        dailyLimitGlobal = long("security.verification.daily_limit_global", defaults.dailyLimitGlobal),
    )
}

/** 允许打开验证码模拟通道的运行环境（大小写不敏感）。 */
val SIMULATION_ENVIRONMENTS = setOf("dev", "local", "test")

/**
 * 显式声明的运行环境：CLI `--env=`，或 `NETON_ENV` / `ENV` / `NODE_ENV`（与 [ConfigLoader.resolveEnvironment] 同源同优先级）。
 * 都没给时返回 null —— 框架这时默认按 `dev` 运行，但那也是生产机忘配 `NETON_ENV` 时的样子，不能当作「开发环境」。
 */
fun explicitEnvironment(args: Array<String>): String? {
    val fromCli = (ConfigOverrides.cliToOverrides(args)["env"] as? String)?.trim()
    if (!fromCli.isNullOrEmpty()) return fromCli
    return listOf("NETON_ENV", "ENV", "NODE_ENV").firstNotNullOfOrNull { getEnv(it)?.trim()?.takeIf { v -> v.isNotEmpty() } }
}

/**
 * 模拟通道的环境闸（spec auth-abuse-protection §5.2）：`simulate = true` 只在显式声明的 dev / local / test 环境放行，
 * 其他一律 fail-fast —— 生产误开时宁可起不来，也不能带着「验证码不投递、码进日志、可被后台读出」的配置上线。
 */
fun requireSimulationAllowed(simulate: Boolean, explicitEnvironment: String?) {
    if (!simulate) return
    val env = explicitEnvironment?.trim()?.lowercase()
    check(env != null) {
        "security.verification.simulate = true requires an explicitly declared development environment. " +
            "Set NETON_ENV=dev (or --env=dev / local / test); never enable simulation in production."
    }
    check(env in SIMULATION_ENVIRONMENTS) {
        "security.verification.simulate = true is not allowed in environment '$env'. " +
            "Verification simulation is only permitted in ${SIMULATION_ENVIRONMENTS.joinToString("/")}; remove it from this deployment."
    }
}

/**
 * 发行版的数据库支持矩阵（评审 R17）：**只支持 PostgreSQL**。
 *
 * 各模块的迁移脚本只有 `sql/postgresql/`，MFA、会话版本等也用到 PostgreSQL 的
 * `ON CONFLICT` / `FOR UPDATE`。配成别的驱动时表根本建不出来，不能让它带着残缺的表启动，
 * 所以在 system 初始化时直接拒绝，并说清楚原因。
 */
fun requireSupportedDatabase(ctx: NetonContext) {
    val config = ConfigLoader.loadModuleConfig(
        moduleName = "database",
        configPath = APP_CONFIG_PATH,
        environment = ConfigLoader.resolveEnvironment(ctx.args),
        args = ctx.args,
    ) ?: return
    @Suppress("UNCHECKED_CAST")
    val driver = ((config["default"] as? Map<String, Any?>)?.get("driver") as? String)?.trim()?.uppercase() ?: return
    check(driver == "POSTGRESQL") {
        "Unsupported database driver '$driver'. This distribution supports PostgreSQL only: module migrations " +
            "exist only for PostgreSQL and security features rely on its locking semantics. Set [default] driver = \"POSTGRESQL\" in database.conf."
    }
}

package setting

/**
 * system 模块自己的全局配置定义（SYSTEM_CONFIG_SPEC）。
 *
 * 站点品牌：用户端页面左上角、登录页、页脚与浏览器标题里的产品名；
 * 人机验证：开关、公开站点 key 与需要验证的动作（spec auth-abuse-protection §6.1）。
 * 供应商 secret 不在这里 —— 配置表后台可读，secret 只从环境变量 `NETON_CAPTCHA_SECRET` 来。
 * 放在 system 而不是某个前端仓里写死，是为了让运营在后台「配置管理」里改名即生效，
 * 不用重新构建前端。匿名读取走 [controller.admin.setting.SitePublicController]。
 */
object SystemSettingKeys {

    const val CATEGORY = "system"

    val SITE_NAME: SettingDefinition<String> = SettingDefinition.string(
        category = CATEGORY,
        key = "system.site.name",
        default = "Neton",
        name = "站点名称",
        description = "用户端左上角、登录/注册页与浏览器标题里显示的产品名，最多 32 个字符。",
        maxLength = 32,
    )

    val SITE_TAGLINE: SettingDefinition<String> = SettingDefinition.string(
        category = CATEGORY,
        key = "system.site.tagline",
        default = "",
        name = "站点副标题",
        description = "显示在站点名称下方的一行小字（如 API GATEWAY），留空则不显示，最多 32 个字符。",
        allowBlank = true,
        maxLength = 32,
    )

    val SITE_LOCALE: SettingDefinition<String> = SettingDefinition.string(
        category = CATEGORY,
        key = "system.site.locale",
        default = "zh-CN",
        name = "站点语言",
        description = "全站默认语言，所有端（管理后台与用户端）统一跟随这里的选择：zh-CN 简体中文、en-US 英文。"
            + "写错的语言代码会被忽略并回退 zh-CN；个别用户在浏览器里手动切换的语言只影响其自己。",
        maxLength = 10,
    )

    val CAPTCHA_ENABLED: SettingDefinition<Boolean> = SettingDefinition.boolean(
        category = CATEGORY,
        key = "system.security.captcha.enabled",
        default = false,
        name = "人机验证",
        description = "打开后，下面列出的动作要先通过 Cloudflare Turnstile 验证。需同时配置站点 key 与服务端环境变量 NETON_CAPTCHA_SECRET，" +
            "缺 secret 时这些动作一律拒绝（不会静默放行）。",
    )

    val CAPTCHA_SITE_KEY: SettingDefinition<String> = SettingDefinition.string(
        category = CATEGORY,
        key = "system.security.captcha.site_key",
        default = "",
        name = "人机验证站点 key",
        description = "Turnstile 后台给出的 site key（公开值，会下发给浏览器）。",
        allowBlank = true,
        maxLength = 128,
    )

    val CAPTCHA_ACTIONS: SettingDefinition<String> = SettingDefinition.string(
        category = CATEGORY,
        key = "system.security.captcha.actions",
        default = "register,send_code",
        name = "需要人机验证的动作",
        description = "逗号分隔：register 注册、send_code 匿名发送短信/邮件验证码、login 用户登录、admin_login 管理员登录。",
        allowBlank = true,
        maxLength = 128,
    )

    /**
     * 是否开放用户端自助注册。
     *
     * 关闭后，所有自助注册路径（用户名注册、短信/邮箱验证码登录时的自动注册）一律拒绝，
     * 返回 REGISTER_MODE_DISABLED；只有后台/组织 provisioning 建号（不走注册漏斗）不受影响。
     * 默认开启：面向 C 端自然用户的产品需要自助注册；而 console 这类「成员由组织开通」
     * 的内部系统会关掉它（SPEC organization-integration §7.6）。
     */
    val REGISTER_ENABLED: SettingDefinition<Boolean> = SettingDefinition.boolean(
        category = CATEGORY,
        key = "system.account.register_enabled",
        default = true,
        name = "开放注册",
        description = "关闭后用户端不能再自助注册（含验证码登录自动注册），只有后台/组织开通的账号能登录。",
    )

    val definitions: List<SettingDefinition<*>> = listOf(SITE_NAME, SITE_TAGLINE, SITE_LOCALE, CAPTCHA_ENABLED, CAPTCHA_SITE_KEY, CAPTCHA_ACTIONS, REGISTER_ENABLED)
}

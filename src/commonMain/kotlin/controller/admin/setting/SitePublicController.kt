package controller.admin.setting

import kotlinx.serialization.Serializable
import logic.SystemSettingLogic
import neton.core.annotations.AllowAnonymous
import neton.core.annotations.Controller
import neton.core.annotations.Get
import setting.SystemSettingKeys

@Serializable
data class SitePublicVO(
    val name: String,
    val tagline: String,
    val locale: String,
    val captcha: logic.CaptchaPublicVO,
    val registrationEnabled: Boolean,
)

/**
 * 站点品牌的匿名读取：登录页在登录之前就要显示产品名，所以不能要求身份。
 * 只暴露 [SystemSettingKeys] 里明确属于「对外展示」的项，不是通用的配置读取口——
 * 别的配置可能是内部开关，不该匿名可读。
 *
 * 人机验证的公开部分（供应商、站点 key、需要验证的动作）也从这里下发：登录、注册页渲染前就要知道。
 * `registrationEnabled` 同理：登录页据此决定是否渲染「注册」入口（SPEC organization-integration §7.6）。
 */
@Controller("/system/site")
@AllowAnonymous
class SitePublicController(
    private val configLogic: SystemSettingLogic,
    private val captcha: logic.CaptchaService,
) {

    @Get("/public")
    suspend fun public(): SitePublicVO = SitePublicVO(
        name = configLogic.get(SystemSettingKeys.SITE_NAME),
        tagline = configLogic.get(SystemSettingKeys.SITE_TAGLINE),
        locale = configLogic.get(SystemSettingKeys.SITE_LOCALE),
        captcha = captcha.publicConfig(),
        registrationEnabled = configLogic.get(SystemSettingKeys.REGISTER_ENABLED),
    )
}

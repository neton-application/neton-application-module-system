package controller.admin.user

import controller.admin.user.dto.ProfileUpdatePasswordRequest
import controller.admin.user.dto.ProfileUpdateRequest
import controller.admin.user.dto.UserVO
import logic.UserLogic
import neton.core.annotations.*
import audit.SystemAuditAction
import audit.auditCommit
import neton.core.interfaces.Identity
import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import neton.core.http.HttpContext
import contract.core.LanguageReaderRegistry
import contract.core.attachRequestLanguage

/**
 * 当前登录者自己的资料与密码。不挂 @Permission：任何后台账号都能管自己，
 * 所以这里绝不能接受能越权的字段（见 [ProfileUpdateRequest]）。
 */
@Controller("/system/user/profile")
class UserProfileController(
    private val userLogic: UserLogic,
    private val languages: LanguageReaderRegistry,
) {

    @Get("/get")
    suspend fun get(identity: Identity, http: HttpContext): UserVO {
        val userId = identity.id.toLong()
        val user = userLogic.getById(userId)
        val language = http.attachRequestLanguage(languages, identity, "admin")?.languageOrNull()
        return user.copy(effectiveLanguage = language?.tag)
    }

    @Put("/update")
    suspend fun update(identity: Identity, @Body request: ProfileUpdateRequest,
        @Header("X-Neton-Preference-Subject") expectedSubject: String? = null) {
        requireProfileSubject(identity.id, expectedSubject)
        userLogic.updateProfile(identity.id.toLong(), request)
    }

    @Put("/update-password")
    suspend fun updatePassword(identity: Identity, @Body request: ProfileUpdatePasswordRequest, http: HttpContext) {
        val id = identity.id.toLong()
        http.auditCommit(SystemAuditAction.PASSWORD_CHANGE, id) { userLogic.changeOwnPassword(id, request.oldPassword, request.newPassword) }
    }
}

/** Optional interaction precondition, never an identity source. Authentication still owns the subject. */
internal fun requireProfileSubject(authenticatedId: String, expectedSubject: String?) {
    if (expectedSubject != null && expectedSubject != authenticatedId) {
        throw HttpException(NetonErrorCode.OPERATION_CONFLICT, "PREFERENCE_SUBJECT_CHANGED")
    }
}

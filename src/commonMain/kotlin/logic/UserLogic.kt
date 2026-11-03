package logic

import neton.core.http.NetonErrorCode
import neton.core.http.HttpException
import dto.PageResponse
import controller.admin.role.dto.RoleVO
import controller.admin.user.dto.CreateUserRequest
import controller.admin.user.dto.ProfileUpdateRequest
import controller.admin.user.dto.UpdateUserRequest
import controller.admin.user.dto.UserVO
import controller.admin.user.dto.UserWithRolesVO
import model.Role
import model.User
import model.UserRole
import table.RoleTable
import table.UserRoleTable
import table.UserTable
import neton.core.http.BadRequestException
import neton.core.http.NotFoundException
import neton.logging.Logger
import neton.database.dsl.*
import neton.security.password.PasswordHasher


@neton.core.annotations.Logic(logger = "logic.user")
class UserLogic(
    private val log: Logger,
    private val adminSessions: AdminSessionLogic,
) {

    suspend fun page(
        page: Int,
        size: Int,
        username: String? = null,
        status: Int? = null,
        mobile: String? = null
    ): PageResponse<UserVO> {
        val result = UserTable.query {
            where {
                and(
                    whenNotBlank(username) { User::username like "%$it%" },
                    whenPresent(status) { User::status eq it },
                    whenNotBlank(mobile) { User::mobile like "%$it%" }
                )
            }
            orderBy(User::id.desc())
        }.page(page, size)

        val items = result.items.map { it.toVO() }
        return PageResponse(
            list = items,
            total = result.total,
            page = page,
            size = size,
            totalPages = ((result.total + size - 1) / size).toInt()
        )
    }

    suspend fun listAllSimple(): List<UserVO> {
        val users = UserTable.query {
            where {
                User::status eq 1
            }
            orderBy(User::id.asc())
        }.list()

        return users.map { it.toVO() }
    }

    suspend fun getById(id: Long): UserVO {
        val user = UserTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.USER_NOT_FOUND)
        return user.toVO()
    }

    suspend fun getUserWithRoles(id: Long): UserWithRolesVO {
        val user = UserTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.USER_NOT_FOUND)

        val userRoles = UserRoleTable.query {
            where { UserRole::userId eq id }
        }.list()

        val roleIds = userRoles.map { it.roleId }
        val roles = if (roleIds.isNotEmpty()) {
            RoleTable.query {
                where { Role::id `in` roleIds }
            }.list().map { role ->
                RoleVO(
                    id = role.id,
                    code = role.code,
                    name = role.name,
                    description = role.description,
                    status = role.status
                )
            }
        } else emptyList()

        return UserWithRolesVO(
            id = user.id,
            username = user.username,
            nickname = user.nickname,
            status = user.status,
            roles = roles,
            createdAt = user.createdAt,
            updatedAt = user.updatedAt
        )
    }

    suspend fun create(request: CreateUserRequest): Long {
        val existing = UserTable.oneWhere {
            User::username eq request.username
        }

        if (existing != null) {
            throw HttpException(NetonErrorCode.RESOURCE_ALREADY_EXISTS, SystemErrorCodes.USERNAME_EXISTS, SystemErrorCodes.field("username", SystemErrorCodes.USERNAME_EXISTS))
        }

        val user = User(
            username = request.username,
            passwordHash = PasswordHasher.hash(request.password),
            nickname = request.nickname,
            email = request.email,
            mobile = request.mobile,
            gender = request.gender,
            deptId = request.deptId ?: 0,
            remark = request.remark,
            status = request.status
        )
        return UserTable.insert(user).id
    }

    suspend fun update(request: UpdateUserRequest) {
        val existing = UserTable.get(request.id)
            ?: throw NotFoundException(SystemErrorCodes.USER_NOT_FOUND)

        val updated = existing.copy(
            nickname = request.nickname ?: existing.nickname,
            email = request.email ?: existing.email,
            mobile = request.mobile ?: existing.mobile,
            gender = request.gender ?: existing.gender,
            deptId = request.deptId ?: existing.deptId,
            remark = request.remark ?: existing.remark,
            status = request.status ?: existing.status
        )
        UserTable.update(updated)
    }

    suspend fun delete(id: Long) {
        UserTable.destroy(id)
    }

    suspend fun updatePassword(id: Long, newPassword: String) {
        val user = UserTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.USER_NOT_FOUND)

        UserTable.update(user.copy(passwordHash = PasswordHasher.hash(newPassword)))
        // 管理员重置了别人的密码：那个人已登录的会话全部作废（评审 R04）。
        adminSessions.revokeAll(id)
    }

    /** 本人改资料：只动展示类字段，部门、状态、角色一律不经这里。 */
    suspend fun updateProfile(id: Long, request: ProfileUpdateRequest) {
        val existing = UserTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.USER_NOT_FOUND)
        UserTable.update(
            existing.copy(
                nickname = request.nickname ?: existing.nickname,
                email = request.email ?: existing.email,
                mobile = request.mobile ?: existing.mobile,
                gender = request.gender ?: existing.gender,
                locale = request.locale ?: existing.locale,
            )
        )
    }

    /** 本人改密码：先验旧密码。管理员重置别人的密码走 [updatePassword]，不需要旧密码。 */
    suspend fun changeOwnPassword(id: Long, oldPassword: String, newPassword: String) {
        val user = UserTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.USER_NOT_FOUND)
        if (!PasswordHasher.verify(oldPassword, user.passwordHash).verified) {
            throw BadRequestException(SystemErrorCodes.OLD_PASSWORD_INCORRECT, SystemErrorCodes.field("oldPassword", SystemErrorCodes.OLD_PASSWORD_INCORRECT))
        }
        if (oldPassword == newPassword) {
            throw BadRequestException(SystemErrorCodes.NEW_PASSWORD_SAME_AS_OLD, SystemErrorCodes.field("newPassword", SystemErrorCodes.NEW_PASSWORD_SAME_AS_OLD))
        }
        UserTable.update(user.copy(passwordHash = PasswordHasher.hash(newPassword)))
        // 本人改密：其他设备上的会话全部作废，当前会话也要重新登录 —— 改密往往正是因为怀疑被盗用。
        adminSessions.revokeAll(id)
    }

    suspend fun updateStatus(id: Long, status: Int) {
        val user = UserTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.USER_NOT_FOUND)

        UserTable.update(user.copy(status = status))
    }

    private fun User.toVO() = UserVO(
        id = id,
        username = username,
        nickname = nickname,
        email = email,
        mobile = mobile,
        avatar = avatar,
        gender = gender,
        deptId = deptId,
        remark = remark,
        locale = locale,
        status = status,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}

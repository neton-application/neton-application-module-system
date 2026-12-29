package logic

import controller.admin.menu.dto.MenuVO
import controller.admin.auth.dto.PermissionInfoVO
import controller.admin.auth.dto.UserInfoVO
import controller.admin.role.dto.RoleVO
import model.Menu
import model.Role
import model.RoleMenu
import model.UserRole
import security.SuperAdminEvaluator
import security.AdminAuthorization
import security.resolveAdminAuthorization
import table.MenuTable
import table.RoleMenuTable
import table.RoleTable
import table.UserRoleTable
import table.UserTable
import neton.core.http.NotFoundException
import neton.logging.Logger
import neton.database.api.DbContext
import neton.database.dsl.*

class PermissionLogic(
    private val log: Logger,
    private val superAdminEvaluator: SuperAdminEvaluator,
    private val db: DbContext,
    private val adminSessions: AdminSessionLogic? = null,
) {

    /**
     * 仅解析用户权限集（登录/刷新时写进 JWT 用），不建菜单树。
     * super_admin → 通配 `*:*:*`；普通角色 → 其 role_menu 对应的 `menu.permission`。
     * 这样 @Permission 请求时能从 token 里的 identity.permissions 精确判定（P0 granular RBAC）。
     */
    suspend fun resolvePermissions(userId: Long): Set<String> = resolveAuthorization(userId).permissions

    suspend fun resolveAuthorization(userId: Long): AdminAuthorization {
        val roleIds = UserRoleTable.query {
            where { UserRole::userId eq userId }
        }.list().map { it.roleId }
        val roles = if (roleIds.isEmpty()) emptyList() else RoleTable.query {
            where { Role::id `in` roleIds }
        }.list()
        return resolveAdminAuthorization(roles, superAdminEvaluator) { enabledRoleIds ->
            val menuIds = RoleMenuTable.query {
                where { RoleMenu::roleId `in` enabledRoleIds.toList() }
            }.list().map { it.menuId }
            if (menuIds.isEmpty()) emptySet() else MenuTable.query {
                where { and(Menu::id `in` menuIds, Menu::status eq 1) }
            }.list().filter(MenuAvailability::allows).mapNotNull { it.permission?.takeIf { p -> p.isNotBlank() } }.toSet()
        }
    }

    suspend fun getPermissionInfo(userId: Long): PermissionInfoVO {
        // Get user info
        val user = UserTable.get(userId) ?: throw NotFoundException(SystemErrorCodes.USER_NOT_FOUND)
        val userInfoVO = UserInfoVO(
            userId = user.id.toString(),
            username = user.username,
            nickname = user.nickname,
            avatar = user.avatar ?: ""
        )

        // Get user roles
        val userRoles = UserRoleTable.query {
            where { UserRole::userId eq userId }
        }.list()

        val roleIds = userRoles.map { it.roleId }
        val roles = if (roleIds.isNotEmpty()) {
            RoleTable.query {
                where { Role::id `in` roleIds }
            }.list().filter { it.status == 1 }
        } else emptyList()

        val roleCodes = roles.map { it.code }
        val isSuperAdmin = superAdminEvaluator.isSuperAdmin(roleCodes.toSet())

        // super_admin: return all menus and wildcard permission
        if (isSuperAdmin) {
            val allMenus = MenuTable.query {
                where { Menu::status eq 1 }
                orderBy(Menu::sort.asc())
            }.list().filter(MenuAvailability::allows)

            val menuTree = buildMenuTree(allMenus, 0)

            return PermissionInfoVO(
                user = userInfoVO,
                roles = roleCodes,
                permissions = listOf("*:*:*"),
                menus = menuTree
            )
        }

        // Normal role: get menus via role_menu mapping
        val permissions = mutableListOf<String>()
        val menuIds = mutableSetOf<Long>()

        val enabledRoleIds = roles.map { it.id }
        if (enabledRoleIds.isNotEmpty()) {
            val roleMenus = RoleMenuTable.query {
                where { RoleMenu::roleId `in` enabledRoleIds }
            }.list()

            val allMenuIds = roleMenus.map { it.menuId }
            if (allMenuIds.isNotEmpty()) {
                val menus = MenuTable.query {
                    where {
                        and(
                            Menu::id `in` allMenuIds,
                            Menu::status eq 1
                        )
                    }
                }.list().filter(MenuAvailability::allows)

                menus.forEach { menu ->
                    menuIds.add(menu.id)
                    val permission = menu.permission
                    if (!permission.isNullOrBlank() && permission !in permissions) {
                        permissions.add(permission)
                    }
                }
            }
        }

        // Build menu tree
        val allMenus = if (menuIds.isNotEmpty()) {
            MenuTable.query {
                where {
                    and(
                        Menu::id `in` menuIds.toList(),
                        Menu::status eq 1
                    )
                }
                orderBy(Menu::sort.asc())
            }.list().filter(MenuAvailability::allows)
        } else {
            emptyList()
        }

        val menuTree = buildMenuTree(allMenus, 0)

        return PermissionInfoVO(
            user = userInfoVO,
            roles = roleCodes,
            permissions = permissions,
            menus = menuTree
        )
    }

    suspend fun listRoleMenus(roleId: Long): List<Long> {
        val roleMenus = RoleMenuTable.query {
            where { RoleMenu::roleId eq roleId }
        }.list()

        val ids = roleMenus.map { it.menuId }
        if (ids.isEmpty()) return emptyList()
        return MenuTable.query { where { Menu::id `in` ids } }.list()
            .filter(MenuAvailability::allows).map { it.id }
    }

    suspend fun assignRoleMenu(roleId: Long, menuIds: List<Long>) {
        RoleTable.get(roleId)
            ?: throw NotFoundException(SystemErrorCodes.ROLE_NOT_FOUND)

        // Remove existing mappings + insert new mappings in a single transaction
        db.transaction {
            replaceAvailableRoleMenus(roleId, menuIds)
            checkNotNull(adminSessions).bumpAuthorization()
        }
        log.info("Assigned ${menuIds.size} menus to role $roleId")
    }

    suspend fun listUserRoles(userId: Long): List<Long> {
        val userRoles = UserRoleTable.query {
            where { UserRole::userId eq userId }
        }.list()

        return userRoles.map { it.roleId }
    }

    suspend fun assignUserRole(userId: Long, roleIds: List<Long>) {
        // Remove existing mappings + insert new mappings in a single transaction
        db.transaction {
            val existing = UserRoleTable.query {
                where { UserRole::userId eq userId }
            }.list()
            existing.forEach { UserRoleTable.destroy(it.id) }

            roleIds.forEach { roleId ->
                UserRoleTable.insert(UserRole(userId = userId, roleId = roleId))
            }
            checkNotNull(adminSessions).bumpAuthorization()
        }
        log.info("Assigned ${roleIds.size} roles to user $userId")
    }

    private fun buildMenuTree(menus: List<Menu>, parentId: Long): List<MenuVO> {
        return menus
            .filter { it.parentId == parentId && it.type != 3 }
            .map { menu ->
                val children = buildMenuTree(menus, menu.id)
                MenuVO(
                    id = menu.id,
                    name = menu.name,
                    permission = menu.permission,
                    type = menu.type,
                    parentId = menu.parentId,
                    path = menu.path,
                    component = menu.component,
                    icon = menu.icon,
                    sort = menu.sort,
                    status = menu.status,
                    visible = menu.visible,
                    keepAlive = true,
                    children = children.ifEmpty { null }
                )
            }
    }
}

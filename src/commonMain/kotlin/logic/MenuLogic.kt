package logic

import neton.core.http.NetonErrorCode
import neton.core.http.HttpException
import controller.admin.menu.dto.MenuVO
import model.Menu
import table.MenuTable
import neton.core.http.BadRequestException
import neton.core.http.NotFoundException
import neton.logging.Logger
import neton.database.dsl.*


@neton.core.annotations.Logic(logger = "logic.menu")
class MenuLogic(
    private val log: Logger,
    private val adminSessions: AdminSessionLogic,
) {

    suspend fun listFlat(): List<MenuVO> {
        val menus = MenuTable.query {
            orderBy(Menu::sort.asc())
        }.list().filter(MenuAvailability::allows)

        return menus.map { it.toVO(children = null) }
    }

    suspend fun listTree(): List<MenuVO> {
        val menus = MenuTable.query {
            orderBy(Menu::sort.asc())
        }.list().filter(MenuAvailability::allows)

        return buildTree(menus, 0)
    }

    suspend fun listAllSimple(): List<MenuVO> {
        val menus = MenuTable.query {
            where {
                Menu::status eq 1
            }
            orderBy(Menu::sort.asc())
        }.list().filter(MenuAvailability::allows)

        return menus.map { it.toVO(children = null) }
    }

    suspend fun getById(id: Long): MenuVO {
        val menu = MenuTable.get(id)?.takeIf(MenuAvailability::allows)
            ?: throw NotFoundException(SystemErrorCodes.MENU_NOT_FOUND)
        return menu.toVO(children = null)
    }

    suspend fun create(menu: Menu): Long {
        if (!MenuAvailability.allows(menu)) throw NotFoundException(SystemErrorCodes.MENU_NOT_FOUND)
        return MenuTable.insert(menu).id
    }

    suspend fun update(menu: Menu) {
        val existing = MenuTable.get(menu.id)?.takeIf(MenuAvailability::allows)
            ?: throw NotFoundException(SystemErrorCodes.MENU_NOT_FOUND)

        if (!MenuAvailability.allows(menu)) throw NotFoundException(SystemErrorCodes.MENU_NOT_FOUND)
        if (menu.parentId == menu.id) {
            throw BadRequestException(SystemErrorCodes.MENU_PARENT_SELF, SystemErrorCodes.field("parentId", SystemErrorCodes.MENU_PARENT_SELF))
        }

        // 全列 update：请求构造的 Menu 不带时间戳，必须保留原行 created_at/updated_at，
        // 否则写 null 触发 23502 非空约束（menu/update 500 的根因）。
        adminSessions.mutateAuthorization { MenuTable.update(menu.copy(createdAt = existing.createdAt, updatedAt = existing.updatedAt)) }
    }

    suspend fun delete(id: Long) {
        getById(id) // Reject deletion of a disabled catalog entry before checking children.
        val children = MenuTable.query {
            where { Menu::parentId eq id }
        }.list()

        if (children.isNotEmpty()) {
            throw HttpException(NetonErrorCode.OPERATION_CONFLICT, SystemErrorCodes.MENU_HAS_CHILDREN)
        }

        adminSessions.mutateAuthorization { MenuTable.destroy(id) }
    }

    private fun buildTree(menus: List<Menu>, parentId: Long): List<MenuVO> {
        return menus
            .filter { it.parentId == parentId }
            .map { menu ->
                val children = buildTree(menus, menu.id)
                menu.toVO(children = children.ifEmpty { null })
            }
    }

    private fun Menu.toVO(children: List<MenuVO>?) = MenuVO(
        id = id,
        name = name,
        permission = permission,
        type = type,
        parentId = parentId,
        path = path,
        component = component,
        icon = icon,
        sort = sort,
        status = status,
        visible = visible,
        keepAlive = true,
        children = children
    )
}

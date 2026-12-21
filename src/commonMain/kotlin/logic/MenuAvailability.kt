package logic

import model.Menu
import model.RoleMenu
import neton.core.http.NotFoundException
import neton.database.dsl.*
import table.MenuTable
import table.RoleMenuTable

/** Modules install their policies during bootstrap, before serving requests.
 * Disabled grants stay stored so editing an unrelated role cannot erase them. */
object MenuAvailability {
    private val filters = mutableMapOf<String, (Menu) -> Boolean>()

    fun register(module: String, filter: (Menu) -> Boolean) {
        filters[module] = filter
    }

    fun allows(menu: Menu): Boolean = filters.values.all { it(menu) }
}

/** Caller holds the transaction. Both grant endpoints must enforce the same policy. */
internal suspend fun replaceAvailableRoleMenus(roleId: Long, menuIds: List<Long>) {
    val existing = RoleMenuTable.query {
        where { RoleMenu::roleId eq roleId }
    }.list()
    val ids = (existing.map { it.menuId } + menuIds).distinct()
    val allowed = if (ids.isEmpty()) emptySet() else MenuTable.query {
        where { Menu::id `in` ids }
    }.list().filter(MenuAvailability::allows).map { it.id }.toSet()
    if (!allowed.containsAll(menuIds)) throw NotFoundException(SystemErrorCodes.MENU_NOT_FOUND)
    existing.filter { it.menuId in allowed }.forEach { RoleMenuTable.destroy(it.id) }

    menuIds.distinct().forEach { menuId ->
        RoleMenuTable.insert(RoleMenu(roleId = roleId, menuId = menuId))
    }
}

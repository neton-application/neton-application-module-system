package logic

/** System-owned fragments for a caller's atomic receipt + inbox CTE.
 * RECIPIENTS requires a bound permission. INSERT expects user, code, name, content and timestamps.
 */
object NotificationStatements {
    const val RECIPIENTS = """
          SELECT DISTINCT u.id FROM system_users u
          JOIN system_user_roles ur ON ur.user_id=u.id
          JOIN system_roles r ON r.id=ur.role_id
          JOIN system_role_menus rm ON rm.role_id=r.id
          JOIN system_menus m ON m.id=rm.menu_id
          WHERE u.status=1 AND u.deleted=0 AND r.status=1 AND m.status=1
            AND m.permission=:permission
    """
    const val INSERT = "INSERT INTO system_notify_messages(user_id,template_code,template_nickname,template_content,created_at,updated_at)"
}

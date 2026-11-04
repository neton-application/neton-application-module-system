package logic

import contract.core.UserLanguage
import contract.core.UserLanguageReader
import table.UserTable

/**
 * The admin realm's language reader. `system_users` belongs to module-system, so this is the only
 * place that resolves an admin subject's stored UI locale into a [UserLanguage]; the account module
 * must not read this table, and this module must not reach into the account preference table.
 *
 * [UserLanguage.of] normalizes the stored BCP 47 tag (an explicit script beats a region alias); an
 * empty or malformed locale yields null, which the caller turns into its site default (spec §3.3) -
 * this reader never invents a language.
 *
 * Kept as a single factory so the component [init.SystemRuntimeBootstrap] registers under
 * realm="admin" and its database test exercise the exact same resolution path used in production.
 */
fun adminLanguageReader(): UserLanguageReader = UserLanguageReader { userId ->
    UserLanguage.of(UserTable.get(userId)?.locale)
}

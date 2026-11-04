@file:OptIn(neton.core.annotations.InternalNetonApi::class)

package logic

import contract.core.LanguageReaderRegistry
import contract.core.UserLanguage
import contract.core.UserLanguageReader
import init.generated.SystemMigrationResources
import kotlinx.coroutines.runBlocking
import model.User
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import neton.database.dbContext
import neton.database.migration.MigrationCommand
import neton.database.migration.MigrationConfig
import neton.database.migration.MigrationEngine
import neton.database.migration.MigrationResult
import neton.core.module.MigrationDialect
import table.UserTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * Real, disposable-database verification of the admin language reader that
 * [init.SystemRuntimeBootstrap] registers under realm="admin":
 *  - the reader resolves the stored `system_users.locale` BCP 47 tag through the same production
 *    factory the bootstrap wires (explicit script beats region);
 *  - an empty / unknown locale yields null (the caller falls back to the site default, never a
 *    language this reader invents);
 *  - resolution is realm-scoped: the reader answers only for "admin", and a second subject id that
 *    collides with it in another realm is served by that realm's own reader, never by system_users.
 *
 * Requires `SYSTEM_I18N_DB_URI` (a localhost PostgreSQL role with CREATEDB); skipped when unset.
 */
class AdminLanguageReaderDbTest {

    private fun withDb(block: suspend (DbContext) -> Unit) {
        val adminUri = getEnv("SYSTEM_I18N_DB_URI")?.takeIf { it.isNotBlank() } ?: run {
            println("AdminLanguageReaderDbTest skipped: SYSTEM_I18N_DB_URI not set")
            return
        }
        val info = DatabaseConfig(DatabaseDriver.POSTGRESQL, adminUri).parseUri() as neton.database.config.PostgresUriInfo
        require(info.host == "127.0.0.1" || info.host == "localhost") {
            "admin i18n integration test only creates disposable databases on a local PostgreSQL"
        }
        val tempDb = "syslang_" + neton.security.random.SecureRandom.hex(6)
        val tempUri = withDatabaseName(adminUri, tempDb)
        onDatabase(adminUri) { it.execute("CREATE DATABASE $tempDb") }
        try {
            onDatabase(tempUri) { db ->
                val engine = MigrationEngine(db, MigrationConfig(dialect = MigrationDialect.POSTGRESQL))
                when (val r = engine.run(MigrationCommand.UP, SystemMigrationResources.sources)) {
                    is MigrationResult.Up -> if (!r.ok) fail("migration failed at ${r.failedAt}")
                    else -> fail("unexpected migration result: $r")
                }
                block(db)
            }
        } finally {
            onDatabase(adminUri) {
                it.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = :d AND pid <> pg_backend_pid()", mapOf("d" to tempDb))
                it.execute("DROP DATABASE IF EXISTS $tempDb")
            }
        }
    }

    private fun withDatabaseName(uri: String, database: String): String {
        val queryStart = uri.indexOf('?').let { if (it < 0) uri.length else it }
        val base = uri.substring(0, queryStart)
        return base.substring(0, base.lastIndexOf('/') + 1) + database + uri.substring(queryStart)
    }

    private fun onDatabase(uri: String, block: suspend (DbContext) -> Unit) {
        SqlxDatabase.initialize(DatabaseConfig(driver = DatabaseDriver.POSTGRESQL, uri = uri))
        try {
            runBlocking { block(dbContext()) }
        } finally {
            runBlocking { SqlxDatabase.close() }
        }
    }

    // Mirror UserLogic.create exactly: id 0 = database-assigned, capture the generated key (a hand-set
    // id would be ignored by the auto-id insert, so the read-back would then miss the row).
    private suspend fun insertAdmin(locale: String): Long =
        UserTable.insert(
            User(id = 0L, username = "lang-" + neton.security.random.SecureRandom.hex(6), nickname = "i18n probe", passwordHash = "fixture-hash", locale = locale)
        ).id

    @Test
    fun `reader resolves the stored admin locale through the production factory`() = withDb {
        val reader = adminLanguageReader()

        assertEquals(UserLanguage.EN, reader.language(insertAdmin("en-US")))

        // Explicit script beats a region alias (zh-Hant -> Traditional, zh-Hans-HK -> Simplified).
        assertEquals(UserLanguage.ZH_TW, reader.language(insertAdmin("zh-Hant")))
        assertEquals(UserLanguage.ZH_CN, reader.language(insertAdmin("zh-Hans-HK")))

        // Empty locale (never chosen) and an unknown subject both yield null - the reader invents no language.
        assertNull(reader.language(insertAdmin("")))
        assertNull(reader.language(9_999_999L))
    }

    @Test
    fun `admin reader is registered and resolved only for the admin realm`() = withDb {
        val id = insertAdmin("en-US")

        // Assemble the registry the way the two bootstraps do at runtime: system registers the real
        // admin reader for "admin"; a stand-in account reader owns "account" for the SAME numeric id.
        val registry = LanguageReaderRegistry()
        registry.register("admin", adminLanguageReader())
        registry.register("account", UserLanguageReader { UserLanguage.ZH_TW })

        // realm="admin" reads system_users through the real reader; realm="account" never touches it.
        assertEquals(UserLanguage.EN, registry.contextFor("admin", id).languageOrNull())
        assertEquals(UserLanguage.ZH_TW, registry.contextFor("account", id).languageOrNull())

        // An unregistered realm resolves to null - no reader is silently reused across domains.
        assertNull(registry.contextFor("member", id).languageOrNull())
    }
}

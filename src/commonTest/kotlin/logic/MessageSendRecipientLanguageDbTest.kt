@file:OptIn(neton.core.annotations.InternalNetonApi::class)

package logic

import contract.core.LanguageReaderRegistry
import contract.core.UserLanguage
import contract.core.UserLanguageReader
import init.generated.SystemMigrationResources
import kotlinx.coroutines.runBlocking
import logic.provider.MessageProvider
import model.MessageChannel
import model.MessageLog
import model.MessageTemplate
import model.User
import neton.core.config.getEnv
import neton.database.dsl.*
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
import neton.logging.Fields
import neton.logging.Logger
import table.MessageChannelTable
import table.MessageLogTable
import table.MessageTemplateTable
import table.UserTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Real, disposable-database end-to-end of the i18n recipient-notification consumer (spec §1, §4, §10 step 3):
 * a message is rendered in the **recipient's** language, chosen through the realm registry - the realm comes
 * from the recipient's server-side subject type (userType), never a request parameter - and the delivery record
 * stores the language it actually rendered in (a self-describing snapshot a resend can replay).
 *
 *   - an English admin subject (system_users.locale = en-US) gets the English template row;
 *   - a recipient with no stored preference, or one whose language has no template row, falls back to the site
 *     default row (the Chinese publishing text) - "English operator, Chinese recipient gets Chinese";
 *   - the SAME numeric subject id resolves through different realms (admin vs a member's account reader) to
 *     different template languages, proving the consumer never crosses domains.
 *
 * Requires `SYSTEM_I18N_DB_URI` (a localhost PostgreSQL role with CREATEDB); skipped when unset.
 */
class MessageSendRecipientLanguageDbTest {

    private object Quiet : Logger {
        override fun trace(msg: String, fields: Fields) {}
        override fun debug(msg: String, fields: Fields) {}
        override fun info(msg: String, fields: Fields) {}
        override fun warn(msg: String, fields: Fields, cause: Throwable?) {}
        override fun error(msg: String, fields: Fields, cause: Throwable?) {}
    }

    private class Capturing : MessageProvider {
        override val type: String = "test-email"
        var last: String? = null
        override suspend fun send(receiver: String, content: String, config: String): Boolean {
            last = content
            return true
        }
    }

    private fun withDb(block: suspend (DbContext) -> Unit) {
        val adminUri = getEnv("SYSTEM_I18N_DB_URI")?.takeIf { it.isNotBlank() } ?: run {
            println("MessageSendRecipientLanguageDbTest skipped: SYSTEM_I18N_DB_URI not set")
            return
        }
        val info = DatabaseConfig(DatabaseDriver.POSTGRESQL, adminUri).parseUri() as neton.database.config.PostgresUriInfo
        require(info.host == "127.0.0.1" || info.host == "localhost") {
            "recipient-notification integration test only creates disposable databases on a local PostgreSQL"
        }
        val tempDb = "sysmsg_" + neton.security.random.SecureRandom.hex(6)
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

    @Test
    fun `notification follows the recipient language and records the snapshot language`() = withDb {
        // Channel the templates point at, plus a capturing provider so the send is observable without SMTP.
        val channelId = MessageChannelTable.insert(
            MessageChannel(name = "test email", code = "sys-mail-" + neton.security.random.SecureRandom.hex(4), type = "email", status = 1)
        ).id
        MessageTemplateTable.insert(MessageTemplate(name = "welcome default", code = "welcome", content = "你好 {{name}}", language = "", channelId = channelId))
        MessageTemplateTable.insert(MessageTemplate(name = "welcome en", code = "welcome", content = "Hello {{name}}", language = "en", channelId = channelId))

        // The account realm's reader for this test: a member with the shared id prefers Chinese.
        val sharedId = insertAdmin("en-US") // an admin subject whose system_users.locale resolves to EN

        val registry = LanguageReaderRegistry()
        registry.register("admin", adminLanguageReader())
        registry.register("account", UserLanguageReader { if (it == sharedId) UserLanguage.ZH_CN else null })

        val channelLogic = MessageChannelLogic(Quiet, mapOf("email" to Capturing()))
        val send = MessageSendLogic(Quiet, channelLogic, MessageTemplateLogic(Quiet), registry)
        val capturing = channelLogic.getProvider("email") as Capturing

        // 1. Admin recipient (userType=1) -> admin reader reads system_users.locale = en-US -> English row.
        assertEquals(true, send.sendByTemplate("welcome", "a@b.c", mapOf("name" to "Ann"), userId = sharedId, userType = 1))
        assertEquals("Hello Ann", capturing.last)
        assertEquals("en", lastLogLanguage())

        // 2. Same numeric id, member recipient (userType=2) -> account reader -> Chinese preference ->
        //    no 'zh-CN' template row, so it falls back to the site default (Chinese) row. The operator being
        //    English never overrides the Chinese recipient: the notification follows the recipient.
        assertEquals(true, send.sendByTemplate("welcome", "a@b.c", mapOf("name" to "安"), userId = sharedId, userType = 2))
        assertEquals("你好 安", capturing.last)
        assertEquals("", lastLogLanguage())
    }

    private suspend fun insertAdmin(locale: String): Long =
        UserTable.insert(User(id = 0L, username = "lang-" + neton.security.random.SecureRandom.hex(6), nickname = "probe", passwordHash = "fixture-hash", locale = locale)).id

    private suspend fun lastLogLanguage(): String =
        MessageLogTable.query { orderBy(MessageLog::id.asc()) }.list().last().language
}

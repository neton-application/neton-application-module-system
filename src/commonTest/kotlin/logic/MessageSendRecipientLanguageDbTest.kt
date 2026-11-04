@file:OptIn(neton.core.annotations.InternalNetonApi::class)

package logic

import contract.core.LanguageReaderRegistry
import contract.core.UserLanguage
import contract.core.UserLanguageReader
import contract.core.attachRequestLanguage
import contract.core.requestLanguageOrNull
import init.generated.SystemMigrationResources
import kotlinx.coroutines.runBlocking
import logic.provider.MessageProvider
import model.MessageChannel
import model.MessageLog
import model.MessageTemplate
import model.User
import neton.core.config.getEnv
import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import neton.core.http.NotFoundException
import neton.core.http.HttpContext
import neton.core.http.HttpRequest
import neton.core.http.HttpResponse
import neton.core.http.HttpSession
import neton.core.interfaces.Identity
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
import security.AdminTokenRealm
import table.MessageChannelTable
import table.MessageLogTable
import table.MessageTemplateTable
import table.UserTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.fail

/**
 * Disposable-database tests for the i18n recipient-notification consumer (spec §1, §4) **as delivered in
 * module-system**. They prove, against a real PostgreSQL and the real admin reader:
 *
 *   - the recipient's language is chosen from the realm their server-side subject type maps to, and the realm
 *     is never taken from a request parameter;
 *   - an English admin subject (system_users.locale = en-US) renders the English template row, while the same
 *     numeric id routed through the member realm falls back to the site-default (Chinese) row when no zh-CN row
 *     exists - the notification follows the recipient, not the operator;
 *   - template selection is deterministic: exact match, then the site-default row, and a code with no default
 *     row renders nothing rather than a foreign language chosen by database row order;
 *   - (code, canonical-language) uniqueness on create and update, and admin-entered tags are normalized;
 *   - resend replays the stored snapshot verbatim and refuses a redacted one.
 *
 * Scope, stated honestly: the account-realm reader here is a **documented stand-in** for the account module's
 * own reader (module-system must not read account's preference table - it only names the realm). So this class
 * verifies the system send path plus the real admin reader; it is **not** a cross-domain HTTP end-to-end, does
 * not exercise an old-token-over-HTTP switch, and does not cover SSR. Those remain separate (see spec §10).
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

    @Test
    fun `template selection is deterministic - no default row means no random foreign language`() = withDb {
        val channelId = newChannel()
        MessageTemplateTable.insert(MessageTemplate(name = "w en", code = "onlyforeign", content = "Hello", language = "en", channelId = channelId))
        MessageTemplateTable.insert(MessageTemplate(name = "w ja", code = "onlyforeign", content = "Konnichiwa", language = "ja", channelId = channelId))
        val tl = MessageTemplateLogic(Quiet)
        // an exact recipient match wins regardless of the two rows' stored order
        assertEquals("en", tl.getByCode("onlyforeign", UserLanguage.EN)?.language)
        assertEquals("ja", tl.getByCode("onlyforeign", UserLanguage.JA)?.language)
        // a recipient language with no row, and no site-default row -> null (the misconfiguration surfaces),
        // never the old `rows.first()` behaviour of serving a random foreign language by database return order
        assertNull(tl.getByCode("onlyforeign", UserLanguage.ZH_CN))
        assertNull(tl.getByCode("onlyforeign", null))
    }

    @Test
    fun `create and update enforce code and canonical-language and normalize the tag`() = withDb {
        val channelId = newChannel()
        val tl = MessageTemplateLogic(Quiet)
        tl.create(MessageTemplate(name = "a", code = "dup", content = "one", language = "", channelId = channelId))
        // the same (code, default-tag) again is a conflict
        assertFailsWith<HttpException> { tl.create(MessageTemplate(name = "b", code = "dup", content = "two", language = "", channelId = channelId)) }
        // an admin-entered regional tag is normalized to the canonical the recipient matcher relies on (en-US -> en)
        val enId = tl.create(MessageTemplate(name = "c", code = "dup", content = "en", language = "en-US", channelId = channelId))
        assertEquals("en", MessageTemplateTable.get(enId)?.language)
        // an unsupported tag is rejected rather than silently stored in a language nothing would ever select
        assertFailsWith<HttpException> { tl.create(MessageTemplate(name = "x", code = "dup-x", content = "v", language = "xx-YY", channelId = channelId)) }
        // moving the en row onto the default language collides with the existing default row
        val enRow = MessageTemplateTable.get(enId)!!
        assertFailsWith<HttpException> { tl.update(enRow.copy(language = "")) }
    }

    @Test
    fun `resend replays the stored snapshot not the edited template`() = withDb {
        val channelId = newChannel()
        val capturing = Capturing()
        val tl = MessageTemplateLogic(Quiet)
        val send = MessageSendLogic(Quiet, MessageChannelLogic(Quiet, mapOf("email" to capturing)), tl, LanguageReaderRegistry())
        val tplId = MessageTemplateTable.insert(MessageTemplate(name = "welcome", code = "welcome", content = "Hello {{name}}", language = "", channelId = channelId)).id

        assertEquals(true, send.sendByTemplate("welcome", "a@b.c", mapOf("name" to "Ann")))
        assertEquals("Hello Ann", capturing.last)
        val logId = lastLogId()

        // the template is edited AFTER the original send
        MessageTemplateTable.update(MessageTemplateTable.get(tplId)!!.copy(content = "GOODBYE {{name}}"))

        capturing.last = null
        assertEquals(true, send.resend(logId))
        // byte-identical to the original: the stored content is replayed, the edited template is never re-read
        assertEquals("Hello Ann", capturing.last)
        assertEquals("", lastLogLanguage())   // the replayed delivery keeps the snapshot's own language
    }

    @Test
    fun `resend refuses a redacted snapshot`() = withDb {
        val channelId = newChannel()
        val capturing = Capturing()
        val send = MessageSendLogic(Quiet, MessageChannelLogic(Quiet, mapOf("email" to capturing)), MessageTemplateLogic(Quiet), LanguageReaderRegistry())
        // a verification-code delivery stores its content with the code masked, so the text is not the sendable text
        val logId = MessageLogTable.insert(MessageLog(channelId = channelId, receiver = "a@b.c", content = "code=" + MessageSendLogic.REDACTED, sendStatus = 0)).id

        val e = assertFailsWith<HttpException> { send.resend(logId) }
        assertEquals(NetonErrorCode.OPERATION_NOT_ALLOWED, e.code)
        assertNull(capturing.last)   // nothing was delivered
    }

    private suspend fun newChannel(): Long =
        MessageChannelTable.insert(MessageChannel(name = "test email", code = "sys-mail-" + neton.security.random.SecureRandom.hex(4), type = "email", status = 1)).id

    private suspend fun insertAdmin(locale: String): Long =
        UserTable.insert(User(id = 0L, username = "lang-" + neton.security.random.SecureRandom.hex(6), nickname = "probe", passwordHash = "fixture-hash", locale = locale)).id

    private suspend fun lastLogLanguage(): String =
        MessageLogTable.query { orderBy(MessageLog::id.asc()) }.list().last().language

    private suspend fun lastLogId(): Long =
        MessageLogTable.query { orderBy(MessageLog::id.asc()) }.list().last().id

    /**
     * The system-module request-attach seam, exercised with the **real** admin reader over the DB: an
     * authenticated request builds its language context from the identity's id (never a request parameter), and
     * the value is read per request through the reader - not baked into a token - so a saved locale change is
     * seen by the next request, and a different subject id on the same realm resolves independently. (The HTTP
     * entry that invokes attach on every request is product-assembly wiring; there is no framework post-auth
     * hook yet, so the seam is proven here at the HttpContext/Identity level. SSR remains separate.)
     */
    @Test
    fun `a request attaches the admin's stored language and re-reads it per request`() = withDb {
        val registry = LanguageReaderRegistry().apply { register(AdminTokenRealm.NAME, adminLanguageReader()) }
        val id = insertAdmin("en-US")

        val requestA = ctx()
        val attached = requestA.attachRequestLanguage(registry, identity(id.toString()), AdminTokenRealm.NAME)
        assertNotNull(attached)                                       // the subject id is taken from the identity
        assertEquals(UserLanguage.EN, requestA.requestLanguageOrNull()!!.language())

        // the operator saves a new locale; a FRESH request must re-read it (language is not baked into the token)
        UserTable.update(UserTable.get(id)!!.copy(locale = "ja"))
        val requestB = ctx()
        assertEquals(UserLanguage.JA, requestB.attachRequestLanguage(registry, identity(id.toString()), AdminTokenRealm.NAME)!!.language())

        // same-path identity change: a different subject id on the same realm resolves independently, no leakage
        val other = insertAdmin("zh-Hant")
        val requestC = ctx()
        assertEquals(UserLanguage.ZH_TW, requestC.attachRequestLanguage(registry, identity(other.toString()), AdminTokenRealm.NAME)!!.language())
    }

    private fun ctx() = object : HttpContext {
        override val traceId = "test"
        override val attributes = mutableMapOf<String, Any>()
        override val request: HttpRequest get() = error("unused")
        override val response: HttpResponse get() = error("unused")
        override val session: HttpSession get() = error("unused")
    }

    private fun identity(id: String) = object : Identity {
        override val id = id
        override val roles = emptySet<String>()
        override val permissions = emptySet<String>()
    }
}

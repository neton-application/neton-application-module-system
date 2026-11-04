package logic

import neton.core.http.NetonErrorCode
import neton.core.http.HttpException
import model.MessageChannel
import model.MessageLog
import contract.core.LanguageReaderRegistry
import contract.core.UserLanguage
import security.AdminTokenRealm
import table.MessageChannelTable
import table.MessageLogTable
import neton.core.http.NotFoundException
import neton.logging.Logger
import neton.database.dsl.*

import kotlin.time.Clock

/**
 * 消息投递：按模板 / 通道把内容发出去并写发送记录。
 *
 * 验证码不在这里生成、存储或核验 —— 那是 [VerificationCodeService] 的事；这里只负责把它送达。
 * 发送记录里不允许出现秘密：投递验证码时，正文与参数里的码在落库前替换成 [REDACTED]（评审 R07）。
 */
class MessageSendLogic(
    private val log: Logger,
    private val messageChannelLogic: MessageChannelLogic,
    private val messageTemplateLogic: MessageTemplateLogic,
    private val languageReaders: LanguageReaderRegistry,
) {

    enum class Delivery { SENT, FAILED, UNCONFIGURED }

    /**
     * 投递一条验证码。优先用模板 [templateCode]；邮件没有模板时退回到任一启用的邮箱通道发默认文案。
     * 都没有 → [Delivery.UNCONFIGURED]，调用方据此报服务不可用（开发环境的模拟通道根本不走到这里）。
     */
    suspend fun deliverCode(channelType: String, receiver: String, templateCode: String, code: String): Delivery {
        val template = runCatching { messageTemplateLogic.getByCode(templateCode) }.getOrNull()
        if (template != null) {
            return if (sendByTemplate(templateCode, receiver, mapOf("code" to code), redact = setOf(code))) Delivery.SENT else Delivery.FAILED
        }
        if (channelType != "email") return Delivery.UNCONFIGURED
        val channel = messageChannelLogic.listRawByType("email").firstOrNull { it.status == 1 } ?: return Delivery.UNCONFIGURED
        val provider = messageChannelLogic.getProvider("email") ?: return Delivery.UNCONFIGURED
        val content = "Subject: 验证码\n您的验证码是 $code，5 分钟内有效。如非本人操作请忽略。"
        val logged = content.replace(code, REDACTED)
        return try {
            val ok = provider.send(receiver, content, channel.config ?: "{}")
            logMessage(channel.id, null, templateCode, receiver, logged, null, if (ok) 0 else 1, null, null, 0, "")
            if (ok) Delivery.SENT else Delivery.FAILED
        } catch (e: Exception) {
            log.error("message.code.send_failed", mapOf("channel" to "email", "error" to (e.message ?: "")))
            logMessage(channel.id, null, templateCode, receiver, logged, null, 1, e.message, null, 0, "")
            Delivery.FAILED
        }
    }

    /**
     * Send a message using a template code and parameters.
     * Flow: lookup template → lookup channel → render content → send via provider → log result
     *
     * [redact] 里的值（如验证码）在写发送记录前从正文和参数里抹掉；发送本身用原文。
     */
    suspend fun sendByTemplate(
        templateCode: String,
        receiver: String,
        params: Map<String, String>,
        userId: Long? = null,
        userType: Int = 0,
        redact: Set<String> = emptySet(),
    ): Boolean {
        // The recipient's stored language drives which template row renders (spec §1, §3): the realm comes
        // from the recipient's server-side subject type, never from a request parameter, and the reader
        // selected by that realm reads only that subject's own preference.
        val language = recipientLanguage(userType, userId)
        val template = messageTemplateLogic.getByCode(templateCode, language)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_TEMPLATE_NOT_FOUND)

        val channel = MessageChannelTable.get(template.channelId)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_CHANNEL_NOT_FOUND)

        // Snapshot strategy: the log stores the rendered content, so it records the language tag of the row
        // actually rendered. This stays honest about a fallback - a zh-CN recipient served the site-default row
        // records "" (the content really is the default language), never the unresolved "zh-CN" preference. The
        // row is self-describing: a resend replays this stored content/language pair instead of re-resolving.
        val snapshotLanguage = template.language
        val content = messageTemplateLogic.renderContent(template.content, params)

        val provider = messageChannelLogic.getProvider(channel.type)
            ?: throw HttpException(NetonErrorCode.SERVICE_UNAVAILABLE, SystemErrorCodes.MESSAGE_PROVIDER_UNAVAILABLE)

        val loggedContent = redact.fold(content) { acc, secret -> if (secret.isEmpty()) acc else acc.replace(secret, REDACTED) }
        val loggedParams = params.mapValues { (_, v) -> if (v in redact) REDACTED else v }.toString()

        val success = try {
            provider.send(receiver, content, channel.config ?: "{}")
        } catch (e: Exception) {
            log.error("message.send_failed", mapOf("channel" to channel.type, "template" to templateCode, "error" to (e.message ?: "")))
            logMessage(channel.id, template.id, templateCode, receiver, loggedContent,
                loggedParams, 1, e.message, userId, userType, snapshotLanguage)
            return false
        }

        logMessage(channel.id, template.id, templateCode, receiver, loggedContent,
            loggedParams, if (success) 0 else 1, null, userId, userType, snapshotLanguage)

        return success
    }

    /**
     * Immutable replay of a stored delivery snapshot (spec §4 snapshot strategy): resend the *stored* rendered
     * text and its *stored* language to the original receiver, without re-reading the template row or
     * re-resolving the recipient's preference. The resend is therefore byte-identical to the original even if
     * the template content or the recipient's language changed after it was first sent - the snapshot, not the
     * live template, is the source of truth. The delivery record is what carries the version here: its stored
     * content *is* the rendered text of that send.
     *
     * A redacted snapshot (a verification-code delivery, whose secret was masked before storing) is refused
     * with [SystemErrorCodes.MESSAGE_LOG_NOT_REPLAYABLE]: the stored bytes are not the sendable text, so
     * replaying them would deliver the mask. Re-sending a fresh code is the code-service's job, not a replay.
     */
    suspend fun resend(logId: Long): Boolean {
        val original = MessageLogTable.get(logId)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_LOG_NOT_FOUND)
        val stored = original.content ?: throw notReplayable()
        if (REDACTED in stored) throw notReplayable()

        val channel = MessageChannelTable.get(original.channelId)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_CHANNEL_NOT_FOUND)
        val provider = messageChannelLogic.getProvider(channel.type)
            ?: throw HttpException(NetonErrorCode.SERVICE_UNAVAILABLE, SystemErrorCodes.MESSAGE_PROVIDER_UNAVAILABLE)

        val success = try {
            provider.send(original.receiver, stored, channel.config ?: "{}")
        } catch (e: Exception) {
            log.error("message.resend.failed", mapOf("logId" to logId.toString(), "error" to (e.message ?: "")))
            logMessage(channel.id, original.templateId, original.templateCode, original.receiver, stored,
                original.params, 1, e.message, original.userId, original.userType, original.language)
            return false
        }
        logMessage(channel.id, original.templateId, original.templateCode, original.receiver, stored,
            original.params, if (success) 0 else 1, null, original.userId, original.userType, original.language)
        return success
    }

    private fun notReplayable(): HttpException = HttpException(
        NetonErrorCode.OPERATION_NOT_ALLOWED,
        SystemErrorCodes.MESSAGE_LOG_NOT_REPLAYABLE,
        SystemErrorCodes.field("id", SystemErrorCodes.MESSAGE_LOG_NOT_REPLAYABLE)
    )

    private suspend fun logMessage(
        channelId: Long,
        templateId: Long?,
        templateCode: String?,
        receiver: String,
        content: String?,
        params: String?,
        sendStatus: Int,
        errorMessage: String?,
        userId: Long?,
        userType: Int,
        language: String
    ) {
        val messageLog = MessageLog(
            channelId = channelId,
            templateId = templateId,
            templateCode = templateCode,
            receiver = receiver,
            content = content,
            params = params,
            sendStatus = sendStatus,
            sendTime = Clock.System.now().toEpochMilliseconds(),
            errorMessage = errorMessage,
            userId = userId,
            userType = userType,
            language = language
        )
        try {
            MessageLogTable.insert(messageLog)
        } catch (e: Exception) {
            log.error("Failed to log message: ${e.message}")
        }
    }

    /**
     * The recipient's stored language, resolved through the realm registry. The realm is derived from the
     * recipient's server-side subject type - never from a client-supplied realm string - so a caller cannot
     * read another realm's preference by choosing its realm (spec §2, review: realm/id from authenticated identity).
     * Returns null when there is no recipient subject, their type maps to no realm, or their preference is unset;
     * the caller then uses the template's default-language row.
     */
    private suspend fun recipientLanguage(userType: Int, userId: Long?): UserLanguage? {
        if (userId == null) return null
        val realm = realmForUserType(userType) ?: return null
        return languageReaders.contextFor(realm, userId).languageOrNull()
    }

    /** 1 = admin (system_users), 2 = member (account users); any other value has no language reader to consult. */
    private fun realmForUserType(userType: Int): String? = when (userType) {
        USER_TYPE_ADMIN -> AdminTokenRealm.NAME
        USER_TYPE_MEMBER -> MEMBER_REALM
        else -> null
    }

    companion object {
        const val REDACTED = "******"
        const val USER_TYPE_ADMIN = 1
        const val USER_TYPE_MEMBER = 2
        // The realm module-account registers its language reader under (the C-side subject store). It is the
        // fixed identity-realm protocol name (spec application/identity-realm); module-system must not read the
        // account preference table itself, so it references the realm by name and lets the registry pick the reader.
        const val MEMBER_REALM = "account"
    }
}

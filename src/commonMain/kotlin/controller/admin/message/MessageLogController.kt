package controller.admin.message

import logic.SystemErrorCodes
import logic.MessageSendLogic
import controller.admin.message.dto.MessageLogVO
import dto.PageResponse
import model.MessageLog
import table.MessageLogTable
import neton.core.annotations.*
import neton.core.http.NotFoundException
import neton.database.dsl.*


@Controller("/system/message-log")
class MessageLogController(
    private val messageSendLogic: MessageSendLogic
) {

    @Get("/page")
    @Permission("system:message-log:query")
    suspend fun page(
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 10,
        @Query channelId: Long? = null,
        @Query templateCode: String? = null,
        @Query receiver: String? = null,
        @Query sendStatus: Int? = null
    ): PageResponse<MessageLogVO> {
        val result = MessageLogTable.query {
            where {
                and(
                    whenPresent(channelId) { MessageLog::channelId eq it },
                    whenNotBlank(templateCode) { MessageLog::templateCode eq it },
                    whenNotBlank(receiver) { MessageLog::receiver like "%$it%" },
                    whenPresent(sendStatus) { MessageLog::sendStatus eq it }
                )
            }
            orderBy(MessageLog::id.desc())
        }.page(pageNo, pageSize)

        val items = result.items.map { it.toVO() }
        return PageResponse(
            list = items,
            total = result.total,
            page = pageNo,
            size = pageSize,
            totalPages = ((result.total + pageSize - 1) / pageSize).toInt()
        )
    }

    @Get("/get/{id}")
    @Permission("system:message-log:query")
    suspend fun get(@PathVariable id: Long): MessageLogVO {
        val log = MessageLogTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_LOG_NOT_FOUND)
        return log.toVO()
    }

    /**
     * Replay a stored delivery snapshot verbatim (its own rendered text + language), without re-reading the
     * template or re-resolving the recipient's language, so the resend is byte-identical to the original even
     * if the template or the recipient's preference changed since. Redacted code deliveries are refused: their
     * secret was intentionally not stored, so the snapshot is not the sendable text.
     */
    @Post("/resend/{id}")
    @Permission("system:message-template:update")
    suspend fun resend(@PathVariable id: Long): Boolean = messageSendLogic.resend(id)

    private fun MessageLog.toVO() = MessageLogVO(
        id = id,
        channelId = channelId,
        templateId = templateId,
        templateCode = templateCode,
        receiver = receiver,
        content = content,
        params = params,
        language = language,
        sendStatus = sendStatus,
        sendTime = sendTime,
        errorMessage = errorMessage,
        userId = userId,
        userType = userType,
        createdAt = createdAt
    )
}

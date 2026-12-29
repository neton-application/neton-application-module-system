package controller.admin.message

import logic.MessageSendLogic
import controller.admin.message.dto.MessageLogVO
import dto.PageResponse
import logic.MessageLogQueryLogic
import neton.core.annotations.*


@Controller("/system/message-log")
class MessageLogController(
    private val queries: MessageLogQueryLogic,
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
    ): PageResponse<MessageLogVO> =
        queries.page(pageNo, pageSize, channelId, templateCode, receiver, sendStatus)

    @Get("/get/{id}")
    @Permission("system:message-log:query")
    suspend fun get(@PathVariable id: Long): MessageLogVO = queries.get(id)

    /**
     * Replay a stored delivery snapshot verbatim (its own rendered text + language), without re-reading the
     * template or re-resolving the recipient's language, so the resend is byte-identical to the original even
     * if the template or the recipient's preference changed since. Redacted code deliveries are refused: their
     * secret was intentionally not stored, so the snapshot is not the sendable text.
     */
    @Post("/resend/{id}")
    @Permission("system:message-template:update")
    suspend fun resend(@PathVariable id: Long): Boolean = messageSendLogic.resend(id)
}

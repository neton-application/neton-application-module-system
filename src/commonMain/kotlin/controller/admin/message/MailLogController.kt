package controller.admin.message

import controller.admin.message.dto.MessageLogVO
import dto.PageResponse
import logic.MailLogQueryLogic
import neton.core.annotations.*

@Controller("/system/mail-log")
class MailLogController(private val queries: MailLogQueryLogic) {

    @Get("/page")
    @Permission("system:mail-log:query")
    suspend fun page(
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 10,
        @Query channelId: Long? = null,
        @Query templateCode: String? = null,
        @Query receiver: String? = null,
        @Query sendStatus: Int? = null
    ): PageResponse<MessageLogVO> =
        queries.page(pageNo, pageSize, channelId, templateCode, receiver, sendStatus)
}

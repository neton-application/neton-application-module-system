package controller.admin.message

import controller.admin.message.dto.MessageLogVO
import dto.PageResponse
import logic.SmsLogQueryLogic
import neton.core.annotations.*

@Controller("/system/sms-log")
class SmsLogController(private val queries: SmsLogQueryLogic) {

    @Get("/page")
    @Permission("system:sms-log:query")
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

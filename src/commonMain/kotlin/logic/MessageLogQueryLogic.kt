package logic

import controller.admin.message.dto.MessageLogVO
import dto.PageResponse
import model.MessageLog
import table.MessageLogTable
import neton.core.http.NotFoundException
import neton.database.dsl.*
import neton.core.annotations.Logic

@Logic
class MessageLogQueryLogic {
    suspend fun page(
        pageNo: Int = 1,
        pageSize: Int = 10,
        channelId: Long? = null,
        templateCode: String? = null,
        receiver: String? = null,
        sendStatus: Int? = null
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

    suspend fun get(id: Long): MessageLogVO {
        val log = MessageLogTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_LOG_NOT_FOUND)
        return log.toVO()
    }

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

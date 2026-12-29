package logic

import controller.admin.message.dto.MessageLogVO
import dto.PageResponse
import model.MessageChannel
import model.MessageLog
import table.MessageChannelTable
import table.MessageLogTable
import neton.database.dsl.*
import neton.core.annotations.Logic

@Logic
class MailLogQueryLogic {
    suspend fun page(
        pageNo: Int = 1,
        pageSize: Int = 10,
        channelId: Long? = null,
        templateCode: String? = null,
        receiver: String? = null,
        sendStatus: Int? = null
    ): PageResponse<MessageLogVO> {
        val emailChannelIds = MessageChannelTable.query {
            where { MessageChannel::type eq "email" }
        }.list().map { it.id }

        if (emailChannelIds.isEmpty()) {
            return PageResponse(list = emptyList(), total = 0, page = pageNo, size = pageSize, totalPages = 0)
        }

        val result = MessageLogTable.query {
            where {
                and(
                    MessageLog::channelId `in` emailChannelIds,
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

    private fun MessageLog.toVO() = MessageLogVO(
        id = id,
        channelId = channelId,
        templateId = templateId,
        templateCode = templateCode,
        receiver = receiver,
        content = content,
        params = params,
        sendStatus = sendStatus,
        sendTime = sendTime,
        errorMessage = errorMessage,
        userId = userId,
        userType = userType,
        createdAt = createdAt
    )
}

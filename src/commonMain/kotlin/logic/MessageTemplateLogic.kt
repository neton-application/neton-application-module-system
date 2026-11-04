package logic

import neton.core.http.NetonErrorCode
import neton.core.http.HttpException
import controller.admin.message.dto.MessageTemplateVO
import dto.PageResponse
import model.MessageChannel
import model.MessageTemplate
import contract.core.UserLanguage
import table.MessageChannelTable
import table.MessageTemplateTable
import neton.core.http.BadRequestException
import neton.core.http.NotFoundException
import neton.logging.Logger
import neton.database.dsl.*


@neton.core.annotations.Logic(logger = "logic.message-template")
class MessageTemplateLogic(
    private val log: Logger
) {

    suspend fun page(
        page: Int,
        size: Int,
        name: String? = null,
        code: String? = null,
        type: Int? = null,
        status: Int? = null
    ): PageResponse<MessageTemplateVO> {
        val result = MessageTemplateTable.query {
            where {
                and(
                    whenNotBlank(name) { MessageTemplate::name like "%$it%" },
                    whenNotBlank(code) { MessageTemplate::code like "%$it%" },
                    whenPresent(type) { MessageTemplate::type eq it },
                    whenPresent(status) { MessageTemplate::status eq it }
                )
            }
            orderBy(MessageTemplate::id.desc())
        }.page(page, size)

        val items = result.items.map { it.toVO() }
        return PageResponse(
            list = items,
            total = result.total,
            page = page,
            size = size,
            totalPages = ((result.total + size - 1) / size).toInt()
        )
    }

    suspend fun getById(id: Long): MessageTemplateVO {
        val template = MessageTemplateTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_TEMPLATE_NOT_FOUND)
        return template.toVO()
    }

    suspend fun getByCode(code: String): MessageTemplate? = getByCode(code, null)

    /**
     * The row to render for [code] in a recipient's [language]: prefer an exact [UserLanguage.tag]
     * match, otherwise fall back to the site-language default row (empty tag), then to any row (spec §6).
     * A null [language] (recipient has no stored preference, or their realm registers no reader) selects
     * the default row - the channel's publishing language - rather than failing the send.
     */
    suspend fun getByCode(code: String, language: UserLanguage?): MessageTemplate? {
        val rows = MessageTemplateTable.query { where { MessageTemplate::code eq code } }.list()
        if (rows.isEmpty()) return null
        val tag = language?.tag
        return rows.firstOrNull { tag != null && it.language == tag }
            ?: rows.firstOrNull { it.language.isEmpty() }
            ?: rows.first()
    }

    suspend fun create(template: MessageTemplate): Long {
        // A code may now hold one row per language; uniqueness is (code, language), matching the DB index.
        val existing = MessageTemplateTable.oneWhere {
            and(MessageTemplate::code eq template.code, MessageTemplate::language eq template.language)
        }
        if (existing != null) {
            throw HttpException(NetonErrorCode.RESOURCE_ALREADY_EXISTS, SystemErrorCodes.MESSAGE_TEMPLATE_CODE_EXISTS, SystemErrorCodes.field("code", SystemErrorCodes.MESSAGE_TEMPLATE_CODE_EXISTS))
        }
        return MessageTemplateTable.insert(template).id
    }

    suspend fun update(template: MessageTemplate) {
        MessageTemplateTable.get(template.id)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_TEMPLATE_NOT_FOUND)
        MessageTemplateTable.update(template)
    }

    suspend fun delete(id: Long) {
        MessageTemplateTable.get(id)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_TEMPLATE_NOT_FOUND)
        MessageTemplateTable.destroy(id)
    }

    suspend fun pageByChannelType(
        page: Int,
        size: Int,
        channelType: String,
        name: String? = null,
        code: String? = null,
        status: Int? = null
    ): PageResponse<MessageTemplateVO> {
        val channelIds = MessageChannelTable.query {
            where { MessageChannel::type eq channelType }
        }.list().map { it.id }

        if (channelIds.isEmpty()) {
            return PageResponse(list = emptyList(), total = 0, page = page, size = size, totalPages = 0)
        }

        val result = MessageTemplateTable.query {
            where {
                and(
                    MessageTemplate::channelId `in` channelIds,
                    whenNotBlank(name) { MessageTemplate::name like "%$it%" },
                    whenNotBlank(code) { MessageTemplate::code like "%$it%" },
                    whenPresent(status) { MessageTemplate::status eq it }
                )
            }
            orderBy(MessageTemplate::id.desc())
        }.page(page, size)

        val items = result.items.map { it.toVO() }
        return PageResponse(
            list = items,
            total = result.total,
            page = page,
            size = size,
            totalPages = ((result.total + size - 1) / size).toInt()
        )
    }

    /**
     * Render template content by replacing {{variable}} placeholders with params.
     */
    fun renderContent(content: String, params: Map<String, String>): String {
        var rendered = content
        for ((key, value) in params) {
            rendered = rendered.replace("{{$key}}", value)
        }
        return rendered
    }

    private fun MessageTemplate.toVO() = MessageTemplateVO(
        id = id,
        name = name,
        code = code,
        content = content,
        params = params,
        channelId = channelId,
        type = type,
        status = status,
        remark = remark,
        createdAt = createdAt
    )
}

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
     * The row to render for [code] in a recipient's [language]:
     *  - an exact match on the recipient language tag when present;
     *  - otherwise the site publishing default row (the empty tag), which every code is required to carry;
     *  - when there is no default row the code is misconfigured - return null so the caller raises a clear
     *    failure rather than serving a recipient-mismatched language chosen by database row order. The old
     *    trailing `rows.first()` let the DB's return order decide the language, which is non-deterministic.
     */
    suspend fun getByCode(code: String, language: UserLanguage?): MessageTemplate? {
        val rows = MessageTemplateTable.query { where { MessageTemplate::code eq code } }.list()
        val tag = language?.tag
        if (tag != null) {
            rows.firstOrNull { it.language == tag }?.let { return it }
        }
        return rows.firstOrNull { it.language.isEmpty() }
    }

    /**
     * Canonicalize an admin-supplied template language tag to the value matching relies on: blank stays blank
     * (the site-default row); any other accepted BCP 47 tag is normalized through [UserLanguage.of] to its
     * canonical tag so it lines up with what a reader resolves a recipient to (e.g. "en-US" -> "en"). An
     * unsupported tag is rejected rather than silently stored, so a template can never be written in a
     * language the recipient matcher would never select.
     */
    fun normalizeLanguage(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return UserLanguage.of(trimmed)?.tag
            ?: throw HttpException(
                NetonErrorCode.INVALID_FORMAT,
                SystemErrorCodes.MESSAGE_TEMPLATE_LANGUAGE_INVALID,
                SystemErrorCodes.field("language", SystemErrorCodes.MESSAGE_TEMPLATE_LANGUAGE_INVALID)
            )
    }

    suspend fun create(template: MessageTemplate): Long {
        // A code holds one row per language; uniqueness is (code, canonical language), matching the DB index.
        val canonical = template.copy(language = normalizeLanguage(template.language))
        val existing = MessageTemplateTable.oneWhere {
            and(MessageTemplate::code eq canonical.code, MessageTemplate::language eq canonical.language)
        }
        if (existing != null) {
            throw HttpException(NetonErrorCode.RESOURCE_ALREADY_EXISTS, SystemErrorCodes.MESSAGE_TEMPLATE_CODE_EXISTS, SystemErrorCodes.field("code", SystemErrorCodes.MESSAGE_TEMPLATE_CODE_EXISTS))
        }
        return MessageTemplateTable.insert(canonical).id
    }

    suspend fun update(template: MessageTemplate) {
        MessageTemplateTable.get(template.id)
            ?: throw NotFoundException(SystemErrorCodes.MESSAGE_TEMPLATE_NOT_FOUND)
        val canonical = template.copy(language = normalizeLanguage(template.language))
        // Editing a row's (code, language) must not collide with a different row carrying the same pair.
        val clash = MessageTemplateTable.oneWhere {
            and(MessageTemplate::code eq canonical.code, MessageTemplate::language eq canonical.language)
        }
        if (clash != null && clash.id != canonical.id) {
            throw HttpException(NetonErrorCode.RESOURCE_ALREADY_EXISTS, SystemErrorCodes.MESSAGE_TEMPLATE_CODE_EXISTS, SystemErrorCodes.field("code", SystemErrorCodes.MESSAGE_TEMPLATE_CODE_EXISTS))
        }
        MessageTemplateTable.update(canonical)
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
        language = language,
        params = params,
        channelId = channelId,
        type = type,
        status = status,
        remark = remark,
        createdAt = createdAt
    )
}

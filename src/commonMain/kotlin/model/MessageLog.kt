package model

import kotlinx.serialization.Serializable
import neton.database.annotations.Table
import neton.database.annotations.Id
import neton.database.annotations.CreatedAt

@Serializable
@Table("system_message_logs")
data class MessageLog(
    @Id
    val id: Long = 0,
    val channelId: Long,
    val templateId: Long? = null,
    val templateCode: String? = null,
    val receiver: String,
    val content: String? = null,
    val params: String? = null,
    /** 这条投递快照实际用哪种语言渲染（UserLanguage.tag），使快照自描述；重发按此回放不再重新解析。 */
    val language: String = "",
    val sendStatus: Int = 0,
    /** epoch millis；列类型 bigint（spec 与 system_message_logs.send_time 对齐） */
    val sendTime: Long? = null,
    val errorMessage: String? = null,
    val userId: Long? = null,
    val userType: Int = 0,
    @CreatedAt
    val createdAt: Long = 0,
)

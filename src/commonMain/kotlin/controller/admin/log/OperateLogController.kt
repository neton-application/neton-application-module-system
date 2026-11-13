package controller.admin.log

import logic.SystemErrorCodes
import dto.PageResponse
import logic.LogLogic
import model.OperateLog
import neton.core.annotations.*
import neton.core.http.NotFoundException
import kotlinx.serialization.Serializable

@Serializable
data class OperateLogView(
    val id: Long, val userId: Long?, val module: String, val name: String, val operateType: Int,
    val requestMethod: String?, val requestUrl: String?, val userIp: String?, val duration: Long,
    val resultCode: Int, val createdAt: Long?, val invocationId: String?, val recordKind: String?,
    val outcome: String?, val httpStatus: Int?, val actionKey: String?, val targetId: Long?, val highRisk: Int,
)

private fun OperateLog.view() = OperateLogView(
    id, userId, module, name, operateType, requestMethod, requestUrl.takeIf { recordKind != null },
    userIp.takeIf { recordKind != null }, duration, resultCode, createdAt, invocationId,
    recordKind, outcome, httpStatus, actionKey, targetId, highRisk,
)

@Controller("/system/operate-log")
class OperateLogController(
    private val logLogic: LogLogic
) {

    @Get("/page")
    @Permission("system:operate-log:query")
    suspend fun page(
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 10,
        @Query module: String? = null,
        @Query userId: Long? = null,
        @Query operateType: Int? = null
    ): PageResponse<OperateLogView> {
        val page = logLogic.pageOperateLogs(pageNo, pageSize, module, userId, operateType)
        return PageResponse(page.list.map { it.view() }, page.total, page.page, page.size, page.totalPages)
    }

    @Get("/get/{id}")
    @Permission("system:operate-log:query")
    suspend fun get(@PathVariable id: Long): OperateLogView {
        return logLogic.getOperateLogById(id)?.view()
            ?: throw NotFoundException(SystemErrorCodes.OPERATE_LOG_NOT_FOUND)
    }
}

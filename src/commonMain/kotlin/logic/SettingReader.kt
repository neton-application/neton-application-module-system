package logic

import model.SystemSetting
import neton.database.dsl.*
import setting.SettingDefinition
import table.SystemSettingTable

/** Shared read path for adapters constructed before the runtime registry is bound. */
object SettingReader {
    suspend fun <T : Any> read(definition: SettingDefinition<T>): T {
        val row = SystemSettingTable.oneWhere { SystemSetting::settingKey eq definition.key }
        return row?.value?.let { definition.parse(it) } ?: definition.default
    }
}

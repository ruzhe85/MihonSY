package eu.kanade.presentation.reader.settings

import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences.StatusItem
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/**
 * Komiho: 状态行显示项的多选 chip（页码 / 电量 / 时间）。
 *
 * 已选项按**选择顺序**排在前面 —— 这个顺序就是阅读器里从左到右的显示顺序；
 * 未选项按枚举顺序跟在后面。取消再按想要的顺序重选即可调整排列。
 * 阅读器内「常规」与全局「设置 → 阅读器 → 显示」共用本实现。
 */
@Composable
fun ReaderStatusItemsChipRow(preferences: ReaderPreferences) {
    val raw by preferences.statusItems.collectAsState()
    val selected = remember(raw) { ReaderPreferences.parseStatusItems(raw) }
    val ordered = selected + StatusItem.entries.filterNot { it in selected }

    SettingsChipRow {
        ordered.forEach { item ->
            FilterChip(
                selected = item in selected,
                onClick = {
                    val next = if (item in selected) selected - item else selected + item
                    preferences.statusItems.set(ReaderPreferences.encodeStatusItems(next))
                },
                label = { Text(stringResource(item.titleRes)) },
            )
        }
    }
}

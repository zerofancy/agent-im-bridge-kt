package top.ntutn.agent.bridge.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

internal class DirectoryPickerActions(
    val close: () -> Unit,
    val refresh: () -> Unit,
    val browse: (String) -> Unit,
    val goParent: () -> Unit,
    val goHome: () -> Unit,
    val goInitial: () -> Unit,
    val toggleHidden: () -> Unit,
    val editFilter: (String) -> Unit,
    val navigateToInput: () -> Unit,
    val confirm: (String) -> Unit,
)

@Composable
internal fun ColumnScope.DirectoryPicker(
    state: DirectoryPickerUiState,
    actions: DirectoryPickerActions,
) {
    val focus = LocalFocusManager.current
    if (!LocalInspectionMode.current) {
        BackHandler(
            onBack = {
                focus.clearFocus()
                actions.close()
            }
        )
    }

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = {
                focus.clearFocus()
                actions.close()
            },
            modifier = Modifier.testTag("bridge_dir_cancel"),
        ) {
            Text("取消")
        }
        Text(
            "选择服务端目录",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        TextButton(
            onClick = actions.refresh,
            enabled = !state.loading,
            modifier = Modifier.testTag("bridge_dir_refresh"),
        ) {
            Text("刷新")
        }
    }
    if (state.loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }

    val breadcrumbs =
        remember(state.currentPath, state.separator) {
            pathBreadcrumbs(state.currentPath, state.separator)
        }
    if (breadcrumbs.isNotEmpty()) {
        BreadcrumbRow(breadcrumbs, state.loading, actions.browse)
    }

    QuickActionsRow(state, actions)

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = state.filter,
            onValueChange = actions.editFilter,
            label = { Text("筛选子目录或输入服务端路径") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions =
                KeyboardActions(
                    onGo = {
                        focus.clearFocus()
                        actions.navigateToInput()
                    }
                ),
            modifier = Modifier.weight(1f).testTag("bridge_dir_filter"),
        )
        TextButton(
            onClick = {
                focus.clearFocus()
                actions.navigateToInput()
            },
            enabled = state.filter.isNotBlank() && !state.loading,
            modifier = Modifier.testTag("bridge_dir_go"),
        ) {
            Text("前往")
        }
    }

    if (state.error != null) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(
                    state.error,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("bridge_dir_error"),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = actions.refresh,
                        enabled = !state.loading,
                        modifier = Modifier.testTag("bridge_dir_retry"),
                    ) {
                        Text("重试")
                    }
                    if (!state.unsupported) {
                        TextButton(
                            onClick = actions.goHome,
                            enabled = !state.loading,
                            modifier = Modifier.testTag("bridge_dir_error_home"),
                        ) {
                            Text("前往主目录")
                        }
                    }
                }
            }
        }
    }

    if (state.truncated) {
        Text(
            "当前目录子项较多，仅展示前部分目录；可直接输入完整路径前往。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }

    val visibleEntries = state.visibleEntries
    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth().testTag("bridge_dir_list"),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!state.loading && state.error == null && state.entries.isEmpty()) {
            item {
                Text(
                    "此目录下没有子目录。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(8.dp),
                )
            }
        } else if (!state.loading && visibleEntries.isEmpty() && state.filter.isNotBlank()) {
            item {
                Text(
                    "没有匹配的子目录，可点击「前往」直接跳转。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(8.dp),
                )
            }
        }
        items(visibleEntries, key = { it.path }) { entry ->
            DirectoryEntryRow(entry, enabled = entry.readable && !state.loading) {
                focus.clearFocus()
                actions.browse(entry.path)
            }
        }
    }

    HorizontalDivider()
    val targetPath = state.currentPath
    val sameAsInitial = targetPath.isNotBlank() && targetPath == state.initialPath
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            targetPath.ifBlank { state.initialPath.ifBlank { "尚未加载目录" } },
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("bridge_dir_current_path"),
        )
        if (targetPath.isNotBlank()) {
            Text(
                if (sameAsInitial) {
                    "与当前会话目录相同，将保留现有上下文。"
                } else {
                    "切换到不同目录后，下次请求将开始新会话。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            onClick = {
                focus.clearFocus()
                actions.confirm(targetPath)
            },
            enabled = targetPath.isNotBlank() && !state.loading,
            modifier = Modifier.fillMaxWidth().testTag("bridge_dir_confirm"),
        ) {
            Text(
                if (sameAsInitial) {
                    "保持当前目录"
                } else {
                    "切换到此目录"
                }
            )
        }
    }
}

@Composable
private fun BreadcrumbRow(
    breadcrumbs: List<PathBreadcrumb>,
    loading: Boolean,
    onBrowse: (String) -> Unit,
) {
    val rowState = rememberLazyListState()
    LaunchedEffect(breadcrumbs) {
        if (breadcrumbs.isNotEmpty()) {
            rowState.scrollToItem(breadcrumbs.lastIndex)
        }
    }
    LazyRow(
        state = rowState,
        modifier = Modifier.fillMaxWidth().testTag("bridge_dir_breadcrumbs"),
        contentPadding = PaddingValues(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(breadcrumbs, key = { _, item -> item.path }) { index, crumb ->
            if (index > 0) {
                Text(
                    "/",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
            val isLast = index == breadcrumbs.lastIndex
            TextButton(
                onClick = {
                    if (!isLast) {
                        onBrowse(crumb.path)
                    }
                },
                enabled = !loading,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                modifier = Modifier.testTag("bridge_dir_crumb_$index"),
            ) {
                Text(
                    crumb.label,
                    fontWeight =
                        if (isLast) {
                            FontWeight.SemiBold
                        } else {
                            FontWeight.Normal
                        },
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun QuickActionsRow(state: DirectoryPickerUiState, actions: DirectoryPickerActions) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item {
            TextButton(
                onClick = actions.goParent,
                enabled = state.parent != null && !state.loading,
                modifier = Modifier.testTag("bridge_dir_parent"),
            ) {
                Text("上级")
            }
        }
        item {
            TextButton(
                onClick = actions.goHome,
                enabled = !state.loading && (state.home.isNotBlank() || state.currentPath.isBlank()),
                modifier = Modifier.testTag("bridge_dir_home"),
            ) {
                Text("主目录")
            }
        }
        if (state.initialPath.isNotBlank() && state.currentPath != state.initialPath) {
            item {
                TextButton(
                    onClick = actions.goInitial,
                    enabled = !state.loading,
                    modifier = Modifier.testTag("bridge_dir_initial"),
                ) {
                    Text("当前会话")
                }
            }
        }
        if (state.roots.size > 1) {
            items(state.roots, key = { it }) { root ->
                TextButton(
                    onClick = { actions.browse(root) },
                    enabled = !state.loading && state.currentPath != root,
                    modifier = Modifier.testTag("bridge_dir_root_$root"),
                ) {
                    Text(root)
                }
            }
        }
        item {
            TextButton(
                onClick = actions.toggleHidden,
                enabled = !state.loading,
                modifier = Modifier.testTag("bridge_dir_toggle_hidden"),
            ) {
                Text(
                    if (state.showHidden) {
                        "隐藏目录：开"
                    } else {
                        "隐藏目录：关"
                    }
                )
            }
        }
    }
}

@Composable
private fun DirectoryEntryRow(entry: DirectoryEntry, enabled: Boolean, onClick: () -> Unit) {
    val contentAlpha =
        if (enabled) {
            1f
        } else {
            0.45f
        }
    ElevatedCard(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("bridge_dir_entry_${entry.name}")
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    entry.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!entry.readable || entry.hidden) {
                    val caption =
                        when {
                            !entry.readable -> {
                                "无权限读取"
                            }
                            else -> {
                                "隐藏目录"
                            }
                        }
                    Text(
                        caption,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (entry.readable) {
                Text(
                    "›",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Preview(name = "目录选择", widthDp = 360, heightDp = 720, showBackground = true)
@Composable
private fun DirectoryPickerPreview() {
    BridgeTheme {
        Surface {
            Column {
                DirectoryPicker(
                    state =
                        DirectoryPickerUiState(
                            open = true,
                            initialPath = "/home/zero/Project",
                            currentPath = "/home/zero/Project/agent-im-bridge-kt",
                            parent = "/home/zero/Project",
                            home = "/home/zero",
                            roots = listOf("/"),
                            entries =
                                listOf(
                                    DirectoryEntry(
                                        "android-app",
                                        "/home/zero/Project/agent-im-bridge-kt/android-app",
                                        readable = true,
                                        hidden = false,
                                    ),
                                    DirectoryEntry(
                                        "desktop-app",
                                        "/home/zero/Project/agent-im-bridge-kt/desktop-app",
                                        readable = true,
                                        hidden = false,
                                    ),
                                    DirectoryEntry(
                                        "private",
                                        "/home/zero/Project/agent-im-bridge-kt/private",
                                        readable = false,
                                        hidden = false,
                                    ),
                                ),
                        ),
                    actions =
                        DirectoryPickerActions(
                            close = {},
                            refresh = {},
                            browse = {},
                            goParent = {},
                            goHome = {},
                            goInitial = {},
                            toggleHidden = {},
                            editFilter = {},
                            navigateToInput = {},
                            confirm = {},
                        ),
                )
            }
        }
    }
}

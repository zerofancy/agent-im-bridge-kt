package top.ntutn.agent.bridge.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun AuthScreen(
    state: AuthUiState,
    onSignIn: (address: String, username: String, password: String, totp: String) -> Boolean,
    onRefresh: () -> Unit,
    onSignOut: () -> Unit,
) {
    Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
        Box(
            Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier =
                    Modifier.widthIn(max = 480.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("Agent Bridge", style = MaterialTheme.typography.headlineMedium)
                AppUpdateButton()
                ThemeModeSelector()
                if (state.restoreFailed) {
                    OutlinedButton(onClick = onRefresh, enabled = !state.busy) { Text("重试恢复登录") }
                    OutlinedButton(onClick = onSignOut, enabled = !state.busy) { Text("清除本机登录") }
                } else if (state.session == null) {
                    SignInForm(state, onSignIn)
                } else {
                    SessionDetails(state.address, state.session, state.busy, onRefresh, onSignOut)
                }
                if (state.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                state.message?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SignInForm(state: AuthUiState, onSignIn: (String, String, String, String) -> Boolean) {
    var address by remember(state.address) { mutableStateOf(state.address) }
    var expanded by remember { mutableStateOf(false) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var totp by remember { mutableStateOf("") }
    Text("连接 Bridge 服务", style = MaterialTheme.typography.titleLarge)
    Text(
        "登录后将在本机安全保存设备凭据，重启应用无需重复登录。",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    ExposedDropdownMenuBox(
        expanded = expanded && !state.busy,
        onExpandedChange = { next ->
            if (!state.busy) {
                expanded = next
            }
        },
    ) {
        OutlinedTextField(
            value = address,
            onValueChange = { address = it },
            label = { Text("服务地址") },
            singleLine = true,
            enabled = !state.busy,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier =
                Modifier.menuAnchor(
                        ExposedDropdownMenuAnchorType.PrimaryEditable,
                        enabled = !state.busy,
                    )
                    .fillMaxWidth()
                    .testTag("bridge_server_address"),
        )
        ExposedDropdownMenu(
            expanded = expanded && !state.busy,
            onDismissRequest = { expanded = false },
        ) {
            for (option in listOf(DEFAULT_ADDRESS, "https://zp-agent-dev.ntutn.top/")) {
                DropdownMenuItem(
                    text = { Text(option) },
                    onClick = {
                        address = option
                        expanded = false
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
    }
    OutlinedTextField(
        value = username,
        onValueChange = { username = it },
        label = { Text("用户名") },
        singleLine = true,
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().testTag("bridge_username"),
    )
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text("密码") },
        singleLine = true,
        enabled = !state.busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth().testTag("bridge_password"),
    )
    OutlinedTextField(
        value = totp,
        onValueChange = { input -> totp = input.filter { it in '0'..'9' }.take(6) },
        label = { Text("六位验证码") },
        singleLine = true,
        enabled = !state.busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth().testTag("bridge_totp"),
    )
    Button(
        onClick = {
            if (onSignIn(address, username, password, totp)) {
                password = ""
                totp = ""
            }
        },
        enabled =
            !state.busy &&
                address.isNotBlank() &&
                username.isNotBlank() &&
                password.isNotEmpty() &&
                totp.length == 6,
        modifier = Modifier.fillMaxWidth().testTag("bridge_login"),
    ) {
        Text("登录")
    }
}

@Composable
private fun SessionDetails(
    address: String,
    session: SessionInfo,
    busy: Boolean,
    onRefresh: () -> Unit,
    onSignOut: () -> Unit,
) {
    val expires =
        remember(session.expiresAt) {
            DateFormat.getDateTimeInstance().format(Date(session.expiresAt.toEpochMilliseconds()))
        }
    Text("已登录", style = MaterialTheme.typography.titleLarge)
    Text(address)
    Text("环境 ${session.environment}")
    Text("访问凭据到期 $expires（自动续期）", color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(
            onClick = onRefresh,
            enabled = !busy,
            modifier = Modifier.testTag("bridge_session_refresh"),
        ) {
            Text("刷新状态")
        }
        Button(onClick = onSignOut, enabled = !busy, modifier = Modifier.testTag("bridge_logout")) {
            Text("退出登录")
        }
    }
}

@Preview(name = "登录", widthDp = 360, heightDp = 720, showBackground = true)
@Composable
private fun SignInPreview() {
    BridgeTheme {
        AuthScreen(
            AuthUiState(DEFAULT_ADDRESS),
            onSignIn = { _, _, _, _ -> false },
            onRefresh = {},
            onSignOut = {},
        )
    }
}

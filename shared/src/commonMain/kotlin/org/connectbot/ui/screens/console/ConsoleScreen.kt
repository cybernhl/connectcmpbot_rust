package org.connectbot.ui.screens.console

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.connectbot.Res
import org.connectbot.button_back
import org.connectbot.button_more_options
import org.connectbot.console_menu_reconnect
import org.connectbot.console_menu_disconnect
import org.jetbrains.compose.resources.stringResource
import org.connectbot.service.LocalTerminalManager
import org.connectbot.service.PromptRequest
import org.connectbot.service.TerminalBridge
import org.connectbot.terminal.ui.Terminal
import org.connectbot.ui.screens.LoadingScreen

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConsoleScreen(
    viewModel: ConsoleViewModel,
    onNavigateBack: () -> Unit,
) {
    val terminalManager = LocalTerminalManager.current
    val uiState by viewModel.uiState.collectAsState()
    var showMenu by remember { mutableStateOf(false) }

    LaunchedEffect(terminalManager) {
        terminalManager?.let { viewModel.setTerminalManager(it) }
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        val currentBridge = uiState.bridges.getOrNull(uiState.currentBridgeIndex)
                        Text(
                            currentBridge?.host?.nickname ?: "Console",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onNavigateBack) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(Res.string.button_back)
                            )
                        }
                    },
                    actions = {
                        Box {
                            IconButton(onClick = { showMenu = true }) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    contentDescription = stringResource(Res.string.button_more_options)
                                )
                            }
                            DropdownMenu(
                                expanded = showMenu,
                                onDismissRequest = { showMenu = false }
                            ) {
                                val currentBridge = uiState.bridges.getOrNull(uiState.currentBridgeIndex)
                                if (currentBridge != null) {
                                    if (currentBridge.disconnected) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(Res.string.console_menu_reconnect)) },
                                            onClick = {
                                                showMenu = false
                                                viewModel.reconnect(currentBridge)
                                            }
                                        )
                                    } else {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(Res.string.console_menu_disconnect)) },
                                            onClick = {
                                                showMenu = false
                                                currentBridge.dispatchDisconnect(org.connectbot.service.DisconnectReason.USER_REQUESTED)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                )

                if (uiState.bridges.size > 1) {
                    PrimaryTabRow(selectedTabIndex = uiState.currentBridgeIndex) {
                        uiState.bridges.forEachIndexed { index, bridge ->
                            Tab(
                                selected = uiState.currentBridgeIndex == index,
                                onClick = { viewModel.selectBridge(index) },
                                text = {
                                    Text(
                                        bridge.host.nickname,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when {
                uiState.isLoading -> {
                    LoadingScreen(modifier = Modifier.fillMaxSize())
                }
                uiState.bridges.isNotEmpty() -> {
                    val bridge = uiState.bridges[uiState.currentBridgeIndex]
                    val fontSize by bridge.fontSizeFlow.collectAsState()
                    val delKeyMode by bridge.delKeyModeFlow.collectAsState()
                    val connectionError by bridge.connectionError.collectAsState()

                    Column(modifier = Modifier.fillMaxSize()) {
                        // 連線錯誤橫幅：錯誤必須看得到，不吞例外。
                        if (connectionError != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.errorContainer)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Connection failed: $connectionError",
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { viewModel.reconnect(bridge) }) {
                                    Text("Reconnect")
                                }
                                TextButton(onClick = { bridge.clearConnectionError() }) {
                                    Text("Dismiss")
                                }
                            }
                        }
                        Terminal(
                            terminalEmulator = bridge.terminalEmulator,
                            modifier = Modifier.fillMaxSize(),
                            initialFontSize = fontSize.sp,
                            modifierManager = bridge.keyHandler,
                            delKeyMode = delKeyMode,
                            keyboardEnabled = true
                        )
                    }
                    PromptDialog(bridge)
                }
                uiState.error != null -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Error: ${uiState.error}")
                    }
                }
                else -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No active connections")
                    }
                }
            }
        }
    }
}


/**
 * 認證 prompt 對話框：host key 確認 / password /
 * keyboard-interactive。回應經 PromptManager 送回 SSH callbacks。
 */
@Composable
private fun PromptDialog(bridge: TerminalBridge) {
    val prompt by bridge.promptManager.promptState.collectAsState()
    val current = prompt ?: return
    when (current) {
        is PromptRequest.HostKey -> {
            AlertDialog(
                onDismissRequest = { bridge.promptManager.respondHostKey(false) },
                title = {
                    Text(if (current.keyChanged) "WARNING: host key changed" else "Verify host key")
                },
                text = {
                    Text(
                        (if (current.keyChanged) {
                            "The host key for ${current.hostname}:${current.port} " +
                                "differs from the recorded known-hosts entry. " +
                                "This could be a man-in-the-middle attack or a reinstalled server.\n\n"
                        } else {
                            "The authenticity of host ${current.hostname}:${current.port} " +
                                "can't be established.\n\n"
                        }) +
                            "${current.algorithm} key fingerprint:\n" +
                            current.fingerprintSha256 + "\n\nContinue connecting?"
                    )
                },
                confirmButton = {
                    TextButton(onClick = { bridge.promptManager.respondHostKey(true) }) {
                        Text("Yes")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { bridge.promptManager.respondHostKey(false) }) {
                        Text("No")
                    }
                },
            )
        }
        is PromptRequest.Password -> {
            var password by remember(current) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { bridge.promptManager.cancelPrompt() },
                title = { Text("Password required") },
                text = {
                    Column {
                        Text("${current.username}@${current.hostname}")
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { bridge.promptManager.respondPassword(password) }) {
                        Text("Connect")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { bridge.promptManager.cancelPrompt() }) {
                        Text("Cancel")
                    }
                },
            )
        }
        is PromptRequest.KeyboardInteractive -> {
            var answers by remember(current) {
                mutableStateOf(current.prompts.map { "" })
            }
            AlertDialog(
                onDismissRequest = { bridge.promptManager.cancelPrompt() },
                title = { Text(current.name?.takeIf { it.isNotBlank() } ?: "Authentication") },
                text = {
                    Column {
                        if (!current.instruction.isNullOrBlank()) {
                            Text(current.instruction)
                            Spacer(Modifier.height(8.dp))
                        }
                        current.prompts.forEachIndexed { index, field ->
                            OutlinedTextField(
                                value = answers.getOrElse(index) { "" },
                                onValueChange = { value ->
                                    answers = answers.toMutableList().also { it[index] = value }
                                },
                                label = { Text(field.text) },
                                singleLine = true,
                                visualTransformation = if (field.echo) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { bridge.promptManager.respondKeyboardInteractive(answers) }) {
                        Text("Connect")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { bridge.promptManager.cancelPrompt() }) {
                        Text("Cancel")
                    }
                },
            )
        }
    }
}

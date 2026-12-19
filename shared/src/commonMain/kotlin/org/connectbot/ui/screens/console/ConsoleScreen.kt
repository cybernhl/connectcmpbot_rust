package org.connectbot.ui.screens.console

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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

                    Terminal(
                        terminalEmulator = bridge.terminalEmulator,
                        modifier = Modifier.fillMaxSize(),
                        initialFontSize = fontSize.sp,
                        modifierManager = bridge.keyHandler,
                        delKeyMode = delKeyMode,
                        keyboardEnabled = true
                    )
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

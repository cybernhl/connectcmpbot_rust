package org.connectbot.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import org.connectbot.Res
import org.connectbot.app_name
import org.connectbot.hostpref_add_host
import org.connectbot.empty_hosts_message
import idv.neo.communication.SshEngine
import org.connectbot.data.entity.Host
import org.connectbot.transport.Transport
import org.connectbot.ui.screens.hostlist.HostListViewModel
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostListScreen(
    viewModel: HostListViewModel,
    onNavigateToEditHost: (Host?) -> Unit,
    onNavigateToConsole: (Host) -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()
    // SSH 引擎選擇（預設 russh 真連線；cbssh/fake 可切換）。
    var sshEngine by remember { mutableStateOf(Transport.sshEngine) }
    var showEngineMenu by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.app_name)) },
                actions = {
                    Box {
                        TextButton(onClick = { showEngineMenu = true }) {
                            Text("SSH: ${sshEngine.name.lowercase()}")
                        }
                        DropdownMenu(
                            expanded = showEngineMenu,
                            onDismissRequest = { showEngineMenu = false }
                        ) {
                            SshEngine.entries.forEach { engine ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            when (engine) {
                                                SshEngine.RUSSH -> "russh (default)"
                                                SshEngine.CBSSH -> "cbssh"
                                                SshEngine.FAKE -> "fake (demo echo)"
                                            }
                                        )
                                    },
                                    onClick = {
                                        sshEngine = engine
                                        Transport.sshEngine = engine
                                        showEngineMenu = false
                                    }
                                )
                            }
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { onNavigateToEditHost(null) }) {
                Icon(Icons.Default.Add, contentDescription = stringResource(Res.string.hostpref_add_host))
            }
        }
    ) { padding ->
        if (uiState.isLoading) {
            Box(modifier = Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (uiState.hosts.isEmpty()) {
            Box(modifier = Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(Res.string.empty_hosts_message))
            }
        } else {
            LazyColumn(modifier = Modifier.padding(padding).fillMaxSize()) {
                items(uiState.hosts) { host ->
                    ListItem(
                        headlineContent = { Text(host.nickname) },
                        supportingContent = { Text("${host.protocol}://${host.hostname}") },
                        leadingContent = { Icon(Icons.Default.Computer, contentDescription = null) },
                        modifier = Modifier.clickable { onNavigateToConsole(host) }
                    )
                }
            }
        }
    }
}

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import org.connectbot.Res
import org.connectbot.app_name
import org.connectbot.hostpref_add_host
import org.connectbot.empty_hosts_message
import org.connectbot.data.entity.Host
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

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.app_name)) }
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

package com.live.lang.ui.anchor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.live.lang.state.AnchorListUiState
import com.live.lang.viewmodel.anchor.AnchorListViewModel
import org.koin.compose.koinInject

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import com.live.lang.model.Anchor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun AnchorListScreen(
    viewModel: AnchorListViewModel = koinInject(),
    onAnchorClick: (Anchor) -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Anchor List") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
                actions = {
                    IconButton(onClick = { viewModel.refreshAnchors() }) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Refresh List"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (val state = uiState) {
                is AnchorListUiState.Loading -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                is AnchorListUiState.Success -> {
                    if (state.anchors.isEmpty()) {
                        EmptyState(message = "暫無主播")
                    } else {
                        AnchorList(
                            anchors = state.anchors,
                            onAnchorClick = { anchor -> // <--- 處理點擊事件
                                println("AnchorClicked: ${anchor.title}, PFID: ${anchor.pfid}")
                                onAnchorClick(anchor) // <--- 調用從 NavigationGraph 傳來的回調
                            }
                        )
                    }
                }
                is AnchorListUiState.Error -> {
                    ErrorState(message = state.message, onRetry = { viewModel.refreshAnchors() })
                }
                is AnchorListUiState.Empty -> {
                    EmptyState(message = "暫無主播")
                }

                AnchorListUiState.Refresh -> TODO()
            }
        }
    }
}

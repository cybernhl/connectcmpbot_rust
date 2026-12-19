package com.live.lang.ui.live


import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController

import com.live.lang.model.Anchor
import com.live.lang.di.JSON
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
//import chaintech.videoplayer.host.MediaPlayerError
//import chaintech.videoplayer.host.MediaPlayerEvent
//import chaintech.videoplayer.model.VideoPlayerConfig
//import chaintech.videoplayer.model.WatermarkConfig
//import chaintech.videoplayer.ui.video.VideoPlayerComposable
//import chaintech.videoplayer.util.isMobile
import idv.neo.utils.log.Log
import kotlinx.coroutines.launch
//import network.chaintech.sdpcomposemultiplatform.sdp
//import network.chaintech.sdpcomposemultiplatform.ssp
//import VideoPlayer
import org.jetbrains.compose.resources.painterResource
import org.openani.mediamp.compose.MediampPlayerSurface
//import org.openani.mediamp.compose.rememberMediampPlayer
import org.openani.mediamp.playUri


//@OptIn(ExperimentalMaterial3Api::class)
//@Composable
//fun AnchorLivingScreen(
//    anchor: com.live.lang.model.Anchor,
//    navController: NavHostController
//) {
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnchorLivingScreen(
    anchorJson: String,
    navController: NavHostController
) {
    val anchor: Anchor? = remember(anchorJson) {
        try {
            JSON.decodeFromString<Anchor>(anchorJson)

        } catch (e: Exception) {
            // 在實際應用中，這裡應該有更完善的錯誤處理
            println("Error decoding Anchor JSON: ${e.message}")
            null
        }
    }
//    val player = rememberMediampPlayer()
//    val scope = rememberCoroutineScope()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(anchor?.title?.take(20) + if (anchor?.title?.length!! > 20) "..." else "") }, // 顯示主播標題
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp), // 內部內容的 padding
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Top
        ) {
            Text("主播詳情", style = MaterialTheme.typography.headlineSmall)
            Spacer(modifier = Modifier.height(16.dp))

            Text("主播暱稱 (Nick): ${anchor?.nic}", style = MaterialTheme.typography.bodyLarge)
            Text("PFID: ${anchor?.pfid}", style = MaterialTheme.typography.bodyMedium)
            Text("標題 (Title): ${anchor?.title}", style = MaterialTheme.typography.bodyMedium)
            Text(
                "是否正在直播 (Living): ${if (anchor?.living == 1) "是" else "否"}",
                style = MaterialTheme.typography.bodyMedium
            )
            Text("HV: ${anchor?.hv}", style = MaterialTheme.typography.bodyMedium)

            Spacer(modifier = Modifier.height(24.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.LightGray),
                contentAlignment = Alignment.Center
            ) {
                anchor?.let { a ->
//                        scope.launch {
//                            player.playUri("https://video-ws-aws.langhongtw.com/live/6581649Y.flv")
//                        }
//                        MediampPlayerSurface(player, Modifier.fillMaxSize())
//                        VideoPlayer(
//                            modifier = Modifier
//                                .fillMaxSize()
//                                .height(340.dp),
//                            url = j.lr,
//                            autoPlay = true,
//                            showControls = true,
//                        )
                }
            }
        }
    }
}
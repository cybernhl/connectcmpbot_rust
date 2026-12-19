package com.live.lang.ui.anchor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.live.lang.model.Anchor
import idv.neo.utils.log.Log

@Composable
fun AnchorItem(
    anchor: Anchor,
    modifier: Modifier = Modifier,
    onAnchorClick: (Anchor) -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onAnchorClick(anchor) }
            .padding(horizontal = 16.dp)
    ) {
        Row(
            modifier = Modifier
                .padding(vertical = 8.dp) // Row 上下的 padding
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(60.dp)) {
//                KamelImage(
//                    resource = asyncPainterResource(data = anchor.img),
//                    contentDescription = "Anchor image for ${anchor.nic}",
//                    modifier = Modifier
//                        .fillMaxSize()
//                        .clip(RoundedCornerShape(4.dp)),
//                    contentScale = ContentScale.Crop,
//                    onLoading = {
//                        // CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
//                    },
//                    onFailure = { exception ->
//                        println("KamelImage failed to load: ${exception.message}")
//                        // Box(modifier = Modifier.fillMaxSize().background(Color.Gray))
//                    }
//                )
                AsyncImage(
                    model =  ImageRequest.Builder(LocalPlatformContext.current)
                        .data(anchor.img)
                        .crossfade(true)
                        // .placeholder(painterResource(R.drawable.placeholder))
                        // .error(painterResource(R.drawable.error))
                        .scale(coil3.size.Scale.FILL)
                        .build(),
                    contentDescription = "Anchor image for ${anchor.nic}",
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(4.dp)),
                    contentScale = ContentScale.Crop,
                )

                Box(
                    Modifier
                        .size(10.dp)
                        .background(
                            color = if (anchor.living == 1) Color.Green else Color.Red,
                            shape = CircleShape
                        )
                        .align(Alignment.TopEnd)
                        .offset(x = (4).dp, y = (-4).dp)
                )
            }

            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 12.dp)
            ) {
                Text(
                    text = anchor.nic,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 14.sp,
                    maxLines = 1
                )
                Log.e("Show me url : ${anchor.jump.lr}")
                Text(
                    text = "${anchor.jump.getStreamType()} ${anchor.pfid}",
                    style = MaterialTheme.typography.titleMedium,
                    fontSize = 18.sp,
                    maxLines = 1,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Divider(
            modifier = modifier.padding(vertical = 4.dp),
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
            thickness = 0.5.dp
        )
    }
}
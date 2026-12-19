package com.live.lang.ui.anchor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.live.lang.model.Anchor

@Composable
fun AnchorList(
    anchors: List<Anchor>,
    modifier: Modifier = Modifier,
    onAnchorClick: (Anchor) -> Unit
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(
            items = anchors,
            key = { anchor -> anchor.pfid }
        ) { anchor ->
            AnchorItem(
                anchor = anchor,
                onAnchorClick = onAnchorClick
            )
        }
    }
}

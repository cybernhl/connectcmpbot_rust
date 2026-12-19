package org.connectbot.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

@Composable
fun MockConsoleScreen() {
    Column(modifier = Modifier.fillMaxSize()) {
        // 上方 4/5：預留空間 (使用色塊填充)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.8f)
                .background(Color(0xFF6200EE)),
            contentAlignment = Alignment.Center
        ) {
            Text("這是上方 4/5 預留空間\n(可以用來放其他功能)", color = Color.White)
        }

        // 下方 1/5：Console 區域
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.2f)
        ) {
            TerminalComponent()
        }
    }
}

@Composable
expect fun TerminalComponent()

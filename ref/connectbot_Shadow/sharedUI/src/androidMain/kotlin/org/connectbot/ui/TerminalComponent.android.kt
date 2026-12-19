package org.connectbot.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory

@Composable
actual fun TerminalComponent() {
    // 建立一個 Mock 的 TerminalEmulator
    val emulator = remember {
        lateinit var terminal: TerminalEmulator
        terminal = TerminalEmulatorFactory.create(
            initialRows = 10,
            initialCols = 80,
            defaultForeground = Color.Green,
            defaultBackground = Color.Black,
            onKeyboardInput = { data ->
                // 真實回寫：讓輸入的英文字能顯示在畫面上
                terminal.writeInput(data)
            }
        ).apply {
            val welcome = "ConnectBot Embedded Console Mock\r\nType something below:\r\n$ "
            writeInput(welcome.toByteArray())
        }
        terminal
    }

    // 使用 termlib 的 Terminal 組件渲染
    Terminal(
        terminalEmulator = emulator,
        modifier = Modifier.fillMaxSize(),
        keyboardEnabled = true,
        showSoftKeyboard = true
    )
}

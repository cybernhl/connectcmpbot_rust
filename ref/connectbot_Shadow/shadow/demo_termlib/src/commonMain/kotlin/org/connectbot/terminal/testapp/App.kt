package org.connectbot.terminal.testapp

import androidx.compose.runtime.Composable
import org.connectbot.terminal.testapp.ui.theme.TermScreenTestTheme

@Composable
fun App() {
    TermScreenTestTheme {
        ShellScreen()
    }
}

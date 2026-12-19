package org.connectbot.terminal.testapp

import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.connectbot.terminal.testapp.TerminalSession
import java.io.BufferedReader
import java.io.InputStreamReader

actual fun createCommonEmulator(): Any {
    lateinit var manager: TerminalEmulator
    manager = TerminalEmulatorFactory.create(
        initialRows = 24,
        initialCols = 80,
        onKeyboardInput = { data ->
            manager.writeInput(data)
        }
    )
    return manager
}

actual fun writeToEmulator(emulator: Any, data: ByteArray) {
    (emulator as TerminalEmulator).writeInput(data)
}

actual fun applyColorSchemeToEmulator(emulator: Any, ansiColors: IntArray, fg: Color, bg: Color) {
    (emulator as TerminalEmulator).applyColorScheme(
        ansiColors = ansiColors,
        defaultForeground = fg.toArgb(),
        defaultBackground = bg.toArgb()
    )
}

@Composable
actual fun TerminalView(
    emulator: Any,
    modifier: Modifier,
    fontName: String,
    backgroundColor: Color,
    foregroundColor: Color,
    keyboardEnabled: Boolean,
    showSoftKeyboard: Boolean,
    forcedSize: Pair<Int, Int>?
) {
    val context = LocalContext.current
    val typeface = if (fontName == "0xProto") {
        // This is still a bit Android-specific, but it's in androidMain
        try {
            Typeface.createFromAsset(context.assets, "font/0xProtoNerdFontMono-Regular.ttf")
        } catch (e: Exception) {
            Typeface.MONOSPACE
        }
    } else {
        Typeface.MONOSPACE
    }

    Terminal(
        terminalEmulator = emulator as TerminalEmulator,
        modifier = modifier,
        typeface = typeface,
        backgroundColor = backgroundColor,
        foregroundColor = foregroundColor,
        keyboardEnabled = keyboardEnabled,
        showSoftKeyboard = showSoftKeyboard,
        forcedSize = forcedSize
    )
}

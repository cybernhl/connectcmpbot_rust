package org.connectbot.terminal.testapp

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.connectbot.terminal.testapp.Res

/**
 * Represents a terminal session/tab
 */
data class TerminalSession(
    val name: String,
    val emulator: Any, 
    val resourcePath: String
)

@OptIn(ExperimentalResourceApi::class)
suspend fun loadTestIntoSession(session: TerminalSession) {
    try {
        // Accessing Res from the generated package
        val bytes = Res.readBytes("files/" + session.resourcePath)
        writeToEmulator(session.emulator, bytes)
    } catch (e: Exception) {
        e.printStackTrace()
    }
}

@Composable
fun ShellScreen() {
    val scope = rememberCoroutineScope()
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var currentSessionIndex by remember { mutableStateOf(0) }
    var keyboardEnabled by remember { mutableStateOf(false) }

    val showSoftKeyboard = remember { mutableStateOf(true) }

    var useForcedSize by remember { mutableStateOf(false) }
    var customRows by remember { mutableStateOf(24) }
    var customCols by remember { mutableStateOf(80) }
    var showSizeDialog by remember { mutableStateOf(false) }
    var showSettingsMenu by remember { mutableStateOf(false) }

    // Color schemes
    data class ColorScheme(
        val name: String,
        val foreground: Color,
        val background: Color,
        val ansiColors: IntArray
    )

    val colorSchemes = remember {
        listOf(
            ColorScheme(
                name = "Default",
                foreground = Color.White,
                background = Color.Black,
                ansiColors = intArrayOf(
                    0xFF000000.toInt(), 0xFFCD0000.toInt(), 0xFF00CD00.toInt(), 0xFFCDCD00.toInt(),
                    0xFF0000EE.toInt(), 0xFFCD00CD.toInt(), 0xFF00CDCD.toInt(), 0xFFE5E5E5.toInt(),
                    0xFF7F7F7F.toInt(), 0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFFFFFF00.toInt(),
                    0xFF5C5CFF.toInt(), 0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(), 0xFFFFFFFF.toInt()
                )
            ),
            ColorScheme(
                name = "Solarized Light",
                foreground = Color(0xFF657B83),
                background = Color(0xFFFDF6E3),
                ansiColors = intArrayOf(
                    0xFF073642.toInt(), 0xFFDC322F.toInt(), 0xFF859900.toInt(), 0xFFB58900.toInt(),
                    0xFF268BD2.toInt(), 0xFFD33682.toInt(), 0xFF2AA198.toInt(), 0xFFEEE8D5.toInt(),
                    0xFF002B36.toInt(), 0xFFCB4B16.toInt(), 0xFF586E75.toInt(), 0xFF657B83.toInt(),
                    0xFF839496.toInt(), 0xFF6C71C4.toInt(), 0xFF93A1A1.toInt(), 0xFFFDF6E3.toInt()
                )
            )
        )
    }
    var selectedColorScheme by remember { mutableStateOf(0) }

    val availableFonts = listOf("Monospace", "0xProto")
    var selectedFont by remember { mutableStateOf("0xProto") }

    val sessions = remember {
        listOf(
            TerminalSession("Welcome", createCommonEmulator(), "test_output.txt"),
            TerminalSession("256 Colors", createCommonEmulator(), "test_output.txt"),
            TerminalSession("Attributes", createCommonEmulator(), "test_attributes.txt"),
            TerminalSession("Unicode", createCommonEmulator(), "test_unicode.txt"),
            TerminalSession("Scrolling", createCommonEmulator(), "test_scroll.txt")
        )
    }

    LaunchedEffect(Unit) {
        val welcomeText = """
            Terminal Test Application (KMP Shadow)
            ===========================
            Input is echoed for testing.
        """.trimIndent().replace("\n", "\r\n")
        writeToEmulator(sessions[0].emulator, welcomeText.toByteArray())
    }

    val currentSession = sessions[currentSessionIndex]

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            sessions.forEachIndexed { index, session ->
                Button(
                    onClick = {
                        currentSessionIndex = index
                        scope.launch {
                            loadTestIntoSession(session)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (currentSessionIndex == index)
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.secondary
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = session.name.take(4), maxLines = 1)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.End
        ) {
            Box {
                Button(onClick = { showSettingsMenu = true }) {
                    Text("⚙ Settings")
                }
                DropdownMenu(
                    expanded = showSettingsMenu,
                    onDismissRequest = { showSettingsMenu = false }
                ) {
                    colorSchemes.forEachIndexed { index, scheme ->
                        DropdownMenuItem(
                            text = { Text(scheme.name) },
                            onClick = {
                                selectedColorScheme = index
                                sessions.forEach {
                                    applyColorSchemeToEmulator(it.emulator, scheme.ansiColors, scheme.foreground, scheme.background)
                                }
                            }
                        )
                    }
                }
            }
        }

        HorizontalDivider()

        Box(modifier = Modifier.fillMaxSize()) {
            TerminalView(
                emulator = currentSession.emulator,
                modifier = Modifier.fillMaxSize(),
                fontName = selectedFont,
                backgroundColor = colorSchemes[selectedColorScheme].background,
                foregroundColor = colorSchemes[selectedColorScheme].foreground,
                keyboardEnabled = keyboardEnabled,
                showSoftKeyboard = showSoftKeyboard.value,
                forcedSize = if (useForcedSize) Pair(customRows, customCols) else null
            )
        }
    }
}

expect fun createCommonEmulator(): Any
expect fun writeToEmulator(emulator: Any, data: ByteArray)
expect fun applyColorSchemeToEmulator(emulator: Any, ansiColors: IntArray, fg: Color, bg: Color)

@Composable
expect fun TerminalView(
    emulator: Any,
    modifier: Modifier,
    fontName: String,
    backgroundColor: Color,
    foregroundColor: Color,
    keyboardEnabled: Boolean,
    showSoftKeyboard: Boolean,
    forcedSize: Pair<Int, Int>?
)

package org.connectbot

import androidx.compose.runtime.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.NavType
import androidx.navigation.navArgument
import org.connectbot.data.getDatabaseBuilder
import org.connectbot.data.repository.*
import org.connectbot.ui.navigation.NavDestinations
import org.connectbot.ui.screens.HostListScreen
import org.connectbot.ui.screens.HostEditorScreen
import org.connectbot.ui.screens.LoadingScreen
import org.connectbot.ui.screens.hostlist.HostListViewModel
import org.connectbot.ui.screens.hosteditor.HostEditorViewModel
import org.connectbot.ui.screens.console.ConsoleScreen
import org.connectbot.ui.screens.console.ConsoleViewModel
import org.connectbot.ui.theme.ConnectBotTheme
import org.connectbot.util.InMemorySecurePasswordStorage
import org.connectbot.util.ThemeMode
import org.connectbot.transport.RoomKnownHostsStore
import org.connectbot.transport.Transport
import org.connectbot.service.TerminalManager
import org.connectbot.service.LocalTerminalManager
import kotlinx.coroutines.delay
import org.connectbot.util.platformIoDispatcher
import androidx.room.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

@Composable
fun App() {
    val navController = rememberNavController()
    var isLoading by remember { mutableStateOf(true) }
    
    val database = remember {
        getDatabaseBuilder()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(platformIoDispatcher)
            .build()
    }
    
    val hostRepository = remember { HostRepositoryImpl(database) }
    val pubkeyRepository = remember { PubkeyRepositoryImpl(database) }
    val profileRepository = remember { ProfileRepositoryImpl(database) }
    val colorSchemeRepository = remember { ColorSchemeRepositoryImpl(database) }
    
    val hostListViewModel = remember { HostListViewModel(hostRepository) }
    val terminalManager = remember { TerminalManager(hostRepository) }
    // 密碼儲存（程序內記憶體，不落盤）：編輯器存入、連線流程讀出。
    // 0.0.T 前傳 null，輸入的密碼被丟掉且連線永遠拿不到密碼。
    val passwordStorage = remember { InMemorySecurePasswordStorage() }
    remember(passwordStorage) {
        Transport.savedPasswordProvider = { hostId -> passwordStorage.getPassword(hostId) }
        passwordStorage
    }
    // known-hosts 記錄（Room known_hosts 表）：首次確認後記錄，
    // 之後比對，key 變更跳警告。除錯自動通過開關維持預設關。
    remember(database) {
        Transport.knownHostsStore = RoomKnownHostsStore(database.knownHostDao())
        database
    }
    
    // Simulate initial loading
    LaunchedEffect(Unit) {
        delay(1000)
        isLoading = false
    }

    CompositionLocalProvider(LocalTerminalManager provides terminalManager) {
        ConnectBotTheme(themeMode = ThemeMode.SYSTEM) {
            if (isLoading) {
                LoadingScreen()
            } else {
                NavHost(
                    navController = navController,
                    startDestination = NavDestinations.HOST_LIST
                ) {
                    composable(NavDestinations.HOST_LIST) {
                        HostListScreen(
                            viewModel = hostListViewModel,
                            onNavigateToEditHost = { host ->
                                val route = if (host != null) {
                                    "${NavDestinations.HOST_EDITOR}/${host.id}"
                                } else {
                                    "${NavDestinations.HOST_EDITOR}/-1"
                                }
                                navController.navigate(route)
                            },
                            onNavigateToConsole = { host ->
                                navController.navigate("${NavDestinations.CONSOLE}/${host.id}")
                            }
                        )
                    }
                    
                    composable(
                        route = "${NavDestinations.HOST_EDITOR}/{hostId}",
                        arguments = listOf(navArgument("hostId") { type = NavType.LongType })
                    ) { backStackEntry ->
                        val hostId = backStackEntry.savedStateHandle.get<Long>("hostId") ?: -1L
                        val viewModel = remember(hostId) {
                            HostEditorViewModel(
                                hostId = hostId,
                                repository = hostRepository,
                                pubkeyRepository = pubkeyRepository,
                                profileRepository = profileRepository,
                                securePasswordStorage = passwordStorage
                            )
                        }
                        HostEditorScreen(
                            viewModel = viewModel,
                            onNavigateBack = { navController.popBackStack() }
                        )
                    }

                    composable(
                        route = "${NavDestinations.CONSOLE}/{hostId}",
                        arguments = listOf(navArgument("hostId") { type = NavType.LongType })
                    ) { backStackEntry ->
                        val hostId = backStackEntry.savedStateHandle.get<Long>("hostId") ?: -1L
                        val viewModel = remember(hostId) {
                            ConsoleViewModel(hostId = hostId)
                        }
                        ConsoleScreen(
                            viewModel = viewModel,
                            onNavigateBack = { navController.popBackStack() }
                        )
                    }
                }
            }
        }
    }
}

package org.connectbot.transport

import idv.neo.communication.SshEngine
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.connectbot.data.entity.Host
import org.connectbot.data.repository.HostRepository
import org.connectbot.service.BridgeConnectionState
import org.connectbot.service.PromptRequest
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Desktop UI 連線路徑真連線測試（0.0.T）：走使用者實際路徑
 * TerminalManager.openConnectionForHostId → Transport.Ssh
 * （預設引擎）→ CommunicationTransportAdapter → russh/cbssh →
 * CI smoke server，host key / password 經 PromptManager 回應
 * （模擬 UI 對話框），驗證 session 開啟、banner/echo 進 bridge。
 *
 * 背景：使用者實測 Desktop 無法連線，根因是預設引擎 FAKE、
 * adapter password=null 且 callbacks 未接 UI、錯誤被吞。
 * 先前 CI 只測引擎層 smoke，沒覆蓋這條 UI 路徑。
 *
 * 未設 RUSSH_SMOKE_PORT 時跳過真連線（一般 jvmTest 不需要 server），
 * 但預設引擎斷言永遠跑。
 */
class DesktopConnectionPathTest {

    private val port: Int? = System.getenv("RUSSH_SMOKE_PORT")?.toIntOrNull()

    @AfterTest
    fun tearDown() {
        Transport.sshEngine = SshEngine.RUSSH
        Transport.savedPasswordProvider = null
        Transport.knownHostsStore = null
        Transport.debugAutoAcceptHostKey = false
    }

    @Test
    fun defaultEngineIsRusshNotFake() {
        assertEquals(
            SshEngine.RUSSH, Transport.sshEngine,
            "Desktop 開箱預設引擎必須是真引擎，不能是 FAKE",
        )
        assertEquals(
            false, Transport.debugAutoAcceptHostKey,
            "除錯 host key 自動通過開關預設必須關",
        )
        println("DESKTOP-CONNECT-DEFAULT-ENGINE-OK")
    }

    private class FakeHostRepository(private val host: Host) : HostRepository {
        override fun getAllHosts(): Flow<List<Host>> = flowOf(listOf(host))
        override fun getHostsSortedByName(): Flow<List<Host>> = flowOf(listOf(host))
        override fun getHostsSortedByColor(): Flow<List<Host>> = flowOf(listOf(host))
        override suspend fun getHostById(id: Long): Host? = host.takeIf { it.id == id }
        override fun observeSshHosts(): Flow<List<Host>> = flowOf(listOf(host))
        override suspend fun insertHost(host: Host): Long = host.id
        override suspend fun updateHost(host: Host) {}
        override suspend fun deleteHost(host: Host) {}
    }

    /** 模擬 UI 對話框：host key 接受、password 回 smoke-pass。 */
    private suspend fun answerPrompts(
        bridge: TerminalBridge,
        password: String?,
        hostKeyPromptCount: java.util.concurrent.atomic.AtomicInteger? = null,
    ) {
        var lastHostKeyPrompt: PromptRequest.HostKey? = null
        while (true) {
            when (val prompt = bridge.promptManager.promptState.value) {
                is PromptRequest.HostKey -> {
                    // 同一 prompt 可能被輪詢多次，只計一次。
                    if (prompt !== lastHostKeyPrompt) {
                        lastHostKeyPrompt = prompt
                        hostKeyPromptCount?.incrementAndGet()
                    }
                    bridge.promptManager.respondHostKey(true)
                }
                is PromptRequest.Password -> bridge.promptManager.respondPassword(password)
                is PromptRequest.KeyboardInteractive ->
                    bridge.promptManager.respondKeyboardInteractive(prompt.prompts.map { password ?: "" })
                null -> delay(50)
            }
            if (bridge.connectionState.value is BridgeConnectionState.Connected ||
                bridge.connectionState.value is BridgeConnectionState.Disconnected &&
                bridge.connectionError.value != null
            ) {
                // 再等一輪確認沒有後續 prompt
                delay(100)
                if (bridge.promptManager.promptState.value == null) return
            }
        }
    }

    @Test
    fun desktopUiPathConnectsWithPromptPassword() = runBlocking {
        if (port == null) {
            println("DESKTOP-CONNECT-SKIP: RUSSH_SMOKE_PORT not set")
            return@runBlocking
        }
        // 不設 saved password：必須走 password prompt 路徑。
        Transport.savedPasswordProvider = { null }
        Transport.knownHostsStore = InMemoryKnownHostsStore()
        val host = Host(
            id = 1L, nickname = "smoke", protocol = "ssh",
            username = "demo", hostname = "127.0.0.1", port = port!!,
        )
        val manager = TerminalManager(FakeHostRepository(host))
        // suspend 回傳真 bridge 且已在 bridgesFlow（競態修復驗證：
        // 舊版永遠回 null，ConsoleViewModel 立刻誤判失敗）。
        val bridge = assertNotNull(manager.openConnectionForHostId(host.id))
        assertTrue(manager.bridgesFlow.value.contains(bridge))
        val hostKeyPrompts = java.util.concurrent.atomic.AtomicInteger(0)
        val prompts = async { answerPrompts(bridge, "smoke-pass", hostKeyPrompts) }

        withTimeout(30_000) {
            while (bridge.connectionState.value !is BridgeConnectionState.Connected) {
                assertTrue(
                    bridge.connectionError.value == null,
                    "connect failed: ${bridge.connectionError.value}",
                )
                delay(50)
            }
        }
        assertTrue(bridge.isSessionOpen, "session should be open")

        // 鍵盤輸入經 bridge → transport → server echo 回來。
        bridge.terminalEmulator.sendKeyboardInput("hello\n".encodeToByteArray())
        withTimeout(15_000) {
            while (!bridge.recentOutput.value.contains("SMOKE-ECHO:hello")) {
                delay(50)
            }
        }
        assertTrue(
            bridge.recentOutput.value.contains("SMOKE-OK"),
            "banner missing: ${bridge.recentOutput.value}",
        )
        prompts.cancel()
        bridge.closeTransport()
        assertEquals(1, hostKeyPrompts.get(), "首次連線應跳一次 host key prompt")

        // 第二次連線（新 manager、同 known-hosts 記錄）：相同 key
        // 直接通過，不再跳 host key prompt；密碼走已儲存密碼。
        Transport.savedPasswordProvider = { "smoke-pass" }
        val manager2 = TerminalManager(FakeHostRepository(host))
        val bridge2 = assertNotNull(manager2.openConnectionForHostId(host.id))
        val prompts2 = async { answerPrompts(bridge2, "smoke-pass", hostKeyPrompts) }
        withTimeout(30_000) {
            while (bridge2.connectionState.value !is BridgeConnectionState.Connected) {
                assertTrue(
                    bridge2.connectionError.value == null,
                    "second connect failed: ${bridge2.connectionError.value}",
                )
                delay(50)
            }
        }
        assertEquals(1, hostKeyPrompts.get(), "known-hosts 命中時不應再跳 host key prompt")
        prompts2.cancel()
        bridge2.closeTransport()
        println("DESKTOP-KNOWN-HOSTS-OK")
        println("DESKTOP-CONNECT-TEST-OK engine=${Transport.sshEngine}")
    }

    @Test
    fun desktopUiPathWrongPasswordShowsError() = runBlocking {
        if (port == null) {
            println("DESKTOP-CONNECT-SKIP: RUSSH_SMOKE_PORT not set")
            return@runBlocking
        }
        Transport.savedPasswordProvider = { null }
        val host = Host(
            id = 2L, nickname = "smoke-bad", protocol = "ssh",
            username = "demo", hostname = "127.0.0.1", port = port!!,
        )
        Transport.knownHostsStore = InMemoryKnownHostsStore()
        val manager = TerminalManager(FakeHostRepository(host))
        val bridge = assertNotNull(manager.openConnectionForHostId(host.id))
        val prompts = async { answerPrompts(bridge, "wrong-pass") }

        // 錯誤必須浮出來（connectionError），不是空白終端機假裝連線中。
        withTimeout(30_000) {
            while (bridge.connectionError.value == null) {
                delay(50)
            }
        }
        assertNotNull(bridge.connectionError.value)
        assertTrue(bridge.disconnected)
        prompts.cancel()
        bridge.closeTransport()
        println("DESKTOP-CONNECT-ERROR-OK error=${bridge.connectionError.value}")
    }
}

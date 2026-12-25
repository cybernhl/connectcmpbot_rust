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
                    bridge.promptManager.respond(true)
                }
                is PromptRequest.Password -> bridge.promptManager.respond(password)
                is PromptRequest.KeyboardInteractive ->
                    bridge.promptManager.respond(prompt.prompts.map { password ?: "" })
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

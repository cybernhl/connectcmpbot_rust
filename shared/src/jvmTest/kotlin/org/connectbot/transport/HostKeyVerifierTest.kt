package org.connectbot.transport

import idv.neo.communication.HostKeyInfo
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Host key 驗證決策單元測試（0.0.U）：首次 prompt+記錄、
 * 之後相同 key 直接通過、key 變更警告 prompt、拒絕不記錄、
 * 除錯自動通過開關預設關/開啟不記錄。
 */
class HostKeyVerifierTest {

    private fun key(encoded: ByteArray, fp: String) = HostKeyInfo(
        algorithm = "ssh-ed25519",
        encoded = encoded,
        fingerprintSha256 = fp,
    )

    @Test
    fun firstUsePromptsAndRecordsThenMatchesSilently() = runBlocking {
        val store = InMemoryKnownHostsStore()
        val verifier = HostKeyVerifier(store) { false }
        var prompts = 0
        val k = key(byteArrayOf(1, 2, 3), "SHA256:aaa")

        assertTrue(verifier.verify(1L, "example.com", 22, k) { changed ->
            prompts++; assertFalse(changed); true
        })
        assertEquals(1, prompts)

        // 第二次相同 key：不 prompt 直接通過。
        assertTrue(verifier.verify(1L, "example.com", 22, k) {
            prompts++; true
        })
        assertEquals(1, prompts)
        println("HOSTKEY-VERIFIER-FIRST-USE-OK")
    }

    @Test
    fun changedKeyPromptsWithWarningAndRejectKeepsOldRecord() = runBlocking {
        val store = InMemoryKnownHostsStore()
        val verifier = HostKeyVerifier(store) { false }
        val old = key(byteArrayOf(1), "SHA256:old")
        val new = key(byteArrayOf(2), "SHA256:new")
        assertTrue(verifier.verify(1L, "example.com", 22, old) { true })

        // key 變更 + 使用者拒絕：不通過、舊記錄保留。
        assertFalse(verifier.verify(1L, "example.com", 22, new) { changed ->
            assertTrue(changed, "key 變更必須以 keyChanged=true 警告")
            false
        })
        assertTrue(verifier.verify(1L, "example.com", 22, old) {
            error("舊 key 應直接通過")
        })

        // key 變更 + 使用者接受：記錄更新為新 key。
        assertTrue(verifier.verify(1L, "example.com", 22, new) { true })
        assertTrue(verifier.verify(1L, "example.com", 22, new) {
            error("新 key 記錄後應直接通過")
        })
        println("HOSTKEY-VERIFIER-CHANGED-OK")
    }

    @Test
    fun rejectedFirstUseIsNotRecorded() = runBlocking {
        val store = InMemoryKnownHostsStore()
        val verifier = HostKeyVerifier(store) { false }
        val k = key(byteArrayOf(9), "SHA256:zzz")
        assertFalse(verifier.verify(1L, "example.com", 22, k) { false })
        assertEquals(null, store.lookup("example.com", 22, "ssh-ed25519"))
        println("HOSTKEY-VERIFIER-REJECT-OK")
    }

    @Test
    fun debugAutoAcceptDefaultsOffAndDoesNotRecord() = runBlocking {
        assertFalse(Transport.debugAutoAcceptHostKey, "除錯自動通過預設必須關")
        val store = InMemoryKnownHostsStore()
        val verifier = HostKeyVerifier(store) { true }
        val k = key(byteArrayOf(7), "SHA256:dbg")
        assertTrue(verifier.verify(1L, "example.com", 22, k) {
            error("除錯開關開啟時不應 prompt")
        })
        assertEquals(
            null, store.lookup("example.com", 22, "ssh-ed25519"),
            "除錯自動通過不應寫入 known-hosts",
        )
        println("HOSTKEY-VERIFIER-DEBUG-OK")
    }
}

package org.connectbot.transport

import idv.neo.communication.HostKeyInfo
import org.connectbot.data.dao.KnownHostDao
import org.connectbot.data.entity.KnownHost

/**
 * known-hosts 記錄：首次連線顯示 fingerprint 讓使用者確認，
 * 確認後記錄；之後同 hostname/port/algo 且 key 相同直接通過，
 * key 變更再次跳 prompt 警告。0.0.U 前 KnownHost entity/DAO
 * 存在但從未接線，host key 每次都跳 prompt（或更早：預設拒絕）。
 */
interface KnownHostsStore {
    /** 已記錄的 host key（OpenSSH wire format），無記錄回 null。 */
    suspend fun lookup(hostname: String, port: Int, algorithm: String): ByteArray?

    /** 記錄（或取代）host key。hostId 可為 null（跳板等非 Host 條目）。 */
    suspend fun record(
        hostId: Long?,
        hostname: String,
        port: Int,
        algorithm: String,
        encodedKey: ByteArray,
    )
}

/** 程序內記憶體版（測試/無 DB 情境）；正式 app 用 [RoomKnownHostsStore]。 */
class InMemoryKnownHostsStore : KnownHostsStore {
    private val entries = mutableMapOf<Triple<String, Int, String>, ByteArray>()

    override suspend fun lookup(hostname: String, port: Int, algorithm: String): ByteArray? =
        entries[Triple(hostname, port, algorithm)]?.copyOf()

    override suspend fun record(
        hostId: Long?,
        hostname: String,
        port: Int,
        algorithm: String,
        encodedKey: ByteArray,
    ) {
        entries[Triple(hostname, port, algorithm)] = encodedKey.copyOf()
    }
}

/** Room 版：寫入既有 known_hosts 表，跨執行保留。 */
class RoomKnownHostsStore(private val dao: KnownHostDao) : KnownHostsStore {
    override suspend fun lookup(hostname: String, port: Int, algorithm: String): ByteArray? =
        dao.getAll().firstOrNull {
            it.hostname == hostname && it.port == port && it.hostKeyAlgo == algorithm
        }?.hostKey

    override suspend fun record(
        hostId: Long?,
        hostname: String,
        port: Int,
        algorithm: String,
        encodedKey: ByteArray,
    ) {
        dao.getAll()
            .filter { it.hostname == hostname && it.port == port && it.hostKeyAlgo == algorithm }
            .forEach { dao.delete(it) }
        dao.insert(
            KnownHost(
                hostId = hostId,
                hostname = hostname,
                port = port,
                hostKeyAlgo = algorithm,
                hostKey = encodedKey,
            )
        )
    }
}

/**
 * Host key 驗證決策（與 UI 解耦，可單元測試）：
 * 1. 除錯自動通過開關開啟時印 fingerprint 並通過（不記錄，
 *    避免除錯繞過污染正式 known-hosts）。開關預設關，
 *    正式版不無條件自動通過。
 * 2. known-hosts 有記錄且 key 相同 → 直接通過，不跳 prompt。
 * 3. 無記錄（首次）或 key 變更 → [prompt] 問使用者
 *    （keyChanged=true 表示與已記錄不同，UI 須警告）；
 *    使用者接受才記錄並通過，拒絕不記錄。
 */
class HostKeyVerifier(
    private val store: KnownHostsStore?,
    private val debugAutoAccept: () -> Boolean,
) {
    suspend fun verify(
        hostId: Long?,
        hostname: String,
        port: Int,
        key: HostKeyInfo,
        prompt: suspend (keyChanged: Boolean) -> Boolean,
    ): Boolean {
        if (debugAutoAccept()) {
            println(
                "DEBUG host key auto-accepted (debugAutoAcceptHostKey on): " +
                    "$hostname:$port ${key.algorithm} ${key.fingerprintSha256}"
            )
            return true
        }
        val recorded = store?.lookup(hostname, port, key.algorithm)
        if (recorded != null && recorded.contentEquals(key.encoded)) {
            return true
        }
        val accepted = prompt(recorded != null)
        if (accepted) {
            store?.record(hostId, hostname, port, key.algorithm, key.encoded)
        }
        return accepted
    }
}

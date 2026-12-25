package org.connectbot.util

interface SecurePasswordStorage {
    fun savePassword(hostId: Long, password: String?)
    fun getPassword(hostId: Long): String?
    fun hasPassword(hostId: Long): Boolean
    fun deletePassword(hostId: Long)
}

/**
 * 程序內記憶體密碼儲存：Host 編輯器輸入的密碼在本次執行期間
 * 供連線使用，不落盤。0.0.T 前 App 傳 null，輸入的密碼存檔時
 * 直接被丟掉。持久化安全儲存（Keystore/Keychain）待平台實作，
 * 在那之前明文不寫磁碟。
 */
class InMemorySecurePasswordStorage : SecurePasswordStorage {
    private val passwords = mutableMapOf<Long, String>()

    override fun savePassword(hostId: Long, password: String?) {
        if (password.isNullOrEmpty()) passwords.remove(hostId)
        else passwords[hostId] = password
    }

    override fun getPassword(hostId: Long): String? = passwords[hostId]

    override fun hasPassword(hostId: Long): Boolean = passwords.containsKey(hostId)

    override fun deletePassword(hostId: Long) {
        passwords.remove(hostId)
    }
}

package org.connectbot.util

interface SecurePasswordStorage {
    fun savePassword(hostId: Long, password: String?)
    fun getPassword(hostId: Long): String?
    fun hasPassword(hostId: Long): Boolean
    fun deletePassword(hostId: Long)
}

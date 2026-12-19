package org.connectbot.data.repository

import kotlinx.coroutines.flow.Flow
import org.connectbot.data.entity.KeyStorageType
import org.connectbot.data.entity.Pubkey

interface PubkeyRepository {
    fun observeAll(): Flow<List<Pubkey>>
    fun observeByStorageType(type: KeyStorageType): Flow<List<Pubkey>>
    fun observePubkey(pubkeyId: Long): Flow<Pubkey?>
    suspend fun getAll(): List<Pubkey>
    suspend fun getById(pubkeyId: Long): Pubkey?
    suspend fun getByNickname(nickname: String): Pubkey?
    suspend fun getBackupable(): List<Pubkey>
    suspend fun getExportable(): List<Pubkey>
    suspend fun getStartupKeys(): List<Pubkey>
    suspend fun save(pubkey: Pubkey): Pubkey
    suspend fun delete(pubkey: Pubkey)
    suspend fun updateBackupPermission(pubkeyId: Long, allowBackup: Boolean)
}

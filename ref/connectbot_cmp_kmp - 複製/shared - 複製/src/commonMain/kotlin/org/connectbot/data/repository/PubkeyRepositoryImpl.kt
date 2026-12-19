package org.connectbot.data.repository

import kotlinx.coroutines.flow.Flow
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.data.entity.KeyStorageType
import org.connectbot.data.entity.Pubkey

class PubkeyRepositoryImpl(
    private val database: ConnectBotDatabase
) : PubkeyRepository {
    private val pubkeyDao = database.pubkeyDao()

    override fun observeAll(): Flow<List<Pubkey>> = pubkeyDao.observeAll()
    override fun observeByStorageType(type: KeyStorageType): Flow<List<Pubkey>> = pubkeyDao.observeByStorageType(type)
    override fun observePubkey(pubkeyId: Long): Flow<Pubkey?> = pubkeyDao.observeById(pubkeyId)
    override suspend fun getAll(): List<Pubkey> = pubkeyDao.getAll()
    override suspend fun getById(pubkeyId: Long): Pubkey? = pubkeyDao.getById(pubkeyId)
    override suspend fun getByNickname(nickname: String): Pubkey? = pubkeyDao.getByNickname(nickname)
    override suspend fun getBackupable(): List<Pubkey> = pubkeyDao.getBackupable()
    override suspend fun getExportable(): List<Pubkey> = pubkeyDao.getExportable()
    override suspend fun getStartupKeys(): List<Pubkey> = pubkeyDao.getStartupKeys()

    override suspend fun save(pubkey: Pubkey): Pubkey = if (pubkey.id == 0L) {
        val newId = pubkeyDao.insert(pubkey)
        pubkey.copy(id = newId)
    } else {
        pubkeyDao.update(pubkey)
        pubkey
    }

    override suspend fun delete(pubkey: Pubkey) = pubkeyDao.delete(pubkey)
    override suspend fun updateBackupPermission(pubkeyId: Long, allowBackup: Boolean) = 
        pubkeyDao.updateBackupPermission(pubkeyId, allowBackup)
}

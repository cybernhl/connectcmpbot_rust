package org.connectbot.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.connectbot.data.entity.Host

class MockHostRepository : HostRepository {
    private val mockHosts = listOf(
        Host(id = 1, nickname = "Production SSH", hostname = "prod.example.com", protocol = "ssh", color = "#FF0000"),
        Host(id = 2, nickname = "Home Router", hostname = "192.168.1.1", protocol = "ssh", color = "#00FF00"),
        Host(id = 3, nickname = "Local Shell", protocol = "local", color = "#0000FF")
    )

    override fun getAllHosts(): Flow<List<Host>> = flowOf(mockHosts)
    override fun getHostsSortedByName(): Flow<List<Host>> = flowOf(mockHosts.sortedBy { it.nickname })
    override fun getHostsSortedByColor(): Flow<List<Host>> = flowOf(mockHosts.sortedBy { it.color })
    override suspend fun getHostById(id: Long): Host? = mockHosts.find { it.id == id }
    override fun observeSshHosts(): Flow<List<Host>> = flowOf(mockHosts.filter { it.protocol == "ssh" })
    override suspend fun insertHost(host: Host): Long = 0
    override suspend fun updateHost(host: Host) {}
    override suspend fun deleteHost(host: Host) {}
}

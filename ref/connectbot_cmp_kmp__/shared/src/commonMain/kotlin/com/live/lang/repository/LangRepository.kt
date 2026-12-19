package com.live.lang.repository

import com.live.lang.api.ApiResult
import com.live.lang.api.LangApi
import com.live.lang.model.Anchor
import idv.neo.utils.log.Log
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.ServerResponseException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

public class LangRepository(private val api: LangApi) {
    private val AllAnchors = LinkedHashMap<Int, Anchor>()
    public fun fetchHotLiveList( page: Int=1,  page_szie: Int=100,  type: String="hot"): Flow<ApiResult<List<Anchor>>> = flow {
        emit(ApiResult.loading())
        try {
            api.fetchHotLiveList( page, page_szie, type)?.let { response ->
                response.data?.let { data ->
                    Log.e( "Show total hot : ${data.total}")
                    data.list?.let {
                        emit(ApiResult.success(it))
                    } ?: run {
                        emit(ApiResult.success(emptyList()))
                    }
                } ?: run {
                    emit(ApiResult.success(emptyList()))
                }
//                val list = response.data?.list
//                emit(ApiResult.success(list ?: emptyList()))
            }
//            //    ?: emit(ApiResult.exception(Exception("API response is null"))) // 处理 response 为 null 的情况
        } catch (e: ClientRequestException) {
            emit(ApiResult.exception(e))
        } catch (e: ServerResponseException) {
            emit(ApiResult.exception(e))
        } catch (e: Exception) {
            Log.e( "Show Exception  ${e}")
            emit(ApiResult.exception(e))
        }
    }

    public fun fetchAllHotLiveList(): Flow<ApiResult<List<Anchor>>> = flow {
        emit(ApiResult.loading())
        try {
            val pageSize = 100
            var currentPage = 1
            val currentAllAnchor = mutableListOf<Anchor>()
            var totalPages = currentPage // 初始化总页数，至少为 1
            //            do {
//                api.fetchHotLiveList(currentPage, pageSize, "hot")?.let { response ->
//                    response.data?.let { data ->
//                        totalPages = (data.total + pageSize - 1) / pageSize // 计算总页数
//                        currentPage = data.pindex + 1 // 更新当前页码
//                        data.list?.let { anchors ->
//                            allAnchors.addAll(anchors)
//                        }
//                    }
//                } ?: break // 如果 response 或 data 为 null，则跳出循环
//            } while (currentPage <= totalPages)
//            while (currentPage <= totalPages) {
//                fetchHotLiveList(currentPage, pageSize, "hot").collect { result ->
//                    when (result) {
//                        is ApiResult.Success -> {
//                            result.result?.let { anchors ->
//                                allAnchors.addAll(anchors)
//                                totalPages = (anchors.size + pageSize - 1) / pageSize // 根据第一页数据计算总页数
//                            }
//                        }
//                        is ApiResult.Exception -> {
//                            //TODO
//                            throw result.throwable // 或者 emit(ApiResult.exception(result.throwable))
//                        }
//                        else -> {
//                            //TODO
//                            // 忽略其他状态，例如 Loading
//                        }
//                    }
//                }
//                currentPage++ // 更新当前页码，准备获取下一页数据
//            }
            while (currentPage <= totalPages) {
                api.fetchHotLiveList(currentPage, pageSize, "hot")?.let { response ->
                    response.data?.let { data ->
                        Log.e(  "Show total hot : ${data.total}")
                        totalPages = (data.total + pageSize - 1) / pageSize // 计算总页数
                        currentPage = data.pindex + 1 // 更新当前页码，准备获取下一页数据
                        data.list?.let { anchors ->
                            currentAllAnchor.addAll(anchors)
                            anchors.forEach { anchor ->
                                AllAnchors[anchor.pfid] = anchor
                            }
                        }
                    }
                } ?: break // 如果 response 或 data 为 null，则跳出循环
            }
//            // 比对 AllAnchors 和 currentAllAnchor，移除 AllAnchors 中不存在于 currentAllAnchor 的元素
//            val anchorsToRemove = AllAnchors.filter { entry ->
//                !currentAllAnchor.any { it.pfid == entry.key }
//            }.keys
//
//            anchorsToRemove.forEach { uid ->
//                AllAnchors.remove(uid)
//            }

//            // 比对 AllAnchors 和 currentAllAnchor，将 AllAnchors 中不存在于 currentAllAnchor 的 Anchor 的 living 属性设置为 0
//            AllAnchors.forEach { (uid, anchor) ->
//                if (!currentAllAnchor.any { it.pfid == uid }) {
//                    anchor.living = 0
//                }
//            }

            val anchorsToRestore = mutableListOf<Anchor>() // 用于存储需要恢复 living 的 Anchor

            AllAnchors.forEach { (uid, anchor) ->
                if (!currentAllAnchor.any { it.pfid == uid }) {
                    // 如果 currentAllAnchor 中没有，则将 living 设置为 0
                    anchor.living = 0
                } else if (anchor.living == 0) {
                    // 如果 AllAnchors 中 living 为 0，但在 currentAllAnchor 中存在，则先取出
                    anchorsToRestore.add(anchor)
                    AllAnchors.remove(uid) // 从 AllAnchors 中移除
                }
            }

            // 恢复 living 为 1，并重新放入 AllAnchors
            anchorsToRestore.forEach { anchor ->
                anchor.living = 1
                AllAnchors[anchor.pfid] = anchor // 重新放入 AllAnchors
            }

//            emit(ApiResult.success(currentAllAnchor))
            // 发出 AllAnchors 的列表
            emit(ApiResult.success(AllAnchors.values.toList()))
        } catch (e: ClientRequestException) {
            emit(ApiResult.exception(e))
        } catch (e: ServerResponseException) {
            emit(ApiResult.exception(e))
        } catch (e: Exception) {
            Log.e(  "Show Exception  ${e}")
            emit(ApiResult.exception(e))
        }
    }
}
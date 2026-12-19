package com.live.lang.api

import com.live.lang.model.ApiBaseItem
import com.live.lang.model.HotData
import de.jensklingenberg.ktorfit.http.GET
import de.jensklingenberg.ktorfit.http.Query

public const val LANG_API_URL: String = "https://api.lang.live/"

public interface LangApi {

    @GET("langweb/v1/home/live_list")
    public suspend fun fetchHotLiveList(@Query("page") page: Int,
                                        @Query("psize") psize: Int,
                                        @Query("type") type: String): ApiBaseItem<HotData>
}
package com.live.lang.model

import idv.neo.utils.log.Log
import kotlinx.serialization.Serializable

@Serializable
public class CommonBaseData<T> : BaseRespBean<ApiBaseItem<T>>() {

    public fun onCommonDataSuccess(block: (data: T?) -> Unit) {
        onSuccess { baseDataBean ->
            if (baseDataBean != null && baseDataBean.code == 0) {
                Log.e("Show me data ${baseDataBean.data}")
//                block.invoke(baseDataBean.data?.firstOrNull())
            }
        }
    }

    public fun onCommonDataFailure(block: (msg: String?) -> Unit) {
        onFailure {
            block.invoke(it)
        }
        onSuccess { baseDataBean ->
            if (baseDataBean != null) {
                if (baseDataBean.code != 200) {
                    block(baseDataBean.message)
                }
            } else {
                block("return data error , code = $ret")
            }
        }
    }
}
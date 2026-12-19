package com.live.lang.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class Jump(
    @SerialName("ci")
    val ci: Int,
    @SerialName("head")
    val head: String,
    @SerialName("j_type")
    val jType: Int,
    @SerialName("li")
    val li: String,
    @SerialName("lk")
    val lk: String,
    @SerialName("lr")
    val lr: String,
    @SerialName("lr_hls")
    val lrHls: String,
    @SerialName("lr_srt")
    val lrSrt: String,
    @SerialName("name")
    val name: String,
    @SerialName("pfid")
    val pfid: Int,
    @SerialName("sd")
    val sd: Int,
    @SerialName("st")
    val st: Int
){
    public fun getStreamType(): String {
        if (lr == null) return "unknown"

//        if (lr.startsWith("https://video-ws-aws.lv-play.com/live/") && lr.endsWith("Y.flv")) return "f"
//        if (lr.startsWith("https://video-ws-aws.lv-play.com/live/") && lr.endsWith("S.flv")) return "fs"
//
//        if (lr.startsWith("https://video-tx-int.lv-play.com/live/") && lr.endsWith("Y.flv")) return "t"
//        if (lr.startsWith("https://video-tx-int.lv-play.com/live/") && lr.endsWith("S.flv")) return "ts"
        if (lr.startsWith("https://video-ws-aws.langhongtw.com/live/") && lr.endsWith("Y.flv")) return "f"
        if (lr.startsWith("https://video-ws-aws.langhongtw.com/live/") && lr.endsWith("S.flv")) return "fs"

        if (lr.startsWith("https://video-tx-aws.langhongtw.com/live/") && lr.endsWith("Y.flv")) return "t"
        if (lr.startsWith("https://video-tx-aws.langhongtw.com/live/") && lr.endsWith("Y_s4p.flv")) return "t"
        if (lr.startsWith("https://video-tx-aws.langhongtw.com/live/") && lr.endsWith("S.flv")) return "ts"
        if (lr.startsWith("https://video-tx-aws.langhongtw.com/live/") && lr.endsWith("S_s4p.flv")) return "ts"

        if (lr.startsWith("https://pull-bs-flv-dev2.lv-show.com/live/") && lr.endsWith("Y.flv")) return "p2"
        if (lr.startsWith("https://pull-bs-flv-dev.lv-show.com/live/") && lr.endsWith("Y.flv")) return "p"

        if (lr.startsWith("https://pull-bs-flv-dev2.lv-show.com/live/") && lr.endsWith("S.flv")) return "ps2"
        if (lr.startsWith("https://pull-bs-flv-dev.lv-show.com/live/") && lr.endsWith("S.flv")) return "ps"

        val regex = Regex("""https://(.*)/live/(.*)\.flv""")
        val matchResult = regex.find(lr)
        if (matchResult != null) {
            val (domain, code) = matchResult.destructured
            return "$domain $code"
        }

        return "unknown"
    }

}
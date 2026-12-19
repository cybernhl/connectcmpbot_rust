package com.live.lang.shared

actual fun getPlatformShared(): platformShared {
    return AndroidPlatform()
}

private class AndroidPlatform : platformShared {
    override val name: String =
        "${System.getProperty("java.vm.name")}  ${android.os.Build.VERSION.SDK_INT}"
}
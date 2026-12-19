package com.live.lang.shared

actual fun getPlatformShared(): platformShared {
    return JVMPlatform()
}

private class JVMPlatform: platformShared {
    override val name: String = "Java ${System.getProperty("java.version")}"
}
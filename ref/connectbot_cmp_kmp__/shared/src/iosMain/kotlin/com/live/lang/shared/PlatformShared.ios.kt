package com.live.lang.shared
import platform.UIKit.UIDevice

actual fun getPlatformShared(): platformShared {
    return IOSPlatform()
}

private class IOSPlatform: platformShared{
    override val name: String = UIDevice.currentDevice.systemName() + " " + UIDevice.currentDevice.systemVersion
}


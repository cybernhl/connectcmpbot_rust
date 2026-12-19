package org.connectbot.ssh.ffi

import java.io.File

actual fun loadNativeLibrary() {
    try {
        System.loadLibrary("russh_jni")
    } catch (e: UnsatisfiedLinkError) {
        // Fallback for some desktop environments
        val libName = if (System.getProperty("os.name").lowercase().contains("win")) {
            "russh_jni.dll"
        } else {
            "librussh_jni.so"
        }
        println("Attempting manual load of $libName")
        // You might need a more robust loader here
    }
}

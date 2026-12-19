package org.connectbot.ssh.ffi

actual fun loadNativeLibrary() {
    System.loadLibrary("russh_jni")
}

package idv.neo.russh.ffi


actual fun loadNativeLibrary() {
    System.loadLibrary("russh_jni")
}

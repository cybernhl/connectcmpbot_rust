# Russh-FFI

A Kotlin Multiplatform (KMP) SSH library powered by Rust `russh`.

[English](#english) | [繁體中文](#繁體中文) | [简体中文](#简体中文)

---

## English

### Overview
Russh-FFI provides a JNI bridge for the [russh](https://github.com/warp-tech/russh) Rust library, bringing high-performance, asynchronous SSH capabilities to Kotlin Multiplatform projects (Android, JVM, and iOS).

### Features
- **Async Execution**: Powered by Rust's `tokio` runtime.
- **PTY Support**: Full Pseudo-Terminal support for interactive shells.
- **Cross-Platform**: Unified API for Android, Desktop (JVM), and iOS.
- **Secure**: Leverages Rust's memory safety and modern SSH implementation.

### Prerequisites
- **Rust Toolchain**: `cargo` installed.
- **Android NDK**: Required for Android builds (e.g., version 26+).
- **Cargo NDK**: `cargo install cargo-ndk`.
- **JDK 17+**.
- **macOS & Xcode**: Required for iOS builds.
- **Rust iOS Targets**: `rustup target add aarch64-apple-ios aarch64-apple-ios-sim`.

### Build Instructions
To build the library and compile the Rust binaries:
```bash
# Build JVM host library
./gradlew :russh-ffi:cargoBuildHost

# Build Android aarch64 library (Requires ANDROID_NDK_HOME)
./gradlew :russh-ffi:cargoBuildAndroidAarch64

# Build iOS XCFramework (Requires macOS)
./gradlew :russh-ffi:assembleRussh_ffiReleaseXCFramework

# Assemble all
./gradlew :russh-ffi:assemble
```

### Usage
```kotlin
val session = RusshSession()
session.connect(
    host = "192.168.1.1",
    port = 22,
    user = "username",
    password = "password",
    callback = object : SshCallback {
        override fun onConnected() { println("Connected!") }
        override fun onData(data: ByteArray) { print(String(data)) }
        override fun onError(message: String) { println("Error: $message") }
        override fun onClosed() { println("Closed") }
    },
    cols = 80,
    rows = 24
)
```

---

## 繁體中文

### 概述
Russh-FFI 是一個為 Kotlin Multiplatform (KMP) 設計的 SSH 函式庫，透過 JNI 封裝了 Rust 的 [russh](https://github.com/warp-tech/russh) 實作，為 Android、JVM 與 iOS 平台提供高效能、非同步的 SSH 連線能力。

### 功能特點
- **非同步執行**: 基於 Rust `tokio` 運行時，不阻塞 UI 執行緒。
- **PTY 支援**: 完整的虛擬終端支援，可用於開發互動式 Shell。
- **跨平台**: 統一的 Kotlin API，同時支援 Android、桌面端 (JVM) 與 iOS。
- **安全性**: 利用 Rust 的記憶體安全特性與現代化 SSH 協議實作。

### 編譯需求
- **Rust 工具鏈**: 已安裝 `cargo`。
- **Android NDK**: 用於編譯 Android 版本（建議 26+）。
- **Cargo NDK**: `cargo install cargo-ndk`。
- **JDK 17+**。
- **macOS & Xcode**: 編譯 iOS 版本所需。
- **Rust iOS 目標**: `rustup target add aarch64-apple-ios aarch64-apple-ios-sim`。

### 編譯方式
執行以下 Gradle 任務來編譯 Rust 二進位檔案：
```bash
# 編譯 JVM 版本
./gradlew :russh-ffi:cargoBuildHost

# 編譯 Android aarch64 版本 (需設定 ANDROID_NDK_HOME)
./gradlew :russh-ffi:cargoBuildAndroidAarch64

# 編譯 iOS XCFramework (需在 macOS 環境)
./gradlew :russh-ffi:assembleRussh_ffiReleaseXCFramework
```

---

## 简体中文

### 概述
Russh-FFI 是一个为 Kotlin Multiplatform (KMP) 设计的 SSH 库，通过 JNI 封装了 Rust 的 [russh](https://github.com/warp-tech/russh) 实现，为 Android、JVM 与 iOS 平台提供高性能、异步的 SSH 连接能力。

### 功能特点
- **异步执行**: 基于 Rust `tokio` 运行时，不阻塞 UI 线程。
- **PTY 支持**: 完整的虚拟终端支持，可用于开发交互式 Shell。
- **跨平台**: 统一的 Kotlin API，同时支持 Android、桌面端 (JVM) 与 iOS。
- **安全性**: 利用 Rust 的内存安全特性与现代化 SSH 协议实现。

### 编译需求
- **Rust 工具链**: 已安装 `cargo`。
- **Android NDK**: 用于编译 Android 版本（建议 26+）。
- **Cargo NDK**: `cargo install cargo-ndk`。
- **JDK 17+**。
- **macOS & Xcode**: 编译 iOS 版本所需。
- **Rust iOS 目标**: `rustup target add aarch64-apple-ios aarch64-apple-ios-sim`。

### 编译方式
执行以下 Gradle 任务来编译 Rust 二进制文件：
```bash
# 编译 JVM 版本
./gradlew :russh-ffi:cargoBuildHost

# 编译 Android aarch64 版本 (需设置 ANDROID_NDK_HOME)
./gradlew :russh-ffi:cargoBuildAndroidAarch64

# 编译 iOS XCFramework (需在 macOS 环境)
./gradlew :russh-ffi:assembleRussh_ffiReleaseXCFramework
```

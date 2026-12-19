# Shadow Refactor Log

## 2026-05-27 - Phase 1: demo_termlib Shadowing & KMP Transition

### Tasks Completed:
1.  **termlib Shadow (Initial)**: Created `shadow/termlib` as an Android Library pointing to `termlib/lib` source.
2.  **demo_termlib Shadow**: 
    - Source: `termlib/test-app`.
    - Target: `shadow/demo_termlib`.
    - Converted to Kotlin Multiplatform (KMP).
    - Migrated UI logic (`ShellScreen`, `Icons`, `Theme`) to `commonMain`.
    - Implemented `expect`/`actual` for `TerminalView` and emulator creation.
    - Switched resources to `jetbrains.compose.resources`.
    - Verified compilation for Android (APK produced).
3.  **Source Fixes**:
    - Fixed `KeyboardHandler.kt` in `termlib/lib` to use `Key.MoveHome` instead of deprecated `Key.Home` to support newer Compose versions.

## Phase 2: Deep Shadowing of termlib, protocol, and cbssh

### Tasks Completed:
1.  **termlib KMP Conversion**:
    - Converted `shadow/termlib` to KMP.
    - Moved business logic to `commonMain`.
    - Handled platform-specific UI and JNI in `androidMain`.
    - Verified compilation.
2.  **protocol Shadowing**:
    - Source: `cbssh/protocol`.
    - Converted to KMP.
    - Configured Kaitai Struct generation (Java-based).
    - Mapped generated Java code to `androidMain` and `jvmMain` via `java.srcDir`.
    - Verified compilation (`:protocol:assembleDebug`).
3.  **cbssh Shadowing**:
    - Source: `cbssh/sshlib`.
    - Converted to KMP.
    - Directly depended on `shadow/protocol`.
    - Implemented a "dual-target" approach by duplicating sources into `androidMain` and `jvmMain` to overcome visibility issues with Java-generated protocol classes.
    - Synchronized dependencies (Tink, kstatemachine, etc.).
    - Unified JVM target to 17 to avoid inlining conflicts with modern dependencies.
    - Verified compilation (`:cbssh:assembleDebug`).
4.  **demo_termlib Verification**:
    - Confirmed `shadow/demo_termlib` builds successfully against the new KMP `:termlib`.

### Notes:
- **Common Logic Constraint**: Since `protocol` messages are generated as Java classes, they are invisible to Kotlin's `commonMain`. This currently limits `:cbssh` logic to `androidMain` and `jvmMain`. A future migration to Kaitai's Kotlin backend (once available) would unlock full `commonMain` potential.
- **Java Version**: Switched to `JavaVersion.VERSION_17` to satisfy requirements of libraries like `kstatemachine` and for proper bytecode inlining.

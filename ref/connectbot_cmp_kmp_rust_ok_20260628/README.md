# ConnectBot KMP

This is a migration project of ConnectBot (SSH client for Android) to Compose Multiplatform (KMP).

## Project Structure

*   `:shared`: Common logic and UI using Compose Multiplatform.
*   `:androidApp`: Android-specific entry point and resources.
*   `:desktopApp`: Desktop (JVM) entry point.
*   `:cbssh_sshlib`: SSH protocol and transport logic (KMP).
*   `:termlib`: Terminal emulator and rendering logic (KMP).

## Migration Status

Current migration progress: **45%**

See `docs/migration_status.json` and `docs/migration_master_plan.md` for detailed information.

## How to Run

### Android
Run the `:androidApp` configuration in Android Studio.

### Desktop
Run the `:desktopApp` configuration (currently disabled in `settings.gradle.kts`).

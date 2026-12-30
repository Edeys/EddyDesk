# Build EddyDesk

You only need these steps to change the app. To use it, [download a signed APK](../README.md).

## Fresh checkout

Use JDK 17, Android SDK platform 35, build tools 35.0.0 and 36.0.0, NDK 28.2.13676358 and CMake 3.22.1 with Ninja. Set `ANDROID_HOME` to the SDK directory. Install Python 3.13 for ARM64 or Python 3.11 for Universal. This example uses a POSIX shell.

```sh
git clone --recurse-submodules https://github.com/Edeys/EddyDesk.git
cd EddyDesk
sdkmanager "platforms;android-35" "build-tools;35.0.0" "build-tools;36.0.0" "ndk;28.2.13676358" "cmake;3.22.1"
export MUSE_BUILD_PYTHON="$(command -v python3.13)"
./gradlew -PmodernRuntime=true -PpixelOnly=true :app:assembleDebug
```

For Universal use `MUSE_BUILD_PYTHON="$(command -v python3.11)" ./gradlew :app:assembleDebug`. The legacy flag `pixelOnly` selects ARM64, with no brand restriction. The APK is in `app/build/outputs/apk/debug/`. Copy it before changing the variant. For a regular clone run `git submodule update --init --recursive` before building.

On Windows use `gradlew.bat` and point `$env:MUSE_BUILD_PYTHON` to the selected Python executable. The build needs Internet the first time. It verifies the pinned [Sherpa AAR](../scripts/fetch_sherpa.py) and [native dependencies](../scripts/build_native.py). A previously built app, model import, SDK token and signing credentials are unnecessary for a debug build.

The Kotlin namespace remains `ai.muse.gadgeteverywhere`. The application ID is `io.github.edeys.eddydesk`. Use `-PdeskCheck=true` for a separate test installation. Never use the real paired device to test destructive reset flows.

## Releases

`:app:assembleRelease` produces an unsigned APK without the four signing variables. An installable release needs a persistent keystore. Keep it out of Git. [Release procedure](PUBLISHING.md) · [Testing](VALIDATION.md) · [Upstream](UPSTREAM.md).

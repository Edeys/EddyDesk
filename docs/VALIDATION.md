# Validation

[CI](../.github/workflows/ci.yml) runs the public file checks, isolated pairing and runtime tests on Linux, companion tests and Android builds. Use a clean checkout with submodules.

```sh
python3 scripts/check_public.py
python3 scripts/check_docs.py
python3 -m unittest discover -s scripts -p 'test_*.py'
python3 -m unittest discover -s pc-send-to-eddy/tests -p 'test_*.py'
node --test pc-send-to-eddy/tests/*.test.js
./gradlew -PmodernRuntime=true -PpixelOnly=true :app:testDebugUnitTest :app:assembleDebugAndroidTest
```

The host SDK suite uses POSIX APIs. Follow the Python job in CI with Python 3.11, pytest, libopus and the pinned SDK. [test_sdk.py](../app/src/main/python/androidtv/tests/test_sdk.py) exercises a synthetic BLE peer and simulated Muse service. No real credentials are needed.

The optional voice tests in `DeskVoiceTest` use local sample files under `app/src/androidTest/assets/`. These recordings are excluded from the public repository. Tests that require samples skip when the corresponding set is absent. Use `-PdeskCheck=true` on a dedicated test device.

## Device checks for a beta

1. On a spare Android device install the signed APK. Check the pairing card, open the face and start a short Pomodoro before pairing.
2. Set a robot name, owner name and timer values. Relaunch and check persistence. LAN, wake word and remote controls should initially be disabled.
3. Follow the [two-device instructions](GETTING_STARTED.md). Wait for the connected state. Try one call and one display message, then stop the service.
4. If testing PC integration, use a private network. Verify that a wrong LAN code fails and turning off LAN revokes the previous code.
5. Test an update signed with the original key. Record Android version, ABI and outcomes without identifiers or conversation data. Never reuse another person's pairing files.

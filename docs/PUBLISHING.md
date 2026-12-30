# Prepare a beta

1. Update the Android version name and increment its version code. Update the release links, [changelog](../CHANGELOG.md) and [compatibility notes](COMPATIBILITY.md).
2. Run [validation](VALIDATION.md). Inspect the staged tree and scan the exported Git archive for credentials. Include only the seven extension files listed in [CI](../.github/workflows/ci.yml).
3. Build both variants in [BUILD.md](BUILD.md) using `:app:assembleRelease`. Local signing reads `MUSE_RELEASE_STORE`, `MUSE_RELEASE_STORE_PASSWORD`, `MUSE_RELEASE_KEY_ALIAS` and `MUSE_RELEASE_KEY_PASSWORD` from the environment. Never commit a keystore or plaintext password.
4. Alternatively, the manual [signing workflow](../.github/workflows/release.yml) on main needs a protected GitHub environment named `release` with the base64 keystore in `MUSE_RELEASE_STORE_BASE64` and the three password and alias secrets above. It runs CI, signs the resulting artifacts separately and leaves them for review. It does not publish automatically.
5. Run `apksigner verify --verbose --print-certs` on both. Compare the signer with the original fingerprint below. Run [check_apk.py](../scripts/check_apk.py) for every ABI, including `--require-16k` for the ARM64 build. Check that neither APK contains face recognition weights or private files.
6. Create a draft from the tested commit, attach the two signed APKs, the Chrome ZIP and SHA256SUMS.txt. Mark the beta as a prerelease, publish and verify anonymous downloads against the checksums.

EddyDesk release certificate SHA-256

```text
0D:BD:EE:F5:13:EF:CC:F7:3B:4F:02:51:C6:42:23:DD:3F:96:80:73:99:08:56:4F:DC:5C:5F:CE:16:A3:86:70
```

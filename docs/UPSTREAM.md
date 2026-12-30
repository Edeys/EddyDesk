# Sources

EddyDesk is an independent derivative of [Muse Gadget Everywhere 0.5.0-beta.4](https://github.com/hypery11/muse-gadget-everywhere/tree/2b0199fbac9e6058de464456a6df0d9bad9a6eb3). The initial public snapshot omits the maintainer's development history, test profiles, pairing state and personal utilities. The original attribution is in [NOTICE](../NOTICE).

The [Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk/tree/31cc6f6c244970e3c8ab7bbda42af8a4b1375822) is pinned as a Git submodule. The Android adapter lives in [androidtv](../app/src/main/python/androidtv). Before changing the pin, review changes to its Python entry points, pairing flow, authentication, device description, native dependencies and terms. Rebuild both packages, run the [tests](VALIDATION.md) and check a clean pairing and an in-place update with a dedicated test account.

# EddyDesk

[Tiếng Việt](README.md) · [Android APK](https://github.com/Edeys/EddyDesk/releases/download/v1.0.0-beta.1/EddyDesk-arm64-v8a.apk) · [All beta downloads](https://github.com/Edeys/EddyDesk/releases/tag/v1.0.0-beta.1)

Turn a spare Android phone into a Vietnamese-speaking desk companion with a face, Muse voice calls, reminders and a focus timer. The interface is mainly Vietnamese. No computer or root is required.

1. Put two phones online and turn on Bluetooth. The robot needs Android 7+ and BLE peripheral support. Install the ARM64 APK on it, or the Universal APK for older 32-bit phones. Keep the official Muse app signed in on the other phone.
2. On the robot, open **Robot → Ghép đôi với Muse → Mở trang SDK tokens**. Use your own [Muse SDK token](https://gadgets.muse.ai/settings/sdk-tokens), paste it into EddyDesk and tap **Lưu SDK token**. Never send your token to anyone.
3. On the other phone, open **Muse → Settings → Devices → Developer mode**. Enable **Allow community devices**. Go back to **Devices**.
4. On the robot, tap **Mở ghép đôi (10 phút)**. Allow Nearby Devices and keep the screen open. In Muse on the other phone, tap **+ (Add Device)**. Confirm only the matching `MuseGadget…` name. If asked for Wi-Fi, choose **Use current connection**. No password is needed.
5. On the robot tap **Bật dịch vụ và mở Robot**. Wait for **Đã nối Muse** and tap **Gọi Eddy ngay** to try a call. Confirm the call and grant microphone access when requested.

**Robot → Cá nhân hóa** changes the display name, how reminders address you, task visibility and focus/break lengths. Use the wake phrase shown in Settings, usually “Hey Eddy”. Renaming the robot does not change this phrase. PC integration is optional and uses an independent LAN code over plain HTTP on your trusted network.

Chat, voice, requested media and reminder preferences can reach Muse. Extra device permissions can expose notifications or screen content. Leave them off unless needed. No account or backend is shared with the project author. Use your own SDK token for personal, non-commercial use. No token is bundled. Read [privacy and known limitations](docs/SECURITY.md) and the [Muse SDK token terms](https://gadgets.muse.ai/sdk-terms) before pairing.

Independent project by Edeys, based on [Muse Gadget Everywhere](https://github.com/hypery11/muse-gadget-everywhere) and [Meta Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk). [Build from source](docs/BUILD.md) · [License](LICENSE) · [Notices](NOTICE).

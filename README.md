# adbtune for Android

Your adbtune page as a phone app. No Termux, no Shizuku.

## Build the APK (on your PC)
1. Unzip. On github.com create a **Private** repository.
2. "uploading an existing file": drag in everything *inside* the adbtune-android folder, then Commit.
3. Check that `.github/workflows/build.yml` is there. If not: Add file > Create new file,
   type that path as the name and paste the file's contents.
4. Open the **Actions** tab and wait for "Build APK" (a few minutes).
   A red cross: open it, copy the error lines and send them to Claude.
5. Open the finished run, download **adbtune-apk**, unzip, copy `app-debug.apk` to the phone and install.

## Set up (on the phone, once)
1. Close the Termux server (both use port 8765).
2. Turn on Developer options > Wireless debugging (tick "Always allow on this network").
3. Open adbtune, allow notifications, then Setup > Pair.
4. Wireless debugging > **Pair device with pairing code**. Leave that box open.
5. Pull down the notifications, "Pair adbtune" > Enter code, type the 6 digits, send.
6. Wait for "Done. adbtune is ready."
7. Check Setup > Notification access shows adbtune switched on.
8. In phone settings allow adbtune to auto-start, and set its battery use to unrestricted.
9. Developer options > turn on **Disable adb authorization timeout**, or the pairing can
   expire after a week without connecting.

## PC access
Wi-Fi access > set a password > Turn on. Your ADB Tune app on the PC then asks for it once.
If the phone's IP is no longer 192.168.0.161, build the PC app again with the new one.

## Test these
- Change resolution and don't press Keep: it changes back after 15 s.
- "Close all apps" in the notification.
- Force stop adbtune: does the notification come back? (Not guaranteed.)
- Restart the phone with Wi-Fi on, then use "Close all apps".

Kept apps and saved lists start empty.
`app/debug.keystore` signs your builds. Keep the repository private.

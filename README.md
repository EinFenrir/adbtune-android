# adbtune for Android

Your adbtune page as a phone app. No Termux, no Shizuku.

## Build the APK (on your PC)
1. Unzip. On github.com create a **Private** repository.
2. "uploading an existing file": drag in everything *inside* the adbtune-android folder, then Commit.
3. Check that `.github/workflows/build.yml` is there. If not: Add file > Create new file,
   type that path as the name and paste the file's contents.
4. Open the **Actions** tab and wait for "Build APK" (a few minutes).
5. Open the finished run, download **adbtune-apk**, unzip, install `app-debug.apk`.

## Set up (phone, once)
1. Close any Termux server (it uses port 8765).
2. Developer options > Wireless debugging: turn on.
3. Open adbtune > ☰ > Setup > Pair. Open "Pair device with pairing code", pull down
   notifications, tap "Enter code" on "Pair adbtune", type the 6 digits.
4. ☰ > Setup > Notification access: allow adbtune.
5. Allow auto-start and set battery use to unrestricted.
6. Developer options > turn on **Disable adb authorization timeout**.

## Mobile data
While on Wi-Fi, run `adb tcpip 5555` (for example from LADB). adbtune then connects to
`127.0.0.1:5555` and works on mobile data with no Wi-Fi. Tap **Allow** on the phone the
first time. After a reboot, run `adb tcpip 5555` again.

## PC access
☰ > Wi-Fi access > Turn on. Address is shown there. No password; turn it off when not used.

## Auto-close
After 5 idle minutes adbtune closes its process so RAM drops back down. Android starts it
again right away, so the notification (with free RAM), the Close all button and the PC page
keep working. Change the time or pick Never under ☰ > Auto-close.

## Notes
- Close all spares the app on screen, the keyboard, launcher, protected apps and kept apps.
- Kept apps and saved lists start empty.
- `app/debug.keystore` signs the builds. Keep the repository private.

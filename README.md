# Content Shield

An Android app that locks your own phone down against distractions and impulse use. You pick the apps and websites to block, and Content Shield enforces it at the system level so it can't be undone on a whim: every way of turning a protection off is behind a **waiting period** (30 minutes by default).

It works by becoming the phone's **Device Owner**, which gives it the same authority an employer's device-management app has. That is why setup is a one-time ADB step rather than a normal install.

## Features

- **App blocklist**: suspends any installed app by package name. A blocked app is re-suspended automatically if it is uninstalled and reinstalled.
- **Website blocklist**: an accessibility service reads the URL bar of common browsers (Chrome, Firefox, Edge, Brave, Opera, Samsung Internet, ...) and blocks listed sites.
- **Lock DNS & VPN**: stops changes to Private DNS (forced to AdGuard DNS) and blocks connecting VPNs.
- **Block app installations**: no new apps from Google Play or APK files.
- **Block safe mode**: removes the "boot into Safe Mode" bypass.
- **Uninstall protection**: Content Shield cannot be uninstalled, force-stopped or wiped through Settings or ADB.
- **Disable guest accounts**: no secondary profiles to escape the rules.
- **Delays**: turning off a protection or unblocking an app starts a countdown you must wait out (and can abort). The delay length can itself only be changed through a countdown.

## Requirements

- Android **15 or newer** (`minSdk 35`).
- A computer with **ADB** (Android platform-tools) and a USB cable.
- A phone that can be made Device Owner. Android only allows this when:
  - **no accounts** (Google, Samsung, etc.) are signed in on the device, and
  - ideally the phone is freshly set up or factory reset, with no extra users.
- To build from source: **JDK 21** and the Android SDK (or Android Studio).

> **Read this first.** Device Owner is hard to undo by design. Once Uninstall protection is on, the normal ways out are the in-app delay (wait it out and switch the protection off) or a **factory reset**. Do not enable it on a phone holding data you haven't backed up, and set the delay to something you can live with while testing.

## 1. Get the APK

**Option A: build it**

```bash
git clone https://github.com/jernyx/content-shield-android.git
cd content-shield-android
./gradlew assembleDebug
```

The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

**Option B: Android Studio**: open the project, let Gradle sync, and run *Build > Build APK(s)*.

## 2. Prepare the phone

1. Enable **Developer options** (Settings > About phone > tap *Build number* 7 times).
2. Turn on **USB debugging**.
3. **Remove every account** from the phone (Settings > Passwords & accounts), including Google. Android refuses to set a Device Owner while accounts exist. You can add them back afterwards.
4. If you have extra users or a work profile, remove them too.

## 3. Install and make it Device Owner

Connect the phone, accept the USB debugging prompt, then:

```bash
adb install app/build/outputs/apk/debug/app-debug.apk
adb shell dpm set-device-owner com.example.contentshield/.MyDeviceAdminReceiver
```

Success prints `Success: Device owner set to package ...`.

Common errors:

| Message | Fix |
|---|---|
| `Not allowed to set the device owner because there are already some accounts on the device` | Remove all accounts (step 2.3). |
| `... already several users on the device` | Remove extra users / profiles. |
| `... device is already provisioned` | Some Android versions require a factory-reset phone where the setup wizard was skipped. Reset, skip sign-in during setup, then run the commands above. |

Install the app **before** enabling "Block app installations", otherwise the install can be refused.

## 4. Turn on the accessibility service

The website blocker and the re-blocking of reinstalled apps depend on it.

1. Open Content Shield once.
2. Settings > Accessibility > **ContentShield** > turn it on.

## 5. Configure

1. **Blocklist tab**: tap **+** to add an app (by package name) or a website (`example.com/path`).
2. **Shielding tab**: switch on the protections you want. Turning one off later starts the delay countdown.
3. Re-add your accounts if you removed them; the restrictions you enabled stay in force.

Features that need Device Owner (everything above except viewing the app) are inactive if step 3 didn't succeed.

## Updating the app

```bash
git pull
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

With "Block app installations" on, ADB installs may be refused. Turn that protection off first (wait out the delay), update, then turn it back on. Keep the same signing key between versions or the update will not install over the old one.

## Removing Content Shield

1. In the app, switch off **Uninstall protection** (wait for the countdown).
2. Then uninstall normally. You may need to remove the app as Device Owner. If it still cannot be removed, the reliable way out is a **factory reset**.

## Debugging

```bash
adb logcat -s ContentShield
```

## Limitations

- Website blocking reads browser URL bars by view ID, so it only covers the browsers listed in `BlockerAccessibilityService.kt`. Unlisted browsers are not filtered.
- Browsers and apps can change their UI IDs in updates; the list may need refreshing.
- A determined user with physical access can always factory reset the phone. The goal is friction, not an unbreakable lock.

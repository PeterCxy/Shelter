# Testing the profile rebuild

> **Never test a rebuild on a device whose work profile you want to keep.** Use a disposable emulator.

## Build

Needs JDK 17 and an Android SDK with platform 35.

```sh
git submodule update --init
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest
./gradlew :app:lintDebug            # fails on 3 errors that predate this feature
```

## Emulator

```sh
sdkmanager "system-images;android-34;default;x86_64"
avdmanager create avd -n shelter_disposable -k "system-images;android-34;default;x86_64"
emulator -avd shelter_disposable -port 5584 -no-snapshot
adb -s emulator-5584 install app/build/outputs/apk/debug/app-debug.apk
```

Always pass `-s emulator-5584`, so that a connected phone is never used by mistake. Install test apps into the work profile with `adb -s emulator-5584 install --user <id> app.apk`; `adb -s emulator-5584 shell pm list users` prints the ID. Run `adb -s emulator-5584 shell sync` after installing if the emulator might be killed.

Debug builds have a **Dry run** button that does everything up to the confirmation and can never delete anything.

## What has been tested

Unit tests use fakes for everything destructive. They cover the state machine, interruptions, `WipeGuard`, planning, storage, and the concurrency and timeouts of Quick Reset.

On an API 34 AOSP emulator (x86_64), with real profile removal and provisioning:

| Scenario | Result |
|---|---|
| Normal setup with the setup wizard | Works |
| Rebuild with an app in both profiles, a work-only app, a split APK, a frozen app and system apps | All restored, frozen state kept |
| App that is too old to be installed again | Named before the deletion, has to be accepted |
| Android setup cancelled, then process killed, then device rebooted | Offers to resume, saved APKs intact |
| One installation declined, both processes killed during the next one | Continues there; the declined app is reported and can be retried |
| Work profile paused before preparing and before confirming | Refused, nothing deleted |
| Update from the previous version without a reboot | Refused with an explanation; works after a reboot |
| Dry run | Work profile untouched |
| Quick Reset of 7 apps, one of them frozen | Data cleared, still frozen, personal copy untouched |
| Starting the new activities from another UID | Refused by Android |

### Measured times

Same emulator, 8 apps with 4 to install and 29 MB to copy, dialogs answered by a script. One clean run, so this is an indication and not a benchmark:

| Phase | Time |
|---|---|
| Scan, snapshot, copy, verify, writing install sessions, settings | 0.8 s |
| Removal (Android) | 0.1 s |
| Provisioning (Android and dialogs) | 30.1 s |
| Installation (Android and dialogs) | 21.4 s |
| **Total** | **52.4 s** |

Quick Reset of 7 nearly empty apps took 0.3 s.

## Not tested

- Any physical device or vendor system, and any Android version other than 14
- Large apps, many apps, or a device that is really short of storage (unit tests only)
- The minified release build on a physical device (setup, freezing, Quick Reset and an interrupted rebuild work on the API 34 emulator)
- Organization-owned devices, `installExistingPackage` for affiliated users
- Quick Reset when Android refuses to clear a frozen app (the fallback was not needed on API 34)

## Manual checklist

- [ ] Preparation shows plausible numbers and names every app that can't be restored
- [ ] Cancelling the confirmation leaves the work profile as it was
- [ ] After a full rebuild, the personal apps and their data are unchanged
- [ ] Cancel Android's setup, reboot, resume
- [ ] Kill Shelter while an installation dialog is open, resume
- [ ] Decline an installation, retry it
- [ ] Pause the work profile before confirming: nothing is deleted
- [ ] A second rebuild right after the first works
- [ ] No files are left in `no_backup/rebuild/staging` after finishing
- [ ] Quick Reset keeps frozen apps frozen
- [ ] Light and dark theme, rotation during each step

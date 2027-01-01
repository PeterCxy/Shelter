# Quick Reset and Work Profile Rebuild

Both features are in **Settings → Profile Management**. They need no root, adb, network connection or additional permission.

| | Quick Reset | Rebuild Work Profile |
|---|---|---|
| What it does | Clears the data of selected work apps | Deletes the work profile, lets Android create a new one, reinstalls your apps |
| New work profile | **No**. Anything tied to the profile itself stays the same | Yes |
| Accounts and files in the work profile | Kept, except for what belongs to the cleared apps | Deleted |
| Android version | 9 or later | 7 or later |

Your personal profile is not modified by either of them.

## How a rebuild works

1. **Prepare.** Shelter lists the work apps and decides how each can be brought back. APKs that exist only in the work profile are copied to Shelter's private storage in the personal profile and verified. Nothing has been deleted at this point.
2. **Confirm.** Shelter names every app it can *not* restore. You have to accept that explicitly before you can go on.
3. **Delete.** Shelter asks Android to remove the work profile and waits until it is really gone.
4. **Create.** Android's own setup screen appears. Shelter cannot skip it.
5. **Restore.** Android asks you once to allow Shelter to install apps (turn the switch on, then go back), and then to confirm **each** non-system app.
6. **Report.** Every app is listed as restored, failed, skipped, or to be installed by you.

## How apps are restored

| App | Method |
|---|---|
| Also installed in the personal profile | Installed from the copy that is already on the device |
| Only in the work profile | Installed from the temporary copy, including split APKs |
| System app | Enabled again |
| Anything else | Listed by name before the deletion; you have to reinstall it yourself |

Apps in the last group are those with an unreadable or incomplete APK, an unknown signature, or a target version that Android refuses to install (below API 23 on Android 14, below API 24 on Android 15 and later).

## What is deleted and what is kept

**Deleted with the old profile:** all app data, accounts, files in the work profile's storage, and permissions granted to work apps.

**Restored if selected:** the apps themselves, their frozen state, the auto-freeze list, and Shelter's own settings, including widget and cross-profile permissions.

**Never saved:** app data, passwords, tokens, and Shelter's own authentication key.

You have to grant File Shuttle and usage access permissions to Shelter again.

Apps might get some of their data back from **Android's backup or their own cloud sync** after you sign in. Shelter has no control over that. If you want a clean start, turn it off in the app or the account first.

## If something goes wrong

- Open Shelter again, or use **Resume Interrupted Rebuild** in Settings. Progress survives a crash, a reboot, or a cancelled Android setup.
- Shelter **never repeats a deletion by itself**. If it can't tell whether the profile was removed, it tells you to remove the profile in Android's settings, and continues once it is gone.
- Saved APKs are kept until the rebuild is finished or you discard it. **Delete Saved Rebuild Files** removes them at any time. If the old profile is already gone by then, the apps that only existed there are lost.
- **"Needs an additional permission":** after updating from a version of Shelter without this feature, restart the device once. Android grants the permission to remove the profile at boot.

## Known limitations

- One Android dialog per app is unavoidable. Silent installation is only available on devices managed by an organization.
- Shelter can't see apps that have no user interface unless Shelter installed them. They are **not** included, and Shelter reminds you of that. Write them down.
- Large additional files that some games keep outside of their APK (OBB) are not copied.
- On some vendor systems (e.g. MIUI) the installation of apps in a work profile is restricted, just like with Shelter's normal cloning.
- Profiles on organization-owned devices are refused.
- A rebuild gives you a fresh profile, not a new device. It can't change hardware or device-wide properties, and is no protection against an app recognizing the device.

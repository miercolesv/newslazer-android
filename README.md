# NewsLazer Mobile

Search Usenet, browse newsgroups, and download files to your phone. NewsLazer Mobile is an unofficial app for **Android 13 or later**. You’ll need a Usenet account.

**[Download the latest APK](https://github.com/miercolesv/newslazer-android/releases/latest)**

## Screenshots

Open **Settings → Accent colour** to change the default blue. These screenshots use sample data. Select an image to view it at full size.

| Global search | Accent colours | Newsgroups |
| :---: | :---: | :---: |
| [![Debian 13 search results with the default blue accent](screenshots/global-search.png)](screenshots/global-search.png) | [![Settings showing the six available accent colours](screenshots/accent-picker.png)](screenshots/accent-picker.png) | [![Linux newsgroups with the teal accent](screenshots/newsgroups.png)](screenshots/newsgroups.png) |

| Article list | Reader | NZB files |
| :---: | :---: | :---: |
| [![Discussions in comp.os.linux.misc](screenshots/thread-list.png)](screenshots/thread-list.png) | [![Reading a post about desktop choices for an older laptop](screenshots/reader.png)](screenshots/reader.png) | [![Debian installer and PAR2 recovery files](screenshots/nzb-contents.png)](screenshots/nzb-contents.png) |

| Download options | Active queue | Completed downloads |
| :---: | :---: | :---: |
| [![Repair, extraction and recovery options](screenshots/save-options.png)](screenshots/save-options.png) | [![Download progress and queue controls](screenshots/transfer-queue.png)](screenshots/transfer-queue.png) | [![Completed files with sizes and dates](screenshots/saved-files.png)](screenshots/saved-files.png) |

## Install and sign in

1. On the release page, tap **NewsLazer.apk** under **Assets**. Open the file on your phone to install it.
2. Open **Account** and enter your Usenet username and password. Eweka users can keep the default server `news.eweka.nl` and port `563`. For another provider, enter its server and TLS port.
3. To stay signed in, select **Remember sign-in on this phone**. Tap **Connect**.

## Download your first file

**Using Eweka?** Open **Search**. The app selects **Global** automatically. Try searching for `ubuntu`, tap **Find**, then tap a result to see the destination folder and download options. Tap **View files** to inspect the release or **Cancel** to return to the results. Neither starts a download.

**Already have an NZB?** Go to **Files → Open NZB file** and choose it on your phone. An NZB tells the app which parts to download from Usenet.

1. From a search result, you can download the whole release. From **Files**, tap a single file or choose **Download remaining** to get the rest of the set.
2. Leave **Repair with PAR2 and extract archives** checked, then tap **Download**.
3. Open **Downloads** to track progress. Tap a completed folder to see its files, then tap a file to open it. NewsLazer saves originals and extracted files together under **Download → NewsLazer → release name**. Older files stay where they are.

Downloads continue while you use other apps. Allow notifications to track progress or stop a download. Select more files and tap **Add to queue** to run another batch after this one.

Two optional settings are available when repair and extraction are enabled.

- **Keep only extracted files when extraction succeeds** skips saving the originals from that batch. Leave it off for mixed batches if you want to keep standalone files too. If extraction fails or produces no files, the app keeps the originals.
- **Download recovery volumes only when needed** can skip matching PAR2 volumes when the index confirms that all the downloaded data files are intact.

## More ways to search

| Open | What you can do |
| --- | --- |
| **Search → Recent** | Search recent posts from up to eight groups on your phone. Tap **Refresh** to check for new posts. |
| **Search → Newznab** | Search your own indexer. Enter its HTTPS API address and API key if required, then tap **Use for session**. |
| **Groups** | Find newsgroups by name, bookmark your favorites, and read text posts. |

## Common questions

<details>
<summary>Why can’t I see Global?</summary>

Global appears when you connect to `news.eweka.nl`. The app includes the catalog certificate fingerprint, so setup is automatic. With another provider, use **Recent**, **Newznab**, or an NZB file.

</details>

<details>
<summary>Can I resume an interrupted download?</summary>

Yes. Choose **Pause queue** in **Downloads** to keep your progress. After a force-stop or restart, reopen the app, sign in with the same account and tap **Resume queue**. NewsLazer rechecks saved parts before reusing them. Interrupted archive extraction may run again.

**Stop current** cancels the current batch and moves to the next one. **Discard queue** removes paused batches and their temporary data. Files already saved to Downloads are kept.

The queue holds up to 16 batches and 200,000 parts in total. Downloads share up to 10 connections across files within the active batch. The app stores the queue, file names, article identifiers and partial files privately on the device. It uses an account fingerprint to match the queue to your login. The queue contains no password.

</details>

<details>
<summary>Why didn’t my archive open?</summary>

Download all parts together, including the PAR2 files that help repair missing or damaged data. Leave space for the original archive, temporary files, and extracted files.

The app can unpack ZIP, TAR, GZIP, TGZ, 7z, and uncompressed RAR archives. Use a separate archive app for compressed RAR, password-protected archives, or split ZIP files.

</details>

<details>
<summary>How does the app handle my sign-in and searches?</summary>

**Remember sign-in** encrypts your login on the phone and excludes it from backups. **Account → Sign out** removes it.

- **Global** verifies the catalog certificate before sending your Eweka login and search terms to the NewsLazer catalog over TLS. If verification fails, check for an app update. Only enter a replacement fingerprint if your provider confirms it.
- **Recent** searches downloaded headers on your phone.
- **Newznab** sends queries to your chosen indexer and keeps its API key for the current session.

</details>

<details>
<summary>What are the file and search limits?</summary>

- **NZB imports** support UTF-8 and UTF-16 files up to 16 MiB, 4,000 files, and 100,000 segments.
- **Recent** checks up to 2,000 headers per group. Older posts and incomplete files may be missing.
- **PAR2 repair** supports up to 32,768 source slices, 256 damaged slices, 256 MiB per slice, and 64 GiB of protected data. Available memory can limit repairs.
- **Extraction** also supports ZIP64, split 7z, and split uncompressed RAR4 and RAR5. The app saves files without their folder structure and avoids overwriting existing files.

</details>

## For developers

### Android Studio

Open the folder containing `settings.gradle` and let Android Studio sync the project. The Gradle daemon uses JetBrains Runtime 21. Install Android SDK Platform 37 and the Build Tools requested by Android Studio in **SDK Manager**. Select the **app** configuration to run it on a device or emulator.

The included Gradle Wrapper downloads Gradle 9.6.0 on first use. To build from a terminal, set `JAVA_HOME` to your JDK 21 folder and `ANDROID_HOME` to the Android SDK folder. Run the command for your system from the project root.

| System | Build a debug APK |
| --- | --- |
| Windows PowerShell | `.\gradlew.bat :app:assembleDebug` |
| macOS or Linux | `./gradlew :app:assembleDebug` |

Gradle writes the APK to `app/build/outputs/apk/debug/app-debug.apk`.

Run the offline Java tests with `.\gradlew.bat checkJvm` on Windows or `./gradlew checkJvm` on macOS and Linux. For a live connection test, see the [Eweka test guide](Eweka-test.md).

<details>
<summary>Check download recovery on a physical Android device</summary>

This offline check uses a synthetic file and removes it after verification. It restarts the app process, so wait for any active transfers to finish. Use the same device serial for both phases. Each phase should print `PASS`.

```powershell
$serial = Read-Host "Device serial"
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
adb -s $serial install -r app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
$key = [guid]::NewGuid().ToString()
adb -s $serial shell am instrument -w -e id $key -e phase stage org.newslazer.mobile.test/org.newslazer.mobile.StorageCheck
adb -s $serial shell am instrument -w -e id $key -e phase resume org.newslazer.mobile.test/org.newslazer.mobile.StorageCheck
adb -s $serial uninstall org.newslazer.mobile.test
```

</details>

<details>
<summary>Standalone PowerShell build on Windows</summary>

With the same SDK and JDK settings, run this command in PowerShell from the project root.

```powershell
.\build.ps1
```

The build produces a debug-signed APK at `build/NewsLazer.apk`. Keep `build/debug.keystore` private and reuse it to sign updates. To install on a connected device with USB debugging enabled, run `adb install -r build/NewsLazer.apk`.

</details>

[Third-party licenses](app/src/main/assets/licenses/)

# NewsLazer Mobile

Search Usenet, browse newsgroups, and download files to your phone. NewsLazer Mobile is an unofficial app for **Android 10 or later**. You’ll need a Usenet account.

**[Download the latest APK](https://github.com/miercolesv/newslazer-android/releases/latest)**

## Screenshots

Captured on a Xiaomi Mi 10 in dark mode with sample data.

| Global search | Newsgroups | Completed downloads |
| :---: | :---: | :---: |
| [![Global search results for Ubuntu 24.04](screenshots/search.png)](screenshots/search.png) | [![Newsgroups matching comp.lang](screenshots/groups.png)](screenshots/groups.png) | [![Completed files in the Downloads tab](screenshots/download.png)](screenshots/download.png) |

## Install and sign in

1. On the release page, tap **NewsLazer.apk** under **Assets**. Open the file on your phone to install it.
2. Open **Account** and enter your Usenet username and password. Eweka users can keep the default server `news.eweka.nl` and port `563`. For another provider, enter its server and TLS port.
3. To stay signed in, select **Remember sign-in on this phone**. Tap **Connect**.

## Download your first file

**Using Eweka?** Open **Search**. The app selects **Global** automatically. Try searching for `ubuntu`, tap **Find**, then open a result to see its files.

**Already have an NZB?** Go to **Files → Open NZB file** and choose it on your phone. An NZB tells the app which parts to download from Usenet.

1. Tap a single file, or choose **Download remaining** to get all parts of a split archive and its recovery files together.
2. Leave **Repair with PAR2 and extract archives** checked, then tap **Download**.
3. Open **Downloads** to track progress and tap a completed file to open it. Android stores the originals and extracted files in **Download → NewsLazer**.

Downloads continue while you use other apps. Allow notifications to track progress or stop a download.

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

After a force-stop or phone restart, start the download again manually. The app handles one batch at a time and uses up to 10 connections to download parts in parallel.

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

Open the folder containing `settings.gradle` and let Android Studio sync the project. Set **Gradle JDK** to JDK 17 and install Android SDK Platform 34 and Build Tools 35.0.0 in **SDK Manager**. Select the **app** configuration to run it on a device or emulator.

The included Gradle Wrapper downloads Gradle 8.7 on first use. To build from a terminal, set `JAVA_HOME` to your JDK 17 folder and `ANDROID_HOME` to the Android SDK folder. Run the command for your system from the project root.

| System | Build a debug APK |
| --- | --- |
| Windows PowerShell | `.\gradlew.bat :app:assembleDebug` |
| macOS or Linux | `./gradlew :app:assembleDebug` |

Gradle writes the APK to `app/build/outputs/apk/debug/app-debug.apk`.

Run the offline Java tests with `.\gradlew.bat checkJvm` on Windows or `./gradlew checkJvm` on macOS and Linux. For a live connection test, see the [Eweka test guide](Eweka-test.md).

<details>
<summary>Standalone PowerShell build on Windows</summary>

With the same SDK and JDK settings, run this command in PowerShell from the project root.

```powershell
.\build.ps1
```

The build produces a debug-signed APK at `build/NewsLazer.apk`. Keep `build/debug.keystore` private and reuse it to sign updates. To install on a connected device with USB debugging enabled, run `adb install -r build/NewsLazer.apk`.

</details>

[Third-party licenses](app/src/main/assets/licenses/)

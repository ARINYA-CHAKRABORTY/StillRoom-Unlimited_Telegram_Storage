# StillRoom

StillRoom is an Android photo and video backup app for a private Telegram channel. It uses TDLib for account login and original-quality document transfers. The app runs on Android 11 and later.

## Install and connect

1. For a local test, install the debug APK on an Android phone. If you have Android Studio, open this project, connect your phone with USB debugging enabled, and press **Run**. The build command below gives you the APK for manual installation.
2. Sign in to [my.telegram.org](https://my.telegram.org) on your own device. Open **API development tools**. Register an application with **Android** as its platform, then copy its **App api_id** and **App api_hash**. In a developer build that asks for them, enter both on the **Connect Telegram** screen. Keep them and your login details private.
3. Enter your Telegram phone number with country code, for example `+91…` for India. Enter the verification code and complete Telegram’s other prompts. Telegram can deliver the login code to your existing Telegram session. This app uses an existing Telegram account.
4. Choose **Start a new backup** and confirm. To rebuild a previous Pocket Albums catalog, choose **Find my old backup**, then pick the existing **Pocket Albums Backup** channel. Keep the channel private, with a single owner and auto-delete disabled.
5. Open **Folders → Allow photo and video access**. Choose full media access if you want the app to back up whole folders. Then tap **Allow original photos** and grant access so Android can return unredacted original images.
6. Tap a photo or video folder with backup off to preview it. You can open local photos and videos before choosing **Automatic backup**. To back up just a few, tap **Select items**, choose them, and tap **Back up selected**. This leaves the folder switch off. Enable a small folder first. Open **Backup** and tap **Back up now**. Keep the phone on an unmetered network, such as Wi-Fi, or change the network setting in **Backup → Backup tools**.
7. When an item says **Backed up**, check the channel in the official Telegram app. The media should appear as a document. Confirm the date in the Pocket Albums timeline and open the item from the viewer.

For an in-app guide, go to **Backup → Quick guide**.

## Build on Windows

1. Install [Android Studio](https://developer.android.com/studio) and use its bundled JDK as the Gradle JDK. In SDK Manager install **Android SDK Platform 35**, **Android SDK Build-Tools 35.0.0**, and **Android SDK Platform-Tools**.
2. Open `C:\Projects\telegram unlimited new` as an existing project and allow Gradle sync to finish. Android Studio sets up the SDK location. For a command-line setup, set `ANDROID_HOME` to the SDK folder and use JDK 17 or a compatible newer Gradle JDK.
3. From PowerShell in the project folder, run:

   ```powershell
   .\gradlew.bat testDebugUnitTest assembleDebug
   ```

4. Find the installer at `app\build\outputs\apk\debug\app-debug.apk`. Run `adb install -r .\app\build\outputs\apk\debug\app-debug.apk` with an authorized device, or open the APK on the Android device to install it.
5. For a build that opens directly to Telegram login, make an ignored `telegram.properties` file in the project root before building. Use your registered app’s ID and 32-character hash.

   ```properties
   apiId=YOUR_NUMERIC_ID
   apiHash=YOUR_API_HASH
   ```

   CI can supply `TELEGRAM_API_ID` and `TELEGRAM_API_HASH` at build time. These identify the app. Individual Telegram sessions are created and stored on each user’s device.

For release performance checks, capture `FrameTimingMetric` with Android Macrobenchmark on a physical device while scrolling the same library with backups active. Check Photos, folder previews, and drag selection. Keep release shrinking off until a shrunk build has passed sign-in, upload, and restore checks through TDLib’s native library.

## First device test

1. Take two disposable photos and record a video larger than 50 MB. Add an older photo with original EXIF to the folder. Turn on airplane mode before enabling the folder.
2. Open the gallery. The media should appear offline under its capture dates. Check that the older photo is grouped by EXIF and the pending items have thumbnails.
3. Bring the connection back. Once an upload starts, toggle airplane mode again or restart the phone, then reconnect. Watch the queue recover. In the channel, each completed item should have one document message and send order should follow the indexed backlog oldest first.
4. Download the large video document through Telegram. Copy the device original and the downloaded copy to Windows. Compare their SHA-256 values.

   ```powershell
   Get-FileHash -Algorithm SHA256 '.\device-original.mp4', '.\telegram-download.mp4'
   ```

5. Test recovery from a second Android device before using device cleanup. Sign into the same account, select **Find my old backup**, and check dates, albums, and on-demand viewing. Use **Save to this phone** in the remote viewer to export a restored file. On the first device, try **Move phone copy to Trash** only on a disposable backed-up item. The Android confirmation should appear, and the item should still open from Telegram afterward.

## Documents and offline exports

- In **Files**, use **Choose a folder** to preview a shared folder first. Then select individual files or turn on automatic backup. Use **Add files** to pick individual documents directly, including files in Downloads. Android 11 and later restrict selecting the Downloads root as a folder. The app retains read access for future scans. Use **Folders** to turn a selected source off.
- **Files** shows documents by source folder and filename. **Save** copies the original to a destination you choose. A remote export uses a temporary download.
- Use **Backup → Backup tools → Save all backups as ZIP** or **Save one folder as ZIP**. Choose a destination with enough space. The ZIP reads confirmed documents from Telegram one at a time, so it also checks that the originals can still be retrieved. ZIP exports run through WorkManager and keep verified staged files across pauses and device restarts. Use the Backup tab or the top status bar to pause, resume, or cancel. The phone needs temporary space for the selected originals, plus space for the ZIP at its destination. If writing the ZIP is interrupted, the app rebuilds the ZIP from the staged files. Android can defer background work, especially after a force stop or when system quotas are exhausted.

### Test a resumed export

1. Start a ZIP export of a small album with several backed-up originals. Select a writable destination in Android's picker and allow notifications if you want to follow progress from the lock screen.
2. Wait for at least one file to finish staging, then tap **Pause** in the Backup tab. Reopen the app or restart the phone, and tap **Resume**. The previously staged files should be skipped.
3. As a separate test, disconnect the network during a download and reconnect. WorkManager should resume once Android schedules it. A file interrupted mid-download can restart from the beginning of that file.
4. After **ZIP saved** appears, extract the ZIP and check the original files. Cancelling a separate test export discards its staging directory and attempts to remove the unfinished destination.

## Protect a backup channel

For the simplest setup, choose **Backup → Backup tools → Create a second copy**. Pocket Albums creates a second private channel in your Telegram account. For a channel you already have, follow these steps.

1. Create a separate private Telegram channel with a title starting with **Pocket Albums**. Set its description to **Pocket Albums v1 backup archive. Keep this channel private.** Keep auto-delete and linked discussions off. For independent ownership, create it on a second Telegram account and add your primary account as the only other member, with admin permission to post. Open the channel once in Telegram on your primary account.
2. In Pocket Albums, open **Backup → Backup tools → Link an existing second channel → Find channels**, choose the channel, and confirm. The app indexes existing copies before backfilling. Telegram copies the documents server-side while keeping their captions. Check the main and second channel counts under **Check your backup**. A linked mirror must confirm each original before the app offers to trash its device copy.
3. Tap **Check a sample restore** to retrieve a small confirmed original from every currently linked channel and compare its SHA-256 to the original backup record. The result is a sample check. Use ZIP export for an independent copy outside Telegram.
4. If the primary becomes unavailable, the viewer and exports try known copies. Use **Switch to my second channel** to promote the mirror, or **Create a replacement channel** to create a replacement. Rebuild copies accessible cloud originals and queues unchanged originals still available on the device. Catalog entries with no recoverable copy remain visible under the protection status. Keep your old channels until the replacement counts and a restore check agree.

For a smoke test, back up a disposable photo before linking the mirror. Check that the two confirmations appear, run the sample restore check, then promote the mirror without deleting the old channel. Confirm that the same photo still opens. Repeat with a fresh upload after promotion if you want to test the new primary.

## Trips and sharing

A trip is a private album referencing photos and videos in your Pocket Albums library. Adding or removing a trip item leaves its original and regular backup in place. Trip album selection is stored on this phone. A shared group and a finished ZIP can be accessed separately.

1. Open **Trips → New trip**, name the trip, and tap **Add photos and videos**. If a photo is missing, use **Folders** to turn on backup for its folder or **Folder Preview → Select items → Back up selected**. Then add it to your trip.
2. After the chosen originals finish backing up, use **Save trip as ZIP**. Open **Backup** to check progress. When it finishes, **Share saved ZIP** opens Android’s share sheet for people who use any compatible app.
3. For a shared album, tap **Create private trip group**, then **Share items to the group** to post just the chosen trip items. Telegram copies the originals server-side and Pocket Albums removes its private backup captions. Files can still contain embedded metadata, including location.
4. Tap **Share invite** and choose the people to send it to. The link expires in seven days and requires approval in Telegram. When the owner prepares a private trip group, StillRoom requests that Telegram hide earlier messages from new members. People who already had access can keep their copies. Have friends join before publishing items they should receive. After approval they can use Telegram or open **Share → Find shared trips** in StillRoom. Group members only send new items when they explicitly share them.

## Publisher Telegram credentials

Public release builds require your app's Telegram API ID and API hash at build time through the environment variables or the ignored `telegram.properties` file. First-time users can choose the publisher configuration or enter personal credentials. Without publisher credentials, personal setup is the only option. See PRIVATE-TESTING.md before sharing. Each release user signs in to their own Telegram account. Packaged app credentials can be extracted from an APK, so keep your Telegram session, codes, passwords and any bot tokens out of the build.

## Scope

This Android test build uses Telegram account login and an app-private catalog. Google Play distribution requires release signing and store review. Android controls background work timing. StillRoom checks Telegram’s send result, recent history, and caption search after an uncertain upload. If confirmation remains unresolved, the item moves to **Backup → Attention** and later backups can continue. **Check Telegram again** verifies that item without starting a new upload.

New backup captions use a random folder identifier in place of the device folder name or path. A rebuild from Telegram keeps those items grouped under generic folder names. Earlier captions retain the names they were created with. Telegram still receives the original document, filename, and embedded metadata, and members with channel access can see them. The local catalog, thumbnails, and staged originals use Android’s private app storage without additional app-level encryption.

The pinned Android TDLib AAR is a community build of [TDLib](https://github.com/tdlib/td), distributed under the Boost Software License. Gradle checks the AAR against a pinned SHA-256 before building. See [the Android artifact source](https://github.com/AkashPriyadarshii/tdlib-android) for its build and native library provenance. Public release also requires review of [Telegram’s API terms](https://core.telegram.org/api/terms) and the applicable Google Play declarations.

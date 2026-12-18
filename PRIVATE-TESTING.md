# StillRoom private testing

Use the friends variant for a small trusted group. Run `gradlew.bat testDebugUnitTest assembleFriends`. The friends APK is non-debuggable and uses this computer's development signer to preserve existing installs. Protect that key. Do not use it for Play. Keep a separate secure release signing key for public distribution.

## Choose credentials before building

Default private builds contain no application credentials when the environment variables and telegram.properties are absent. Each tester must supply an API ID and hash from their own Telegram developer registration, then sign in to their own account. The account login flow is independent of those API credentials.

To offer Continue with StillRoom as well, register your own application at https://my.telegram.org and populate the ignored project-root telegram.properties file with apiId and apiHash, one property per line. Rebuild. Anyone with the resulting APK can recover the embedded pair. Never distribute the project file, your login codes, passwords, sessions or bot tokens. Never ask testers to send their credentials to you.

The last rate-limit or authorization warning is recorded locally on the account screen without tokens. This cannot monitor another client reusing your app identity. Review notices sent to the developer account and investigate unexpected login failures. Respect Telegram wait times.

## Recovering a library

Before resetting, confirm main and secondary copies and verify an actual restore. Save folder names in the Telegram account screen. Move the resulting plain JSON file somewhere private outside app storage. It contains names and random folder identifiers. Repeat after adding or renaming folders. This file cannot restore photos, private trip membership, credentials or backup settings.

Clearing Android cache leaves private previews intact. After clearing all data or reinstalling, sign in with the same account and select the existing channel. Confirm the correct channel before selecting. Wait for history recovery on an unmetered network, then import folder names. Re-enable desired source folders and reconnect the mirror as needed. Without a names file, old captions carry generic labels. Files never uploaded cannot be recovered from Telegram.

Preview repair uses unchanged device originals or Telegram thumbnails and avoids downloading full originals. Some documents have no Telegram thumbnail. Storage saver reduces quality and keeps offline previews even when the target is exceeded. ZIP estimates include local staging, transfer scratch space and known local ZIP destinations. External providers can still run out of space.

## Distribution review

- Explain the use of Telegram API and private cloud channels prominently. Do not promise unlimited capacity, permanent retention or end-to-end encryption. Retain originals independently.
- Before public distribution, resolve applicability of Telegram client feature and sponsored-message requirements to private backup channels with Telegram. See https://core.telegram.org/api/terms and https://core.telegram.org/api/obtaining_api_id.
- Before Play submission, supply a privacy policy, accurate Data Safety disclosure, photo and video access justification, foreground service declarations, current target SDK checks and a signed bundle. See https://support.google.com/googleplay/android-developer/answer/14115180.
- Test a disposable account and a second device before relying on destructive recovery. Include sign-out, failed logins, imported names, interrupted ZIP recovery, offline viewing, deleted Telegram copies, missing thumbnails, Android 11 and newer Android versions, low RAM and background timeouts. Never exercise destructive tests against the owner's live library.

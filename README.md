# Lumora

**A calm, modern home for your photos.**

Lumora is a native Android gallery built with Kotlin and Jetpack Compose. The first milestone establishes a polished dark interface, on-device media access, a three-column photo grid, search, and album browsing.

## Product principles

- **Local-first:** photos are read from Android MediaStore and stay on the device.
- **Privacy-conscious:** no account, cloud upload, or network permission in the initial app.
- **Visual-first:** image-led browsing, restrained lavender accents, and rounded surfaces.
- **Private distribution:** prepare APKs for the private app store and publish signed releases through GitHub Releases.

## Tech stack

- Kotlin, Android Gradle Plugin, Jetpack Compose, Material 3
- Android API 36 target, API 26 minimum
- Coil for image loading
- Android MediaStore for device photos

## Build

Open the project in Android Studio with JDK 17 and allow Gradle sync. Build the debug APK with:

```bash
gradle :app:assembleDebug
```

## Backup (Insider only)

Settings > Backup copies photos and videos to one or more locations:

- **A program on your own PC**, sealed with a key from pairing. See [server/README.md](server/README.md).
- **Google Drive**, encrypted on the phone, in a "Lumora Backup" folder. A passkey (with a recovery code that must
  be written down) or a passphrase opens it. Passkeys belong to `lumora.noctan.dev`, which must serve the file in
  [passkey/](passkey/) so that Android lets Lumora use them; the site and the release signing key must not change.
  It uses the
  `drive.file` scope, so Lumora sees only its own files. Setup is in the Google Cloud project that already holds
  MemoryBook sign-in (`mynote-d76ff`): turn on the Google Drive API, and set the OAuth app's publishing status to
  "In production" (in "Testing", Google ends the permission after 7 days).

Deleting on the phone never deletes from a backup. **Clean up** lists what a location has and the phone doesn't;
what is removed there waits 30 days in a bin.

## Signing and privacy

Never commit keystores, passwords, or signing properties. Keep the existing signing key outside Git and expose it to release automation through protected repository secrets. Lumora sends photo content only where the owner sends it: sharing, MemoryBook and backup in the Insider build.

## Current scope

The foundation includes Photos and Albums navigation, permission onboarding, photo-name search, and local image browsing. Full-screen viewing, favorites, accurate album grouping, selection, sharing, and editing are subsequent milestones.

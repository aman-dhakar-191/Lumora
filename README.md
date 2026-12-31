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

## PC backup (Insider only)

Settings > PC backup copies photos and videos to a program on your own PC, sealed with a key from pairing.
See [server/README.md](server/README.md).

## Signing and privacy

Never commit keystores, passwords, or signing properties. Keep the existing signing key outside Git and expose it to release automation through protected repository secrets. Lumora sends photo content only where the owner sends it: sharing, MemoryBook and PC backup in the Insider build.

## Current scope

The foundation includes Photos and Albums navigation, permission onboarding, photo-name search, and local image browsing. Full-screen viewing, favorites, accurate album grouping, selection, sharing, and editing are subsequent milestones.

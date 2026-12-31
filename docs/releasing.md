# Releasing Lumora

## Versioning

Run **Actions → Release → Run workflow** and choose a version bump:

- **patch**: fixes and small refinements, e.g. 0.1.0 → 0.1.1
- **minor**: backwards-compatible features, e.g. 0.1.1 → 0.2.0
- **major**: breaking product changes, e.g. 0.9.4 → 1.0.0

You can supply an exact version instead. Releases use Git tags `vX.Y.Z`; pushing a matching tag also starts the release workflow. The first automatic patch release starts at 0.0.1. Choose minor for the first public milestone if 0.1.0 is preferred.

Android `versionCode` is packed as `major * 10000 + minor * 100 + patch`. Each version component must stay below 100. This keeps versionCode increasing for every valid SemVer bump.

## Insider and Stable

Lumora is built two ways from the same code:

| | Insider | Stable |
| --- | --- | --- |
| App id | `com.aman.lumora` | `com.aman.lumora.stable` |
| Contents | everything | the gallery and Private Space, without MemoryBook or AI agents |
| Tags | `vX.Y.Z` | `stable-vX.Y.Z` |
| Workflow | Release | Stable release |

The two install side by side and are signed with the same key. Code only Insider has lives in `app/src/insider`
(with its dependencies declared as `insiderImplementation`); `app/src/stable` holds empty counterparts.
`scripts/check-stable-build.sh` fails a Stable APK that contains any of it, in CI and in the release.

**Stable release** takes an Insider version that is already released, builds that tag, and publishes it under the
same number. Run it only when that version has been chosen for Stable. It is published as a pre-release so it never
becomes the repository's latest release, which is what Insider updates follow.

## PC backup server

The Windows program in `server/` is released on its own: **Actions > Server release**, with a version such as 1.0.0.
It is published as the pre-release `server-vX.Y.Z` with a zip, so app updates and the store don't see it.

## Required GitHub Actions secrets

Configure these under **Settings → Secrets and variables → Actions**:

| Secret | Value |
| --- | --- |
| `KEYSTORE_BASE64` | Base64-encoded existing release keystore |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Existing key alias |
| `KEY_PASSWORD` | Key password |
| `STORE_DISPATCH_TOKEN` | Optional fine-grained token for `private-app-store`, Contents read/write |

The same signing key must be used for every Lumora release. Never commit the keystore or passwords. The workflow fails if the signing keystore secret is missing. If the store dispatch token is absent, the Private App Store index still refreshes on its scheduled interval.

## Publishing

The release workflow runs unit tests, builds a signed universal APK, verifies its APK signature, calculates SHA-256, and publishes the APK plus checksum to GitHub Releases. On successful release it sends the `app-released` repository dispatch to the Private App Store when `STORE_DISPATCH_TOKEN` is configured.

Lumora Insider is registered in `aman-dhakar-191/private-app-store/catalog.json` with package `com.aman.lumora` and minimum SDK 26. The store's index workflow was triggered by that catalog update.

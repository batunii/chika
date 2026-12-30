# Releasing Chika

Pushing a version tag (`v*`) triggers [`.github/workflows/release.yml`](.github/workflows/release.yml),
which builds a **signed release AAB + APK** and publishes them on a GitHub Release. The AAB is what
you upload to the Google Play Console; the APK is for direct/sideload distribution.

## One-time setup

### 1. Create an upload keystore

> ⚠️ Keep this file and its passwords safe and backed up. If you lose the key you use for Play, you
> can't push updates to that listing (unless enrolled in Play App Signing key reset).

```bash
keytool -genkeypair -v \
  -keystore chika-release.jks \
  -alias chika \
  -keyalg RSA -keysize 2048 -validity 10000
```

### 2. Base64-encode the keystore

```bash
# macOS / Linux
base64 -w0 chika-release.jks > keystore.b64
```

```powershell
# Windows PowerShell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("chika-release.jks")) | Set-Content -NoNewline keystore.b64
```

### 3. Add the GitHub repo secrets

Repo → **Settings → Secrets and variables → Actions → New repository secret**:

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | contents of `keystore.b64` |
| `KEYSTORE_PASSWORD` | the keystore password |
| `KEY_ALIAS` | `chika` (the alias above) |
| `KEY_PASSWORD` | the key password |

Do **not** commit the keystore or `keystore.b64` to the repo.

## Cutting a release

```bash
git tag v1.0.0
git push origin v1.0.0
```

The workflow then:
- derives `versionName` from the tag (`v1.0.0` → `1.0.0`) and `versionCode` deterministically from
  it: `(MAJOR*10000 + MINOR*100 + PATCH) * 100 + SLOT`, where SLOT is 99 for a final release and the
  trailing number of a pre-release (`v0.3.0` → `30099`, `v0.3.1-rc2` → `30102`),
- builds and **signs** `app-release.aab` and `app-release.apk`,
- creates a GitHub Release for the tag with auto-generated notes, both files, and the R8
  `mapping-<version>.txt` attached (upload the mapping to Play alongside the AAB for readable
  crash stacks).

`workflow_dispatch` is also enabled, so you can run it manually from the Actions tab.

## Notes

- Local `./gradlew assembleRelease` without the signing env vars still works but produces an
  **unsigned** APK (debug builds are unaffected). Signing only kicks in when `KEYSTORE_FILE` etc.
  are present (i.e. in CI).
- For Google Play, prefer the **AAB** and enroll in **Play App Signing**.
- `isMinifyEnabled` and `isShrinkResources` are **enabled**: release builds go through R8 with the
  keep rules in `app/proguard-rules.pro` (JNI natives, 7-Zip-JBinding, TFLite/LiteRT). Smoke-test a
  release build on a device after touching dependencies or the rules.
- Google Play requires a hosted **privacy policy** URL for every app: use
  `https://github.com/batunii/chika/blob/main/PRIVACY.md`. The Data Safety form is "no data
  collected" — the app has no INTERNET permission.
- Play's 16 KB page-size requirement (targetSdk 35+) is satisfied by 7-Zip-JBinding ≥ 16.02-2.03
  and LiteRT 1.4.x — both ship 16 KB-aligned `.so`s. Keep that in mind on any dependency change:
  check with `unzip -p app.apk 'lib/arm64-v8a/*.so' | readelf -lW - | grep LOAD` (align must be
  0x4000).

## Google Play: first release checklist (0.3.0)

The repo side is ready: tag `v0.3.0` builds a signed AAB (`versionCode` 30099, targetSdk 36,
16 KB-aligned native libs, no INTERNET permission). Store listing files live in
`fastlane/metadata/android/en-US/`:

- `title.txt`, `short_description.txt` (≤ 80 chars), `full_description.txt`
- `changelogs/30099.txt` — "What's new" for 0.3.0 (≤ 500 chars)
- `images/icon.png` — 512×512, square (Play applies the mask)
- `images/featureGraphic.png` — 1024×500
- `images/phoneScreenshots/` — **retake before submitting.** The current two show commercial
  comics (DC's *Absolute Batman*, *Bungo Stray Dogs*); Play rejects listings that use other
  people's copyrighted art. Use the public-domain *Little Nemo* CBZs from the
  [`sample-comics`](https://github.com/batunii/chika/releases/tag/sample-comics) release.

In the Play Console:

1. Create the app with package `com.chakra.comicreader` (permanent) and enroll in Play App Signing,
   uploading the existing `chika` upload key.
2. Upload `app-release.aab` and `mapping-0.3.0.txt` from the GitHub Release to an
   **internal testing** track first; promote to production once it checks out.
3. App content: privacy policy URL (`https://github.com/batunii/chika/blob/main/PRIVACY.md`),
   Data safety = no data collected or shared, no ads, content rating questionnaire (a reader of the
   user's own files), target audience 13+.
4. A new personal developer account has to run a closed test (12 testers for 14 days, last we
   checked; the Console shows the current rule) before it can publish to production.


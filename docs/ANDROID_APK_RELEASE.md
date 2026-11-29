# CineVault — Android Signed APK Build & Release Guide

This guide explains how CineVault builds, signs, verifies, and publishes installable Android `.apk` releases via GitHub Actions so you can install and update the app directly on your Android phone without USB cables.

- **Application ID (fixed across all releases):** `com.aistudio.cinevault.kmpzqx`
- **GitHub Releases Download Page:** https://github.com/Aditya-git4/CineVault/releases
- **Build Toolchain:** Gradle 9.3.1, Android Gradle Plugin 9.1.1, OpenJDK 21 (Temurin), Android SDK 36 (`minSdk 24`, `targetSdk 36`)

---

## 1. How CI and Release Workflows Work

| Workflow | File | Triggers | What It Does |
|---|---|---|---|
| **Android CI** | `.github/workflows/android-ci.yml` | Push to `main`, PRs to `main`, Manual Dispatch | Validates Gradle wrapper, runs JVM unit tests (`:app:testDebugUnitTest`), runs Android Lint (`:app:lintDebug`), compiles debug APK (`:app:assembleDebug`), and runs Backend Node.js unit/security tests. |
| **Android Signed APK Release** | `.github/workflows/android-release.yml` | Git tags `v*` (e.g. `v1.0.0`), Manual Dispatch | Requires signing secrets (fails closed if missing), decodes upload keystore, runs unit tests, builds signed `:app:assembleRelease`, verifies APK signature with `apksigner verify` and metadata with `aapt2 dump badging`, computes SHA-256, and publishes a GitHub Release with the `.apk` and `.apk.sha256`. |

---

## 2. One-Time Release Keystore Creation

> **Important:** Keep `my-upload-key.jks` and its passwords stored safely offline (for example, in a password manager). **Never commit `.jks` or `.keystore` files to Git.** You MUST reuse the same keystore for every future release so Android allows seamless in-place updates without uninstalling the app.

On your computer (or any machine with JDK 17/21 `keytool` installed), run:

```bash
keytool -genkeypair -v \
  -keystore my-upload-key.jks \
  -storetype JKS \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000 \
  -alias upload
```

Notes:
- Keep `-alias upload` exact — `app/build.gradle.kts` expects `keyAlias = "upload"`.
- Record both your **keystore password** (`CINEVAULT_STORE_PASSWORD`) and your **key password** (`CINEVAULT_KEY_PASSWORD`).

### Extract Your Release SHA-1 & SHA-256 Fingerprints (Required for Google Sign-In)

```bash
keytool -list -v -keystore my-upload-key.jks -alias upload
```

Copy the **SHA1** and **SHA256** lines from the output.

### Register the Release SHA-1 Fingerprint in Firebase Console

Because Google Sign-In verifies the app's signing certificate against Firebase:

1. Open [Firebase Console](https://console.firebase.google.com/) and select project **`gen-lang-client-0171794725`**.
2. Go to **Project Settings → Your apps → Android app (`com.aistudio.cinevault.kmpzqx`)**.
3. Click **Add fingerprint**, paste your release **SHA-1** (and optionally **SHA-256**), and click **Save**.
4. Download the updated `google-services.json` from Firebase Console.
5. Base64-encode it (optional, or commit the updated `app/google-services.json` — note `google-services.json` contains public Firebase client config, not admin secrets).

---

## 3. Encode the Keystore & Configure GitHub Secrets

Encode `my-upload-key.jks` into a single-line base64 string:

**Linux / macOS:**
```bash
base64 -w 0 my-upload-key.jks > keystore.b64
# macOS (BSD base64):
base64 -i my-upload-key.jks | tr -d '\n' > keystore.b64
```

**Windows (PowerShell):**
```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("my-upload-key.jks")) | Set-Content -NoNewline keystore.b64
```

Now open your repository on GitHub:
**`https://github.com/Aditya-git4/CineVault/settings/secrets/actions`**

Click **New repository secret** and add:

| Secret Name | Required | Value |
|---|---|---|
| `CINEVAULT_UPLOAD_KEYSTORE_BASE64` | **Yes** | Exact contents of `keystore.b64` (single line, no extra quotes) |
| `CINEVAULT_STORE_PASSWORD` | **Yes** | Keystore password chosen during `keytool -genkeypair` |
| `CINEVAULT_KEY_PASSWORD` | **Yes** | Key password for alias `upload` |
| `CINEVAULT_GOOGLE_SERVICES_JSON_BASE64` | **Yes** (unless `app/google-services.json` is committed) | Base64-encoded updated `google-services.json` downloaded from Firebase Console after adding your release SHA-1 |

Delete the temporary `keystore.b64` file from your computer after saving the secret.

---

## 4. Triggering a Signed Release Build

### Option A — Manual Trigger (Fastest First Release)
1. Go to **Actions → Android Signed APK Release** in GitHub.
2. Click **Run workflow**.
3. Enter a release tag such as `v1.0.0` (or leave blank to auto-generate `v1.0.<run_number>`).
4. Click **Run workflow** and wait ~4–6 minutes for the build, tests, `apksigner verify`, and release upload to finish.

### Option B — Tag Push
```bash
git tag v1.0.0
git push origin v1.0.0
```
Pushing any tag starting with `v` automatically builds, verifies, and publishes the GitHub Release.

---

## 5. Downloading & Sideloading on Android (No USB Needed)

1. On your Android phone, open Chrome (or any browser) and visit:
   **https://github.com/Aditya-git4/CineVault/releases**
2. Under the latest release **Assets**, tap **`CineVault-<tag>-release.apk`** to download it.
3. Open the downloaded `.apk` from your notifications or the **Files** app.
4. If Android prompts *"For your security, your phone isn't allowed to install unknown apps from this source"*:
   - Tap **Settings** → toggle **Allow from this source** → press Back → tap **Install**.
5. Launch **CineVault**:
   - Sign in with Google.
   - Open the **Server** tab.
   - Enter your current CineVault backend URL (e.g., your AWS EC2 HTTPS domain or active Cloudflare Quick Tunnel `https://*.trycloudflare.com`) in **Primary Cloud Playback API URL**.
   - Tap **Test Connection** (verifies `/api/playback/health` and `/health`) and then tap **Save**.

---

## 6. Installing Future Updates Without Losing App Data

- Always sign future releases using the **exact same `my-upload-key.jks` keystore** stored in `CINEVAULT_UPLOAD_KEYSTORE_BASE64`.
- Keep `applicationId = "com.aistudio.cinevault.kmpzqx"` unchanged.
- Before tagging a new release (`v1.0.1`, `v1.1.0`, etc.), increment `versionCode` (e.g., `1` → `2`) and update `versionName` (e.g., `"1.0"` → `"1.0.1"`) in `app/build.gradle.kts`.
- Simply download and tap the new `.apk` on your phone — Android will show **Update** instead of **Install**, preserving your DataStore server settings, Google Sign-In session, and cached data.

---

## 7. Troubleshooting

### "App not installed as package conflicts with an existing package"
- **Cause:** The installed app on your phone was signed with a different certificate (for example, a Debug build from Android Studio / AI Studio vs. your Release upload keystore).
- **Fix:** Uninstall the old debug build once (`Settings → Apps → CineVault → Uninstall`), then install the signed Release APK. All subsequent Release APKs signed with `my-upload-key.jks` will update in place.

### "There was a problem parsing the package"
- **Cause:** Incomplete APK download or Android version below `minSdk 24` (Android 7.0).
- **Fix:** Re-download the APK and verify its SHA-256 matches the attached `.apk.sha256` file.

### Google Sign-In fails on the Release APK (Credential Manager / Developer Error 10)
- **Cause:** Your release upload keystore's **SHA-1** fingerprint has not been registered in Firebase Console for `com.aistudio.cinevault.kmpzqx` (the default `app/google-services.json` only includes the AI Studio debug SHA-1).
- **Fix:** Follow Section 2 above to add your release SHA-1 in Firebase Console, wait 5 minutes, and retry Google Sign-In (or also update `CINEVAULT_GOOGLE_SERVICES_JSON_BASE64`).

### Workflow Fails With "Missing required GitHub secret"
- **Cause:** One or more of `CINEVAULT_UPLOAD_KEYSTORE_BASE64`, `CINEVAULT_STORE_PASSWORD`, or `CINEVAULT_KEY_PASSWORD` is missing or misspelled.
- **Fix:** Add all three secrets under **Repository Settings → Secrets and variables → Actions** and re-run the workflow. The pipeline intentionally fails closed so unsigned APKs are never published.

### Server Settings Connection Test Fails With Timeout / HTTP 502 / 503
- **Cause:** Temporary Cloudflare Quick Tunnel URLs (`*.trycloudflare.com`) change whenever the `cloudflared` container restarts, or the backend Docker container is still starting.
- **Fix:** On your EC2 instance, run `docker compose logs cloudflared | grep trycloudflare.com` to get the current URL, update **Primary Cloud Playback API URL** in the app's **Server** tab, tap **Test Connection**, and tap **Save**.

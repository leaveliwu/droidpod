# Building the fork on this machine

Verified 2026-12-14 on branch `virtual-display-spike`: APK builds clean,
no source changes needed.

## Toolchain (portable, under `~/workspace/tools/`)

| Tool | Version | Location |
|---|---|---|
| Temurin JDK | 21.0.13.1 LTS | `~/workspace/tools/jdk21` |
| Go | 1.27.4 (matches `tsfunnel/go.mod`) | `~/workspace/tools/go` |
| Android cmdline-tools | 11076708 | `~/workspace/tools/android-sdk/cmdline-tools/latest` |
| Android platform | android-36 (`platform-36_r02.zip`) | `~/workspace/tools/android-sdk/platforms/android-36` |
| Android build-tools | 36.0.0 (`build-tools_r36_linux.zip`) | `~/workspace/tools/android-sdk/build-tools/36.0.0` |
| platform-tools | r37.0.4 (adb) | `~/workspace/tools/android-sdk/platform-tools` |

Notes:

- `sdkmanager` could not fetch manifests here (the egress proxy needs
  auth, which sdkmanager does not support), so the platform, build-tools
  and platform-tools zips were downloaded directly from
  `https://dl.google.com/android/repository/` and unzipped into the SDK
  layout by hand. The build-tools zip unpacks to `android-16/`; it was
  renamed to `build-tools/36.0.0/`.
- `/tmp` is too small for the Go build (`no space left on device` while
  compiling tailscale packages). `GOTMPDIR`/`TMPDIR` must point at
  `~/workspace/tools/gotmp`.
- Go module cache and build cache live in `~/workspace/tools/gopath`
  and `~/workspace/tools/gocache`, so rebuilds do not re-download.

## One-command rebuild

```sh
cd ~/workspace/droidpod-fork && ./build-local.sh
```

That cross-compiles `tsfunnel/libtsfunnel.so` (arm64, `CGO_ENABLED=0`,
no NDK) and then runs `android-app/build.sh`. Output:
`android-app/build/droidpod.apk`.

## Signing warning

Without `KEYSTORE_PATH`, `build.sh` signs with a local debug key
(`android-app/debug.keystore`, created on first build; never commit it).
That signature differs from the upstream release installed on the phone,
so installing this APK requires uninstalling the current DroidPod first.
Uninstalling loses the pairing, the Tailscale node identity and all app
data: after installing, the phone must be set up and paired again from
scratch. Decide on a permanent signing key early and keep
`debug.keystore` backed up if it becomes that key; losing it means
another uninstall/reinstall cycle.

## Verified build (2026-12-14)

- Package `me.hyunseob.droidpod`, versionCode 7, versionName 0.7.1
  (same package name as upstream), minSdk 28, targetSdk 36.
- APK size 22,964,584 bytes; `lib/arm64-v8a/libtsfunnel.so` stored
  uncompressed, `classes.dex` present.
- Debug signer: `CN=DroidPod Debug, O=DroidPod, C=US`,
  SHA-256 `c0c0ab62eb3af593e49ba46f97f638bfb988bc009903d028e3f6341404d021f3`.

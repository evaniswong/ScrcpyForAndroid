# Scrcpy for Android

- This application is android port to desktop applicaton [**Scrcpy**](https://github.com/Genymobile/scrcpy).

- This application mirrors display and touch controls from a remote android device to android device.

- Scrcpy for Android uses the ADB interface to connect to the android device to be mirrored, either over the network (WiFi) or over a USB cable.

## Download

- [IzzyOnDroid](https://apt.izzysoft.de/fdroid/index/apk/org.client.scrcpy)
- [GitHub APK: scrcpy-release.apk](https://github.com/zwc456baby/ScrcpyForAndroid/releases)

## Screenshot

![home](home.jpg)

## Instructions to use (WiFi)

- Make sure both devices are on same local network.
- Enable **ADB-connect/ADB-wireless/ADB over network** on the device to be mirrored. 
- Open scrcpy-android app and enter ip address of device to be mirrored.
- Select display parameters and bitrate from drop-down menu(1280x720 and 2Mbps works best).
- Set **Navbar** switch if the device to be mirrored has only hardware navigation buttons.
- Hit **start** button.
- Accept and trust(check always allow from this computer) the ADB connection prompt on target device(Some custom roms don't have this prompt).
- Thats all! You should be seeing the screen of remote android device.
- To wake up the remote device, **double tap anywhere on screen**.
- To put the remote device to sleep, **close proxmity sensor and double tap anywhere on the screen**. 
- To bring back the local android system navbar while mirroring the remote device, **swipe up from the bottom edge of screen**.



## Instructions to use (USB)

- Connect the target device to this phone with a USB cable (USB-C to USB-C, or an OTG adapter).
- Enable **USB debugging** in Developer options on the target device.
- Open the app. When an ADB-capable USB device is detected, the address field is automatically pre-selected to `USB: <device>`.
  - You can also tap the address drop-down and choose the `USB:` entry manually.
- Select display parameters and bitrate from the drop-down menus, same as the WiFi flow.
- Hit **start**.
- Grant the USB permission prompt on this phone, then accept the **Allow USB debugging?** prompt on the target device (check *Always allow from this computer* to skip it next time).


## Connecting to public network devices



>  The public network port of the device needs to be open for access



### Connection Example

- 192.168.1.222

- host.example.com:5555

- [2000:2000:2000:2000::2000]:5555

## Code Reference

- [scrcpy-android](https://gitlab.com/las2mile/scrcpy-android)
- [scrcpy](https://github.com/Genymobile/scrcpy)

## Bundled adb binary

The `libadb.so` files in `app/src/main/jniLibs/` are built from
[lzhiyong/android-sdk-tools](https://github.com/lzhiyong/android-sdk-tools).

That project's sources are vendored in [`platform-tools/`](platform-tools)
(see [VENDOR.md](platform-tools/VENDOR.md)), and
[`.github/workflows/build-adb.yml`](.github/workflows/build-adb.yml) builds the four ABIs
from the vendored copy. The build no longer downloads the upstream repository,
so force-pushes there can't break it.

> Note: [`platform-tools/`](platform-tools) builds platform-tools **36.0.0**
> (API 30, Android 11+), while [`platform-tools-34/`](platform-tools-34)
> builds platform-tools **34.0.0** for **API 24 (Android 7.0+)**, matching the
> existing `jniLibs` binaries. Their workflows are
> [`build-adb.yml`](.github/workflows/build-adb.yml) and
> [`build-adb-34.yml`](.github/workflows/build-adb-34.yml).

## Pitfalls & hard-won lessons (Amlogic S905L3A, Android 12)

This fork was tuned against an Amlogic S905L3A TV box (Android 12, 1280x720, 2 GB RAM)
serving a phone client over Wi-Fi. Everything below cost real debugging time; they are
listed so the next person does not repeat them.

### Streaming / encoder

- **An input-side frame-rate gate halves the frame rate.** A strict `now < next` check on
the capture loop, combined with the compositor producing frames in pairs, made the server
feed only one frame per batch: 15 fps instead of ~35. A 25% tolerance only reached 20 fps.
The gate was removed entirely and pacing was left to the encoder's `KEY_FRAME_RATE`.
Result on 960x544 H.264: 15 -> 34-38 fps; 1280x720 HEVC: 15 -> 33-36 fps.

- **A slow client is backpressure, not a broken server.** If the client stops reading the
socket, `writeVideoPacket()` blocks, the capture loop stalls and the picture freezes while
the virtual keys feel laggy. Fix: `TCP_NODELAY`, request a 64 KB send buffer (Linux clamps
to 131072), and ask for a key frame when a write takes longer than 200 ms. After that, an
8 s slow-read test (17 fps) recovered instantly, with no stall and no dropped frames.

- **`ImageReader` only delivers frames when the screen changes.** A static settings screen
looks exactly like a hang. Always test with continuous motion (e.g. alternate DPAD
UP/DOWN); pressing DOWN until the list ends produces no frames and a false "stuck" verdict.

- **`pkill -f org.server.scrcpy.Server` kills your own adb shell.** The pattern matches the
shell's own command line, so the server never starts and the test sees an empty header and
zero bytes. Kill by PID (`pidof app_process`) or start the server with `setsid`.

- **The old surface input path is limited to ~9-10 MP/s.** On this box that is ~10 fps at
720p, and the bottleneck is the OMX HAL converting RGBA to YUV pixel-by-pixel on a single
core, not the VPU. Feeding the encoder from `ImageReader` with a parallel RGBA -> NV12
conversion and byte-buffer input reaches 720p AVC ~40 fps / HEVC ~45 fps, 960x544 ~60 fps,
1080p ~20 fps. HEVC through a Surface input crashes on this firmware; the byte-buffer path
does not.

- **Do not silently fall back to a software encoder.** If the codec list has no hardware
encoder the old code quietly used software and produced a slideshow. It now fails loudly.

- **`createVirtualDisplay` throws `NoSuchMethodError` on Android 12** when called through the
hidden API. Prefer `SurfaceControl`; only touch the hidden method on SDK < 30.

- **Measuring over the internet measures the link.** `adb forward` across a public network
managed ~190 KB/s (~1.5 Mbps) and pinned the stream at ~11 fps. Performance tests must run
on the same device or the same LAN.

### Client

- **The decoder picker is deliberate and has no fallback.** "Auto" lets the platform choose;
"hardware only" and "software only" call `MediaCodec.createByCodecName()` with the exact
codec and fail the connection if it cannot be created. Silently switching kind hides driver
bugs and was explicitly not wanted.

- **`android.os.Build` must be imported** where `Build.VERSION.SDK_INT` is used; the compiler
reports the confusing `package Build does not exist`.

### Building

- **`libadb.so` is not in git.** Either build it (see below) or extract `lib/*/libadb.so`
from a previous APK into `app/src/main/jniLibs/<abi>/` and build with `-PskipLibadb`.

- **Gradle 9.6 / AGP 9.5.1 need JDK 21**, not 17. The wrapper downloads Gradle itself; point
`JAVA_HOME` at a JDK 21 and run `./gradlew assembleScrcpyRelease -PskipLibadb`.

- **Building on an aarch64 host: the SDK ships x86_64-only `aidl` and `aapt2`.** Running them
directly gives `Syntax error: word unexpected` or `Exec format error`. They were wrapped with
`qemu-x86_64-static` plus a small amd64 sysroot (`libc6`, `libgcc-s1`). Two details matter:
  - the wrapper file **must be named `aapt2`** (AGP only checks that the path ends with it),
    otherwise you get `Custom AAPT2 location does not point to an AAPT2 executable`;
  - `aapt2 version` output must go to **stdout**; under qemu it lands on stderr, so the
    wrapper redirects `2>&1` for that subcommand only.

- **`platform-tools/adb` is also x86_64** in that SDK. On an aarch64 build host, drive devices
from another machine (or wrap it the same way).

- **GitHub Actions builds are unsigned** unless `secrets.SIGNING_KEY` and friends are set;
installing such an APK fails with `INSTALL_PARSE_FAILED_NO_CERTIFICATES`. Sign locally with
`apksigner` instead. And if you sign with a *different* keystore than the installed build,
Android refuses the update (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`) until the old app is
uninstalled.

### Measured results (box as server, phone client, same LAN)

| Stream | Result |
|---|---|
| H.264 960x544 / 2 Mbps | 34.2 fps client, 36-38 fps fed, 0 dropped / 0 skipped |
| HEVC 1280x720 / 2 Mbps | 32.6 fps client, 35-36 fps fed |
| 8 s slow-read then fast again | server never stalled, 165 packets caught up instantly |

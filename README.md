# Antigravity Linux for nubia M153

An unofficial Android launcher prototype. It keeps the Linux runtime in app-private storage, downloads a Debian ARM64 root filesystem on first use, installs XFCE and TigerVNC, downloads Google's official Antigravity IDE Linux ARM64 archive, and displays the desktop in an embedded noVNC viewer. No separate Termux or X11 app is intended.

## Build

The GitHub Actions workflow at `.github/workflows/antigravity-m153.yml` builds the Android ARM64 PRoot executable and noVNC assets, then assembles a debug APK. The APK is uploaded as the `antigravity-m153-debug-apk` workflow artifact.

## First use

1. Install the APK on the nubia M153 (P0110).
2. Tap **Install Debian + XFCE + VNC**. This downloads a 378 MB Debian ARM64 base image and additional desktop packages.
3. Tap **Download Google Antigravity Linux ARM64**. The official IDE archive is downloaded directly from Google's download host.
4. Tap **Start desktop** and sign in inside Antigravity.

Keep the app open during this first prototype. Storage use grows as Linux packages are installed.

## Status and limitations

This is a prototype, not a Google product. Google publishes the Antigravity Linux ARM64 IDE but does not publish an Android port. PRoot, Linux GUI startup, VNC rendering, and Google sign-in all require device validation. The current downloader pins the official IDE archive URL and Debian rootfs release; update them when upstream releases change.

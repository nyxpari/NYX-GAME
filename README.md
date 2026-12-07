# NYX-GAME — VPN engine integration work

## What is included in this source package

- Official WireGuard Android tunnel dependency (`com.wireguard.android:tunnel`).
- `WireGuardEngine`: parses a real wg-quick configuration and starts/stops the official `GoBackend` userspace engine.
- Official XTLS/libXray AAR is built from source during GitHub Actions; the generated AAR is copied to `app/libs/libXray.aar` before Gradle compilation.
- Xray runs in Android process `:xray`, separate from WireGuard's process, because libXray warns that independently built Go runtimes must not be loaded into the same process.
- Xray `VpnService` creates a real Android TUN, passes its FD using `env.xray.tun.fd`, registers socket protection and uses `Builder.addAllowedApplication` for selected installed apps.
- UI includes WireGuard config input, Xray JSON input and installed-app selection.

## Important implementation boundaries

- This package has **not yet been built or tested on a physical Android device**. The first GitHub Actions run must confirm the libXray AAR generation and Gradle integration.
- Xray's configuration must be a valid Xray JSON configuration compatible with the current libXray/Xray-core version and must include a compatible TUN inbound setup. The app adds the runtime TUN FD to `env.xray.tun.fd`.
- The Xray service restricts its VPN route to selected packages. Android may reject packages that disappear between enumeration and connection; those are logged and skipped.
- WireGuard currently uses the official GoBackend and honors the `AllowedIPs` routes in the supplied WireGuard config. The upstream GoBackend integration used here does not expose a package allowlist hook, so selected-app routing is **not claimed for WireGuard** in this build.
- The UI's app list includes launchable apps; users must select the games to route through Xray. It does not silently tunnel every app.
- A successful call to the native API is not proof of a working remote server. Confirm DNS, TCP/UDP game traffic, reconnect and device-specific behavior on a real device.

## Build

Push the project to `main`. GitHub Actions:
1. Checks out the official `XTLS/libXray` source.
2. Builds `libXray.aar` using its recommended `python3 build/main.py android` script.
3. Adds the AAR to `app/libs/`.
4. Builds `app-debug.apk` and uploads it as an artifact.

## Runtime permission

The first connection requires Android's VPN permission prompt. The user must approve it.

## App identity

`com.nyxgame.app`


## Automatic game-server subscriptions

The **Other Games Gaming Servers** tab reads these upstream raw subscription files:

- `https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub3.txt`
- `https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub1.txt`
- `https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub11.txt`

WorkManager checks the sources on a two-hour periodic schedule when network access is available. The app compares downloaded source snapshots and only rebuilds the merged local list when at least one source changes. Android may defer periodic work to protect battery, so two hours is the requested interval, not an exact alarm.

The automatic scanner processes candidates in batches of 30. For each candidate it builds a minimal Xray outbound, starts the Xray VPN service for the selected apps, and verifies a TLS/HTTPS request through the local Xray SOCKS inbound. It stops at the first successful end-to-end test and leaves that server active. If all 30 fail, it proceeds to the next batch. A successful HTTPS probe confirms proxy egress at test time; it does not guarantee low game latency or long-term availability.

Supported URI schemes in the converter: VLESS, VMess, Trojan and Shadowsocks. Advanced transports and unusual subscription variants may require additional conversion support. The upstream project states that its repository refreshes configurations about every 15 minutes; NYX checks for changes every two hours.


## NYX branding assets
- `app/src/main/assets/images/nyx-logo.png` is the supplied NYX logo shown at the bottom center of the in-app screen.
- `app/src/main/res/mipmap-nodpi/ic_launcher.png` is the PNG launcher icon.

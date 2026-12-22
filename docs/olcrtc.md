# OlcRTC transport

OlcRTC tunnels the phone's traffic through a video-conferencing service: the phone and an
exit node (a VPS) join the same conference room and exchange encrypted data over it. On
networks that only let known services through (mobile "whitelists"), the traffic looks like an
ordinary call. The tunnel itself is olcrtc (Go), built from
[ViAl/olcrtc](https://github.com/ViAl/olcrtc) at a pinned commit: a fork of
[openlibrecommunity/olcrtc](https://github.com/openlibrecommunity/olcrtc), whose master was wiped
in December 2026. This repository adds the Android app side and the server tooling.

**What works:**
- SberJazz (`carrier jazz`) with `transport datachannel`: about 2–4 Mbit/s each way, several
  devices per room.
- Yandex Telemost (`carrier telemost`) with `transport enginechannel`: about 0.4–0.8 Mbit/s and
  1.5–3 s per HTTPS request. See [Telemost through the WebView](#telemost-through-the-webview).

**What does not:** Telemost with the pion transports (`vp8channel`, `videochannel`). Its media
server stops forwarding a pion publisher's video 20–55 s after it starts; see
[Known issues](#known-issues). The app no longer accepts them for Telemost: importing such a
link fails with a hint, and a saved Telemost config is moved to `enginechannel` when it loads
(the exit node must run `-transport enginechannel` as well).

- [Using the app](#using-the-app)
- [How the app is built](#how-the-app-is-built)
- [Room rotation, subscription and beacon](#room-rotation-subscription-and-beacon)
- [Exit node (server)](#exit-node-server)
- [Room protocol v2: several devices and flow control](#room-protocol-v2-several-devices-and-flow-control)
- [Telemost through the WebView](#telemost-through-the-webview)
- [olcrtc source and native libraries](#olcrtc-source-and-native-libraries)
- [Testing](#testing)
- [Known issues](#known-issues)

## Using the app

The **OlcRTC** tab lists tunnels. Add one by pasting a link:

```
olcrtc://<carrier>?<transport>[<payload>]@<room>#<key>%<client-id>[$<comment>]
```

- `carrier`/`transport`: `jazz?datachannel` (recommended) or `telemost?enginechannel`. Jazz and
  WB Stream also accept `vp8channel`, `seichannel` and `videochannel`; Telemost takes
  `enginechannel` only.
- `room`: the Jazz room as `id:password`, or the Telemost conference id.
- `key`: the 64-hex-digit shared key of the exit node.
- `client-id`: the olcrtc client ID the exit node expects.
- `payload` (optional, `key=value&...`): `vp8-fps`, `vp8-batch` for the VP8 transports, and
  `sub=<url>|<url>...`, where the app re-reads the server's current rooms (see below).

`olcrtc-rotate share` on the exit node prints a complete link, including `sub=`.

Per tunnel you choose which apps use it: all apps, all except selected ones, or only selected
ones. The app itself is always kept out of its own VPN. All IPv4 is routed through the tunnel
(or, with "route all IPv4" off, only the fake-IP range `198.18.0.0/15`). DNS queries go to
172.19.0.2 inside the TUN and are answered locally with fake IPs (hev-socks5-tunnel mapdns);
the real name is resolved by the exit node. IPv6 is always captured but the exit node cannot
carry it, so IPv6 connections fail fast and apps fall back to IPv4 instead of leaking past the
VPN.

The connection states are honest: **CONNECTED** is shown only after an end-to-end probe through
the tunnel succeeded. If the health probe fails twice in a row, or the network is lost or changes, the app
restarts the olcrtc session (**RECONNECTING**) and keeps the TUN up meanwhile, so no traffic
leaks past the VPN. Starting OlcRTC stops any active WireGuard tunnel (only one VPN can be up).

## How the app is built

Module `olcrtc/` (package `com.wireguard.android.olcrtc`):

| Piece | Role |
|---|---|
| `OlcRtcVpnService` | The VPN. Runs in its own process `:olcrtc`, so the olcrtc Go runtime (`libgojni.so`) never shares a process with WireGuard's `libwg-go.so` (two Go runtimes in one process crash). Starts the olcrtc client (a local SOCKS5 proxy), opens the TUN, runs hev-socks5-tunnel (`libolcrtc_tun2socks`, TUN → SOCKS5), probes, monitors health, follows room rotation. |
| `OlcRtcTransport`, `OlcRtcManager` | Main-process side: talks to the service over a `Messenger` and turns its events into the connection state shown in the UI. |
| `OlcRtcUriParser`, `OlcRtcConfig`, `OlcRtcConfigStore` | Link parsing, validation (carrier/transport matrix), persistence. |
| `OlcRtcSubscription*`, `OlcRtcBeacon`, `OlcRtcRoomSelector` | Room rotation: parse/fetch/cache subscriptions, decrypt beacons, pick the room to join. |
| `Socks5Probe` | End-to-end probe through the SOCKS5 proxy. |
| `src/main/jniLibs/*/libgojni.so`, `src/main/libs/olcrtc-classes.jar` | olcrtc built with gomobile (arm64-v8a and x86_64). Committed; checksums pinned in `build.gradle.kts` (`verifyOlcrtcBinaries`). |

TUN layout (`OlcRtcTunnelSpec`): `172.19.0.1/30`, `fd00:1:2:3::1/64`, MTU 1500, DNS
`172.19.0.2`, fake-IP range `198.18.0.0/15`. It avoids `10.0.2.0/24`, which emulators and some
carriers use.

## Room rotation, subscription and beacon

A Jazz room that stays the same forever is easy to find and block, so the exit node moves to a
new room every 1–2 hours at random (`olcrtc-rotate`). Phones follow it in two ways:

1. **Subscription through the tunnel.** The exit node serves its current rooms in the upstream
   subscription format (`#name`, `#update`, `#refresh`, one `olcrtc://` line per room; newest
   room first) on `127.0.0.1:8899`, reachable only through the tunnel. A connected phone re-reads
   it every `REFRESH` (5 min) and moves to the new room while the old one is still up: a
   replaced room stays alive for `GRACE` (40 min).
2. **Encrypted beacon for phones that were offline.** After every rotation the same text is
   encrypted and uploaded to public places (Yandex Disk, which mobile whitelists usually allow):

   ```
   olcb1:<base64(iv[16] || AES-256-CTR(encKey, iv, subscription) || HMAC-SHA256(macKey, "olcb1" || iv || ct))>
   encKey = HMAC-SHA256(key, "olcrtc beacon enc v1"), macKey = HMAC-SHA256(key, "olcrtc beacon mac v1")
   ```

   Only holders of the tunnel key can read or forge it. When the saved room does not answer,
   the app fetches the beacon directly (outside the tunnel), verifies it and joins the room it
   lists. `yadi.sk` / `disk.yandex.*` public links are resolved through the Yandex Disk public
   API; plain `http://` mirrors also work.

`OlcRtcRoomSelector` never moves back to a room that just failed unless the server has
republished since, and it caches the last good subscription for the next cold start.

## Exit node (server)

### 1. Build the olcrtc binary

The exit node must run the same olcrtc commit as the app (the `ref` of the "Checkout olcrtc
source" step in `.github/workflows/android-release.yml`):

```sh
git clone https://github.com/ViAl/olcrtc && cd olcrtc
git checkout <ref from the workflow>
go build -trimpath -o /usr/local/bin/olcrtc ./cmd/olcrtc
```

A Telemost exit node (`-transport enginechannel`) also needs Chrome or Chromium. olcrtc runs it
headless and adds `--no-sandbox` when it runs as root; `OLCRTC_BROWSER` points it at a specific
binary.

### 2. Configure and install

Create `/etc/olcrtc/olcrtc.env` (mode 600) with `CLIENT_ID`, `KEY` (64 hex digits), `DNS`
(resolver used by the exit node, e.g. `1.1.1.1:53`) and optionally `JAZZ_ROOM` (`id:password`)
to keep an existing room. Then, as root:

```sh
cd olcrtc/server && ./install.sh
```

It installs `olcrtc-rotate`, `olcrtc-watchdog`, `olcrtc-yadisk` into `/usr/local/sbin`, the
systemd units, writes `/etc/olcrtc/rotate.conf` (`GRACE`, `MIN_INTERVAL`, `REFRESH`,
`BEACON_PUSH`, `BEACON_URLS`, ...) and prints the link to import in the app.

| Unit | Role |
|---|---|
| `olcrtc-jazz@a`, `olcrtc-jazz@b` | The two rotation slots: one active room, the other idle or in its grace period. |
| `olcrtc-rotate.timer` | Rotation every 1–2 h at random (rotations closer than `MIN_INTERVAL` are skipped). |
| `olcrtc-sub` | Serves the subscription on `127.0.0.1:8899` (in-tunnel only). |
| `olcrtc-canary` | An olcrtc client on the exit node itself, in the active room (SOCKS5 `127.0.0.1:18808`). |
| `olcrtc-watchdog.timer` | Every 2 min: end-to-end check through the canary, restarts what is broken, retires rooms whose grace period is over. |

`olcrtc-rotate status | rotate [--force] | share | publish | retire S | reap` covers day-to-day
operation.

### 3. Beacon on Yandex Disk (optional, recommended)

1. Create an OAuth app at oauth.yandex.ru with access `cloud_api:disk.app_folder`.
2. `olcrtc-yadisk setup` (asks for the app's ClientID and secret, then shows a device code to
   confirm at oauth.yandex.ru/device). The token refreshes itself.
3. In `/etc/olcrtc/rotate.conf` set `BEACON_PUSH="/usr/local/sbin/olcrtc-yadisk push"`, run
   `olcrtc-rotate publish`.
4. Add the output of `olcrtc-yadisk url` to `BEACON_URLS` and re-share the link. The public link
   stays the same across uploads.

### Updating the exit node

Build the new binary next to the old one, keep the old one for rollback, then switch:

```sh
cp /usr/local/bin/olcrtc /usr/local/bin/olcrtc-prev
cp olcrtc-new /usr/local/bin/olcrtc.tmp && mv /usr/local/bin/olcrtc.tmp /usr/local/bin/olcrtc
systemctl restart 'olcrtc-jazz@*'; sleep 3; systemctl restart olcrtc-canary
```

Update the exit node **before** shipping an APK with a newer protocol (see below).

## Room protocol v2: several devices and flow control

Room protocol v2 (formerly `olcrtc/patches/0002`) changes the wire format. Upstream `028e94d`
runs one smux session over the whole
room: a second device's streams collide with the first one's and every reply reaches everyone,
so only one device can use a room. It also sends as fast as smux writes; the media server then
queues megabytes, a 1 KB request made during a download waits 6–20 s, and uploads crawl
(~33 kB/s).

Each message is now

```
nonce(24) | XChaCha20-Poly1305(token(8) | kind(1) | ack(8) | off(8) | payload, ad)
```

- `token`: random per client session. The server runs one smux session per token and answers
  only that device (Jazz `destination_identities`, UserPacket field 6; the SFU stamps the
  sender's identity into field 5).
- `ad`: `olcrtc/2/up` client→server, `olcrtc/2/down` server→client. Directions can never be
  confused with each other, nor with legacy messages (sealed without AD).
- `off`/`ack`: byte offsets. The receiver echoes the end offset of the last message it got; an
  ack that does not end an in-flight message is stale and ignored, so lost messages or a
  restarted peer cannot wedge the window.
- Each direction keeps a window of unacknowledged bytes. It shrinks when the interval's minimum
  RTT exceeds the path minimum by more than 400 ms, and grows by 1/8 per interval while the
  queue adds < 200 ms **and** the window is below 2 × (delivered bytes per min RTT, averaged
  over ~2 s). The SFU releases data and acks in bursts, so neither a pure delay signal nor a
  short-term rate estimate is reliable alone. The min RTT is re-probed every 10 s.

Measured (bench and Android emulator, real SberJazz): 1 KB requests during a 4-stream download
1–3 s with no failures; download 1.6–3.9 Mbit/s; upload 3–4 Mbit/s; two v2 devices plus a
legacy one in the same room at the same time.

**Compatibility:** a v2 exit node still serves one legacy (pre-v2) device in the room. A v2 app
cannot talk to a legacy exit node, so update exit nodes first.

**Diagnostics** (environment of the olcrtc process):
`OLCRTC_FLOW_LOG=1` logs every client session's window, in-flight bytes and min RTT every 5 s
(server); `OLCRTC_FLOW=off` disables the window, for comparison runs only.

## Telemost through the WebView

Telemost's SFU forwards only a stream that comes from a real libwebrtc, so the pion transports
are cut there. With `enginechannel`, signalling stays in Go, but the media runs in a page that
olcrtc serves on 127.0.0.1. The page holds the RTCPeerConnection, a canvas video track and a
WebRTC Encoded Transform that appends tunnel packets to each encoded frame.
- On the exit node, olcrtc launches headless Chrome.
- In the app, `OlcRtcBrowserHost` shows the page in a system WebView. olcrtc calls it through
  `mobile.SetBrowserHost`.

The WebView is never attached to a window. It runs in the `:olcrtc` process, which has its own
WebView data directory. The VPN always excludes the app, so the WebView's own traffic does not
loop through the tunnel. `res/xml/olcrtc_network_security_config.xml` allows cleartext only to
127.0.0.1 and localhost. The page works on either Encoded Transform API: `RTCRtpScriptTransform`,
or the older `createEncodedStreams()`. WebView 113 (API 34 image) and WebView 124 (API 35 image)
both only offer the latter.

Measured on the API 35 emulator against an exit node on a desktop, in a live Telemost room:
- The tunnel stayed up for over 12 minutes, well past the ~51 s cut that pion gets.
- `generate_204` over HTTPS took 2.3–3.3 s; 1 MB downloads ran at 380–500 kbit/s (first
  build: 3.2–4.9 s and 260–310 kbit/s).
- With the screen off the results were the same.
- On disconnect the page and the `:olcrtc` process went away.

Between two desktops in one room the same build gets 0.5–0.85 Mbit/s and 1.4–1.9 s per request.
What sets these numbers, from olcrtc's own measurements:
- Each tunnel packet rides one frame. Copies on later frames (six, at first) only cost capacity,
  because Telemost forwards the single published layer whole.
- WebRTC's rate control never sees the appended data. The page limits it per frame by the
  pacer delay and keeps a 1 Mbit/s floor under the codec bitrate, so the bandwidth estimate does
  not sink while the tunnel is idle.
- Telemost's SFU forwards about 1–1.5 Mbit/s per stream before its queue grows, and the tunnel's
  round trip is 0.4–0.6 s. Room protocol v2's flow window keeps the tunnel under that queue.
- A new connection no longer waits a round trip for the exit node's ack: the client answers the
  app at once and sends the first bytes behind the connect request.
- On the emulator the WebView renderer kept a full core busy (software video). That may explain
  part of the gap to the desktop; a real phone has not been measured yet.

## olcrtc source and native libraries

Since upstream wiped its master, the CI workflow (`.github/workflows/android-release.yml`)
builds olcrtc from `ViAl/olcrtc` at a pinned commit. That fork contains what used to be
`olcrtc/patches`:
- the smux frame size fix: Jazz silently drops datachannel messages over 12288 bytes, so frames
  are now 12000 bytes;
- room protocol v2;
- the WebView media engine.

The workflow builds the AAR with gomobile, runs the OlcRTC unit tests and builds the APK.
Pull-request builds skip gomobile, unless the repository variable `FORCE_GOMOBILE` is `true`,
and use the committed libraries. So after moving the pin:

1. Run the workflow on the branch (`workflow_dispatch`) and download the `olcrtc-aar` artifact.
2. Copy `jni/arm64-v8a/libgojni.so` and `jni/x86_64/libgojni.so` into
   `olcrtc/src/main/jniLibs/<abi>/` (and `classes.jar` to `src/main/libs/olcrtc-classes.jar`
   if it changed).
3. Update the SHA-256 sums in `olcrtc/build.gradle.kts` and `olcrtc/THIRD_PARTY_NOTICES.md`;
   `./gradlew :olcrtc:verifyOlcrtcBinaries` must pass.

Change olcrtc itself in `ViAl/olcrtc` (pull request there), then move the pin here.

## Testing

- Unit tests: `./gradlew :olcrtc:testDebugUnitTest` (parser, config store, subscription, beacon,
  room selection, rotation, state machine). Go side: `go test ./...` in
  `ViAl/olcrtc` (`internal/muxconn/room_test.go` covers the v2 protocol, including loss and
  receiver restarts).
- End to end: an Android emulator (API 34, x86_64) with the APK installed and the config pushed
  through `adb root`, egress checked from the `shell` user to see per-app routing. Use a
  separate exit-node slot and room for tests: the canary always sits in the production room.
- `docs/olcrtc-crash-verification-checklist.md`: manual checklist for the process-isolation
  and lifecycle fixes on a real device.

## Known issues

- **Telemost with pion transports (`vp8channel`, `videochannel`) is cut**, which is why the app
  takes `enginechannel` only for Telemost (above). Telemost's controller marks the pion publisher's video
  "unspecified" 20–55 s after start and the SFU stops forwarding it to everyone (the SFU still
  receives it). Ruled out: frame content and size, real VP8 with keyframes, REMB/NACK/TWCC
  settings, WebSocket acks/telemetry, audio, the room. Chrome's own video in the same room is
  never cut, so Telemost singles out the pion stack (fingerprint or a check libwebrtc passes).
  Upstream issue: openlibrecommunity/olcrtc#95.
- Upstream olcrtc removed SaluteJazz and later wiped its master; `ViAl/olcrtc` carries on from
  `028e94d`.
- After an exit-node restart, streams that were open on a device hang until the apps using them
  give up; new connections work at once.
- Throughput is bounded by the conference service: expect 2–4 Mbit/s and ~0.6 s minimum
  latency per request.

# Third-Party Notices — OlcRTC Module

This module includes pre-built binary artifacts from the following third-party projects.
The source code for these artifacts is available under their respective licenses.

## Artifacts

### olcrtc-classes.jar (Go gomobile bindings)

- **Upstream:** OlcRTC Go client (fork of https://github.com/openlibrecommunity/olcrtc, whose master was wiped in December 2026)
- **Source:** https://github.com/ViAl/olcrtc
- **Commit SHA:** `9d9f11b164ab96ff5c6772c5fb204844d1f254d6`
- **SHA256:** `325872057d10e47f062c98702b99d742e14796fe5db8f823a3d42c082841410e`
- **Built by:** `gomobile bind -target=android/arm64,android/amd64 -androidapi 21 -ldflags "-s -w -checklinkname=0" ./mobile` (Go 1.27.2, gomobile v0.0.0-20261202152028-1141fba19917, NDK 27.2.12479018)
- **License:** WTFPL v2 (see upstream LICENSE)

### libgojni.so (Go runtime JNI bridge)

- **Built by:** gomobile bind
- **Commit SHA:** `9d9f11b164ab96ff5c6772c5fb204844d1f254d6` (same as olcrtc-classes.jar, same build)
- **SHA256 (arm64-v8a, ELF e_machine 0xB7):** `4497000c02d4238ec79b547e7c0c2cc6ebe0b6a1a7ab0429a9322d73071c54ad`
- **SHA256 (x86_64, ELF e_machine 0x3E):** `421485315691b7b0583d4bc861c64730e5539f6ecb77fd190e1c4d628d333f99`
- **License:** Go's BSD-style license (https://golang.org/LICENSE)

### libhev-socks5-tunnel.so (tun2socks)

- **Upstream:** hev-socks5-tunnel
- **Source:** https://github.com/heiher/hev-socks5-tunnel
- **Version:** v2.15.0
- **Commit SHA:** `00c7eb9ad7972a21fa96c6f41e51e6acb2e7daa0`
- **SHA256 (arm64-v8a):** `c2b14023abe53863a04a82cf836d147ff8eeaf2563ca507a025d3f3e1a991772`
- **SHA256 (x86_64):** `ea11700dc262b0a81e45f874cb7a2416d41d33bb5fb49c8d636208261d1867a0`
- **License:** Apache 2.0

### libolcrtc_tun2socks.so (Custom JNI bridge)

- **Built from:** `olcrtc/src/main/jni/olcrtc_tun2socks_jni.c`
- **Built by:** ndkBuild (part of the regular Gradle build)
- **Not pre-committed** — built from source during each build.

## ABI Policy

Only **arm64-v8a** and **x86_64** are supported.
- armeabi-v7a and x86 are excluded via `build.gradle.kts` `ndk { abiFilters }`.

## Rebuild & Verify

See `scripts/olcrtc-rebuild-verify.sh` for a script that:
1. Rebuilds all Go-based artifacts from source
2. Computes SHA256 checksums
3. Compares against the values above

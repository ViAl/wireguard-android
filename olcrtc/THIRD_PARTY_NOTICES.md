# Third-Party Notices — OlcRTC Module

This module includes pre-built binary artifacts from the following third-party projects.
The source code for these artifacts is available under their respective licenses.

## Artifacts

### olcrtc-classes.jar (Go gomobile bindings)

- **Upstream:** OlcRTC Go client
- **Source:** https://github.com/openlibrecommunity/olcrtc
- **Commit SHA:** `028e94d4ce4e3772f826937c61e5465c4ced5755`
- **SHA256:** `14e60dae88aa68de37275e1f4d432fe972f6ed2c69d89289ccceb3cf55360597`
- **Built by:** CI (`olcrtc-aar` artifact of `.github/workflows/android-release.yml`, Go 1.27.4, gomobile v0.0.0-20261202152028-1141fba19917)
- **License:** WTFPL v2 (see upstream LICENSE)

### libgojni.so (Go runtime JNI bridge)

- **Built by:** gomobile bind
- **Commit SHA:** `028e94d4ce4e3772f826937c61e5465c4ced5755` (same as olcrtc-classes.jar) + `olcrtc/patches/*.patch` (CI run 48271399024)
- **SHA256 (arm64-v8a, ELF e_machine 0xB7):** `91d1149e331167e61e5449df5ba8a533586d7aa20cb96a461d3e588058b0e3d8`
- **SHA256 (x86_64, ELF e_machine 0x3E):** `ef05dbb424bc0557d2f889f4e1c54052e71ff6ec6eb1b3f75acc34baef4895f5`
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

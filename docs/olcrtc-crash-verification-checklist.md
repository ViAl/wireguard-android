# Manual Verification Checklist — Go Lifecycle Crash Fix (PR #58)

## Prerequisites
- Build and install debug APK on physical device (Redmi Note 13 / garnet)
- Have at least one valid OlcRTC URI
- Run: `adb logcat -s "OlcRtcManager:V" "OlcRtcTransport:V" "OlcRtcVpnService:V"`

## Test 1: Normal Connect (Baseline)
1. Ensure no WireGuard tunnel is active
2. Open app → OlcRTC tab
3. Tap Connect on a valid tunnel
4. ✅ Verify: WireGuard tunnels (if any) stop
5. ✅ Verify: no `APP_SCOUT_WARNING` for `Mobile.waitReady` on main thread
6. ✅ Verify: `"Go waitReady begin"` log followed by `"Go waitReady completed"` (both on IO thread)
7. ✅ Verify: `"VpnService prepared, currentInstance=true, session=N"` log
8. ✅ Verify: `"VpnService created, session=N"` log (session IDs match)
9. ✅ Verify: state becomes CONNECTED
10. ✅ Verify: app traffic routes through VPN

## Test 2: Rapid Connect Taps (Duplicate Prevention)
1. Tap Connect once
2. Tap Connect repeatedly 5-10 times during startup (while "Connecting..." is shown)
3. ✅ Verify: Button shows "Connecting..." and is disabled after first tap
4. ✅ Verify: Log shows `"connect ignored: already CONNECTING"` for subsequent taps
5. ✅ Verify: No `"olcRTC already running"` error
6. ✅ Verify: No SIGSEGV crash
7. ✅ Verify: State eventually becomes CONNECTED

## Test 3: Connect → Disconnect Cycle (Cancellation Safety)
1. Tap Connect
2. Immediately tap Disconnect during startup (within 1-2 seconds)
3. ✅ Verify: Go client is stopped (log: `"Go client stopped"`)
4. ✅ Verify: VpnService is stopped (log: `"VpnService stopping"`)
5. ✅ Verify: State becomes DISCONNECTED
6. Tap Connect again
7. ✅ Verify: Fresh connect succeeds (no stale "olcRTC already running")

## Test 4: Connect → Home/Back (Cancellation via Lifecycle)
1. Tap Connect
2. Press Home or Back during startup
3. Wait 5 seconds
4. Reopen app
5. ✅ Verify: State is DISCONNECTED or ERROR (not stuck CONNECTING)
6. Tap Connect again
7. ✅ Verify: Connect succeeds cleanly

## Test 5: Startup Failure → Retry
1. Ensure no VPN permission is granted
2. Tap Connect
3. ✅ Verify: Permission dialog shown
4. Deny permission (or cancel)
5. Tap Connect again
6. ✅ Verify: Permission dialog shown again
7. Grant permission
8. ✅ Verify: Connect succeeds

## Test 6: Repeated Connect/Disconnect (Stress — 10 Cycles)
1. Connect → disconnect → connect → disconnect (10 cycles)
2. ✅ Verify: No ANR
3. ✅ Verify: No SIGSEGV
4. ✅ Verify: No stale "olcRTC already running" errors
5. ✅ Verify: No leaked notifications

## Test 7: WireGuard → OlcRTC Conflict
1. Start a WireGuard tunnel
2. Tap OlcRTC Connect
3. ✅ Verify: WireGuard tunnel stops automatically
4. ✅ Verify: OlcRTC connects successfully
5. Disconnect OlcRTC
6. Start WireGuard again
7. ✅ Verify: WireGuard works normally

## Test 8: Log Verification
Check logcat for these patterns:
- No `APP_SCOUT_SLOW` or `APP_SCOUT_WARNING` for main thread
- `"Go client start begin"` and `"Go client start end: success"` on IO thread
- No duplicate `"Go startWithTransport completed"` without matching stop
- Session IDs in VpnService match between create and transport signal
- `"connect ignored: already CONNECTING"` on duplicate taps

---

# Manual Verification — Tunnel Reliability Fixes

Logcat: `adb logcat -s OlcRtcManager:V OlcRtcTransport:V OlcRtcVpnService:V`

## Test 9: Startup failure is reported as an error
1. Add a tunnel with a wrong key (or a room that does not exist)
2. Tap Connect
3. ✅ Verify: status ends in `● Error: …` with a reason, never `● Connected`
4. ✅ Verify: no VPN key icon remains in the status bar; no reconnect loop in logcat

## Test 10: DNS works through the tunnel
1. Connect a valid tunnel; Settings → Network → Private DNS = **Off**
2. Open https://example.com and any site by name in a browser
3. ✅ Verify: pages load (DNS is answered by hev mapdns, the server resolves the name)

## Test 11: No IPv6 leak
1. On a network with IPv6 (mobile data on most carriers), connect
2. Open https://test-ipv6.com or https://ipleak.net
3. ✅ Verify: no IPv6 address of the phone is shown; IPv4 is the server's address

## Test 12: Network switch
1. Connect on Wi-Fi, then turn Wi-Fi off (switch to mobile data), then back on
2. ✅ Verify: status shows `◌ Reconnecting…` and returns to `● Connected` within ~30s
3. ✅ Verify: traffic works after each switch; nothing goes out with the real IP while reconnecting

## Test 13: Stop from the notification / revoke
1. Connect, then tap **Stop** in the OlcRTC notification
2. ✅ Verify: the app shows `○ Disconnected`
3. Connect again, then start another VPN app
4. ✅ Verify: the app shows `● Error: VPN permission revoked …`

## Test 14: WireGuard while OlcRTC is up
1. Connect OlcRTC, then turn on a WireGuard tunnel
2. ✅ Verify: OlcRTC disconnects first, WireGuard comes up and passes traffic

## Test 15: App process restart
1. Connect OlcRTC, then `adb shell am kill com.wireguard.android` (main process only) or swipe the app away
2. Reopen the app
3. ✅ Verify: the OlcRTC tab still shows `● Connected` and Disconnect works

## Test 16: Per-app routing with an uninstalled package
1. In an OlcRTC config with "only selected apps", include a package that is not installed
2. ✅ Verify: connect works (the package is skipped), no crash of the `:olcrtc` process

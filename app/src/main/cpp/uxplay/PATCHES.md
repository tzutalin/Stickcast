# Vendored UxPlay

- Source: https://github.com/FDH2/UxPlay.git
- Commit: `026f9ba0a59d41002958e32f594c50d4be12c687` (master, 2026-12-20), which is the
  unreleased **1.74-experimental** line. It was picked over the last tag, v1.73.7, because
  v1.73.7 lacks the internal mDNS responder (`lib/mdnsd`) and `lib/fairplay_v2`. v1.73.7's
  only discovery backend needs `<dns_sd.h>` (Bonjour/Avahi), and Android doesn't have it.
- Contents: upstream `lib/` without `lib/dns_sd/`, plus `LICENSE` (GPLv3). `VERSION`
  records the commit.
- Re-vendor with `scripts/fetch_uxplay.sh`. It re-applies every
  `app/src/main/cpp/uxplay-patches/*.patch` (paths relative to this directory) in lexical order.

## Local patches

None. Everything compiles unmodified with the NDK r28 (API 25) toolchain. Android-specific
configuration lives entirely in `app/src/main/cpp/CMakeLists.txt` (compile definitions
`_LINUX TARGET_POSIX NOHOLD PLIST_210 PLIST_230 OPENSSL_API_COMPAT=0x10101000L`, etc.).

When a patch is needed, add `uxplay-patches/NNNN-name.patch` and list it here:

| Patch | File(s) | Change | Reason |
|-------|---------|--------|--------|

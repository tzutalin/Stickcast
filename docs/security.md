# Security notes

The receiver is built for a trusted home network. Please read these limits before using it elsewhere.

- **Unauthenticated by design.** PIN or password pairing is a non-goal. The bridge admits every client (`admit = true`, pairing registration accepted), so any device on the same LAN can connect and mirror or cast to the TV.
- **Takeover.** UxPlay is built with `NOHOLD`: a new sender takes over a live session. Any LAN peer can therefore interrupt a mirror or cast in progress.
- **`Host: localhost` trust.** The vendored UxPlay trusts requests whose `Host` is `localhost` for its internal HLS connections (`raop.c`, unpatched upstream behaviour). A LAN peer can send such a request.
- **Network-exposed parser.** The AirPlay RTSP/HTTP/FairPlay code is C, and its `assert()` checks disappear in release builds (`NDEBUG`). The build adds `-fstack-protector-strong` and `-D_FORTIFY_SOURCE=2` to limit the damage, but this is mitigation, not a guarantee.
- **Cleartext policy.** Cleartext HTTP is allowed only for `localhost` and `127.0.0.1` (the internal HLS proxy). Casting a plain `http://` URL from any other host is blocked, which is expected (see `docs/release.md`).
- **Logging.** Sender names and HLS URLs are logged at DEBUG only, because URLs can carry tokens.

Use the app on a trusted home Wi-Fi only. Do not run it on guest, hotel, office or other shared networks, and keep the TV off public networks.

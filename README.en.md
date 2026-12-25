# Senluo Constellation

[简体中文](README.md) | **English**

> A local-first AI assistant account switcher and multi-device workbench. Core capabilities are retained from the upstream Apache-2.0 project; ads, sponsorships, donations, community groups and upstream update checks are removed, and sync is self-hosted for private access only.

## What it is

Senluo Constellation manages multiple AI assistant sessions in one place: account switching, session keep-alive, grouping, multi-agent chats, notes, proxy pool, browser bridge, local MCP tools, and optional end-to-end encrypted sync.

- Account sessions stay on the device; cookies are not uploaded to third-party servers
- Desktop (Windows / macOS), mobile (Android / iOS) and a browser extension
- Local MCP bridge binds to `127.0.0.1:19732` and requires a bearer token

## Customizations in this fork

This is an independent `custom` branch:

- All sponsor, lottery/welfare, announcement, community-group and special-thanks pages and remote fetches removed
- Upstream GitHub Release / API update checks removed; only an optional private sync-server update lookup remains
- Rebranded as Senluo Constellation / 森罗星群 with a constellation-line icon, new bundle id and package names
- Sync service renamed to `senluo-constellation-sync` and documented for private access only
- Apache-2.0 license and upstream attribution are retained

Upstream: [ldjx7/multi-agent-account-manager](https://github.com/ldjx7/multi-agent-account-manager) (Apache-2.0). Its sponsors, community groups, donation page and website are unrelated to this fork and have been removed.

## Private sync server

The sync server lives in [`sync-server/`](sync-server) as `senluo-constellation-sync`:

- Binds to `127.0.0.1:8787` by default — use an SSH tunnel, Tailscale, or a trusted LAN
- Login authentication is required; sync payloads are client-side end-to-end encrypted
- Do not expose port 8787 directly to the public internet
- Local MCP bridge binds to `127.0.0.1:19732` only

```bash
cd sync-server
BIND_ADDR=127.0.0.1:8787 ALLOW_REGISTER=first_only INVITE_CODE='<your-invite>' docker compose up -d
```

Set `SENLUO_SERVER_URL` to your private sync URL when building the client.

## Build

```bash
npm ci
node scripts/fetch-sing-box.mjs
npm run tauri -- build --config src-tauri/tauri.desktop.conf.json
```

CI builds for Android / Windows / macOS are defined in [`.github/workflows/release-custom.yml`](.github/workflows/release-custom.yml).

## License & attribution

- License: [Apache-2.0](LICENSE)
- Based on [ldjx7/multi-agent-account-manager](https://github.com/ldjx7/multi-agent-account-manager) under Apache-2.0
- Network requests and privacy details: [PRIVACY.md](PRIVACY.md)

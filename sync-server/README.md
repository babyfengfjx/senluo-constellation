# Senluo Constellation Sync Server (`senluo-constellation-sync`)

Self-hosted, zero-knowledge multi-device sync backend for **Senluo Constellation (森罗星群)**. Supports user/device authentication, encrypted snapshots, incremental encrypted event logs, WebSocket realtime push, and encrypted blob storage.

## Private deployment

Run with Docker Compose (recommended) on a host reachable only by you — Tailscale, a trusted LAN, or an SSH tunnel. **Do not expose port 8787 directly to the public internet.**

```bash
cd sync-server
BIND_ADDR=127.0.0.1:8787 ALLOW_REGISTER=first_only INVITE_CODE='<your-invite>' docker compose up -d
```

The server requires login authentication for sync APIs; payloads are end-to-end encrypted by the client.

## Environment variables

| Variable | Default | Description |
| --- | --- | --- |
| `BIND_ADDR` | `0.0.0.0:8787` | Listen address — bind `127.0.0.1:8787` for private access |
| `DATA_DIR` | `./data` | Directory for `sync.db` and `blobs/` |
| `ALLOW_REGISTER` | `first_only` | `first_only`, `true`, or `false` |
| `INVITE_CODE` | *(empty)* | Optional invite code required by `/v1/auth/register` |
| `MAX_SNAPSHOT_BYTES` | `16777216` | Maximum snapshot JSON size |
| `MAX_BLOB_BYTES` | `20971520` | Maximum encrypted blob size |

# Emergency patches

CWBridge can pull a **declarative** JSON patch at runtime so users do not need a new APK for small fixes.

Default URL (overridable in settings / web panel):

```
https://raw.githubusercontent.com/angamer234k/cwbridge-androidfork/main/patches/latest.json
```

## Manifest

```json
{
  "id": "unique-patch-id",
  "minAppVersion": "2.15.0",
  "maxAppVersion": null,
  "message": "Shown in logs / status",
  "settings": { "ai_timeout_sec": "60" },
  "aliases": { "llm": "ai" },
  "blockCommands": [ "broken" ],
  "flags": { "ai_enabled": true },
  "services": []
}
```

| Field | Effect |
|-------|--------|
| `settings` | Written into `UserFileStore` (same keys as the web panel) |
| `aliases` | `invoke\|llm.…` is rewritten to `invoke\|ai.…` before dispatch |
| `blockCommands` | Those invoke commands return `cwbridge\|err\|…\|blocked by emergency patch` |
| `flags` | Runtime feature flags (`ai_enabled`, etc.) |
| `services` | Upsert full Service JSON by `id` |

## Rules

- Requires the in-app switch **Allow telemetry and optional emergency patches?** (Server → Privacy). Off by default.
- Same consent gates optional crash-log telemetry (stored on-device; upload endpoint TBD).

- Not arbitrary code execution — only the keys above.
- Version gate: skipped when app version is outside `min`/`max`.
- Auto-pull on bridge start when `patch_enabled` is true (default).
- Manual: web panel `/api/patch/pull` or in-app if wired.
- Last applied patch is cached offline under `patch_active_json`.

## Publishing an emergency fix

1. Edit `patches/latest.json` (bump `id`).
2. Commit + push to `main`.
3. Users with the patch client pull on next bridge start (or force pull).

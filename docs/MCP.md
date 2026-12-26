# Sky MCP server

Embedded [Model Context Protocol](https://modelcontextprotocol.io) server so an
MCP client (Claude Code, etc.) can drive Sky over LAN/Tailscale.

## Enable

Settings → **MCP SERVER** → toggle on. Default **OFF**; off = no listener.
While running, a persistent notification shows with a Stop action.

- Endpoint: `http://<device-ip>:8931/mcp` (Streamable HTTP, JSON-RPC 2.0)
- Auth: `Authorization: Bearer <pairing token>` on every request. The token is
  generated in Settings (copy button, QR, regenerate). Stored AES-256-GCM
  encrypted under an AndroidKeyStore key.
- Remote access: use Tailscale (or same LAN). **Never port-forward to the
  public internet.**

## Client config

```bash
claude mcp add --transport http sky http://<device-ip>:8931/mcp \
  --header "Authorization: Bearer <TOKEN>"
```

Or `mcp.json`:

```json
{
  "mcpServers": {
    "sky": {
      "type": "http",
      "url": "http://<device-ip>:8931/mcp",
      "headers": { "Authorization": "Bearer <TOKEN>" }
    }
  }
}
```

Settings has a **Copy client config** button that fills in the real endpoint
and token.

## Tools

`list_tabs`, `open_tab`, `close_tab`, `navigate`, `reload`, `back`, `forward`,
`get_page_text`, `get_html`, `screenshot` (PNG, downscaled, size-capped),
`evaluate_js`, `list_profiles`, `switch_profile`, `get_cookies`, `set_cookies`.

Cookie fidelity: `get_cookies` reads the profile's native CookieManager, so it
includes HttpOnly `name=value` pairs page JS cannot see. Android does not
expose attributes — domain/path/secure/HttpOnly/SameSite/expiry come back
`null`, never guessed. `set_cookies` accepts attributes.

## Security gates

- **Token holder = session holder.** Anyone with the token controls scoped
  profiles. Treat it like a password; regenerate if leaked.
- `evaluate_js` and cookie tools are **separate opt-ins**, off by default.
- **Per-profile scope**: unchecked profiles are invisible to MCP.
- Private tabs/profile excluded unless explicitly opted in.
- Device-auth locked profiles stay locked; MCP never bypasses the lock
  (including cookie tools against a locked profile's jar).
- Navigation is http(s) or a search query only — `file:`, `data:`,
  `javascript:`, `intent:` and other explicit schemes are refused.
- `set_cookies` Domain attributes must cover the URL host; cookie tools
  take http(s) URLs and real, in-scope profile ids only.
- Non-loopback `Origin` headers are rejected (DNS-rebinding defence), and
  every method except `initialize`/`ping` needs the issued
  `Mcp-Session-Id`.
- Rate limit (240 req/min/IP), request/response size caps, audit log in
  Settings (latest calls, capped at 200).

## Background behaviour

Tools keep working while Sky is backgrounded (the foreground-service
notification stays up). Tab-host state keeps composing down to the
activity CREATED state, so a tab opened by `open_tab` in the background
still gets its WebView and can be read immediately; `open_tab` waits for
that registration and reports `loaded` plus `browserForeground`.
`list_tabs` reports `browserForeground` and a per-tab `loaded` flag.
Read tools activate and wait for an unloaded tab instead of failing
instantly. While MCP is on, keep-alive holds every tab's WebView
un-paused (faked window visibility, JS timers resumed, partial wake
lock) regardless of the background-play setting, and each tool call
re-wakes its tab before evaluating JS, navigating, or drawing a
screenshot — so async `evaluate_js` runs in the background instead of
waiting for foreground. If the activity has been destroyed entirely,
tools return a clear "Browser UI is not open" error — relaunch Sky
and retry.

Honest Android limits: the foreground service (persistent notification
with a Stop action) keeps the process and WebViews alive while MCP is
on, but it is a `dataSync` service — Android 15+ caps that type at
~6 hours per day, after which the system stops it and the toggle must
be flipped again. Doze/battery optimisation can defer network and
throttle page timers in the background (async JS still runs, slower);
exempting Sky from battery optimisation makes background driving
reliable. If the user force-stops Sky or swipes it away and the
activity is destroyed, tools return "Browser UI is not open" until Sky
is relaunched. Screenshot of a background-created tab uses an
offscreen measure/layout pass, so it renders at display size without
the window.

### Keep run Foreground (opt-in, default off)

Settings > MCP server > **Keep run Foreground**. Off (default): MCP
runs normally, no page render in the notification. On: while MCP runs,
the active tab is rendered offscreen every 2 seconds (software layer,
measure/layout, draw to bitmap, capturePicture fallback) and shown as
the foreground-service notification's big picture with page title/URL
and a Stop action — like an in-app browser preview while Sky is
backgrounded. The `screenshot` tool returns that same fresh render,
which also fixes blank-white screenshots of static pages that finished
loading before the app was backgrounded. Costs battery (periodic
redraw + wake lock); heavy/WebGL/video pages may still render blank;
the dataSync ~6h/day cap, Doze, and force-stop limits above apply.
This is Sky's own mechanism, separate from device Picture-in-Picture /
split-screen.

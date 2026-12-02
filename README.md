# dsh-phone-mcp

Standalone Android Phone Control MCP Server (**Streamable HTTP**) extracted from [ccch1mneyyy/dsh-Go](https://github.com/ccch1mneyyy/dsh-Go) (commit `9dd1671fb78051451efda7fcee6e5eff98bd5e62`).

## License & Attribution

- **License**: **GNU Affero General Public License v3.0 (AGPL-3.0)** — see [`LICENSE`](./LICENSE) and [`THIRD_PARTY_NOTICES.md`](./THIRD_PARTY_NOTICES.md).
- Preserves original `SPDX-License-Identifier: MIT` notices on the individual files authored under MIT in upstream `dsh-Go`.
- Includes `libadb-android` (which depends on `spake2-android`, LGPL-3.0) for optional wireless self-ADB pairing/connection, plus Shizuku API (MIT) and ML Kit Chinese Text Recognition.

## Features

Exposes 15 Android device-control tools over standard **MCP Streamable HTTP (`2025-11-25`)**:

- **Screen & UI Automation (`AccessibilityService`)**: `screen`, `collect`, `tap`, `type` (including Android 13+ `flagInputMethodEditor`), `scroll`, `key`, `tap_xy`, `handoff`.
- **System Actions & Apps**: `apps`, `open`, `intent` (alarm, timer, calendar, dial, sms_draft, share, navigate, settings), `calendar_list`, `notify`, `clipboard`.
- **Background Virtual Display (不打扰模式, Android 14+)**: Runs `open(background=true)` / `screen(background=true)` on a headless virtual display via **Root**, **Shizuku / Sui**, or **Self-ADB** (`app_process`).
- **Android Shell (`android_shell`)**: Executes non-interactive Android `sh` commands via **Shizuku / Sui** or **Self-ADB** with explicit user confirmation.
- **Safety Guardrails (`SafetyGate`)**: Native confirmation overlay (`TYPE_ACCESSIBILITY_OVERLAY`), notification fallback, sensitive word / password / banking app / system settings protection, and `A11yKeeper` (`WRITE_SECURE_SETTINGS`).

## MCP Endpoint & OAuth 2.1

- **URL**: `http://<bind-address>:<port>/mcp` (default `http://127.0.0.1:8765/mcp`)
- **Health**: `GET /health`
- **Auth**:
  - **Bearer / Query Token**: `Authorization: Bearer <token>` header or `?token=<token>`
  - **Standard MCP OAuth 2.1 (for Gemini App Connected Apps)**:
    - `GET /.well-known/oauth-protected-resource` (RFC 9728)
    - `GET /.well-known/oauth-authorization-server` / `/.well-known/openid-configuration` (RFC 8414)
    - `POST /oauth/register` (RFC 7591 Dynamic Client Registration) + CIMD support
    - `GET/POST /oauth/authorize` (PKCE S256 consent page, authenticated with the app's Bearer Token)
    - `POST /oauth/token` (`authorization_code` + `refresh_token`)
- **Protocol**: Streamable HTTP (`POST /mcp` for JSON-RPC `initialize`, `ping`, `tools/list`, `tools/call`; `202 Accepted` for notifications; `DELETE /mcp` to close session; `GET /mcp` returns `405 Method Not Allowed`).

### Usage Examples

1. **On-device Agent (Termux / local app)**:
   Connect directly to `http://127.0.0.1:8765/mcp` with `Authorization: Bearer <token>`.
2. **Desktop Agent over USB**:
   ```bash
   adb forward tcp:8765 tcp:8765
   ```
   Then connect to `http://127.0.0.1:8765/mcp`.
3. **Gemini App (Connected Apps → Custom Apps)**:
   - **Option A: Direct Native HTTPS (Import CA Certificate + Port Mapping)**
     1. Obtain a certificate issued by a trusted public CA (e.g. Let's Encrypt / ZeroSSL) for your mapped domain (Gemini App rejects self-signed certificates).
     2. In the app UI under **1. MCP Streamable HTTP & OAuth 2.1**:
        - Choose **PEM** (`fullchain.pem` + `privkey.pem`, supporting both PKCS#8 and PKCS#1) or **PKCS#12** (`.p12` / `.pfx` + optional password) and import the files into app-private storage (`filesDir/tls/`).
        - Toggle **Enable Native HTTPS (TLS)** ON.
        - Set **Bind Address** to `0.0.0.0`, **Port** (e.g. `8765`), and **Public HTTPS Base URL** to your external mapped URL (e.g. `https://your-domain.example:34417`).
        - Tap **Save & Apply** and start/restart the MCP server.
     3. Forward TCP traffic from your domain/port (`your-domain.example:34417`) directly to the phone's port (`<phone-ip>:8765`) without needing an external TLS-terminating proxy.
     4. In `gemini.google.com` → **Settings → Connected Apps → Add a custom app**, enter `https://your-domain.example:34417/mcp`.
     5. In the OAuth authorization popup, enter your Phone MCP **Bearer Token** and approve access.
   - **Option B: Reverse Proxy / HTTPS Tunnel (Cloudflare Tunnel / Tailscale Funnel / Nginx)**
     1. Keep **Enable Native HTTPS (TLS)** OFF and expose the app's HTTP port via an external HTTPS terminator.
     2. Set **Public HTTPS Base URL** to `https://your-domain.example:34417` and connect `https://your-domain.example:34417/mcp` in Gemini App.

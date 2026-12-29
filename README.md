<picture>
  <source media="(prefers-color-scheme: light)" srcset="docs/images/banner-light.png">
  <img src="docs/images/banner-dark.png" alt="NeoDash. Many servers, one quiet shore. Islands of blocks at night under a bright moon." width="100%">
</picture>

<p align="center">
<a href="#set-sail">Install</a> &nbsp;·&nbsp;
<a href="https://github.com/Framepersecond/Dash/blob/main/docs/neodash.md">Guide</a> &nbsp;·&nbsp;
<a href="https://github.com/Framepersecond/Dash">Dash</a> &nbsp;·&nbsp;
<a href="./RELEASE_NOTES.md">Release notes</a>
</p>

<p align="center">
<img src="https://img.shields.io/badge/version-3.2.0-93b8f2?style=flat-square&labelColor=1a2a2e" alt="version 3.2.0">
<img src="https://img.shields.io/badge/Linux-native-5a86cf?style=flat-square&labelColor=1a2a2e" alt="Linux native">
<img src="https://img.shields.io/badge/Docker-optional-475677?style=flat-square&labelColor=1a2a2e" alt="Docker optional">
<img src="https://img.shields.io/badge/license-AGPL--3.0-475677?style=flat-square&labelColor=1a2a2e" alt="license AGPL-3.0">
</p>

<br>

NeoDash looks after all your Minecraft servers from one place. It installs them, starts and stops them, keeps their backups and opens the panel of each one with a single sign-in. It is a separate program on your own Linux host or in Docker, in 14 languages.

![NeoDash with four Minecraft servers online in one overview.](https://raw.githubusercontent.com/Framepersecond/Dash/main/docs/images/neodash-fleet.png)

<br>

<picture>
  <source media="(prefers-color-scheme: light)" srcset="docs/images/wood-light.svg">
  <img src="docs/images/wood-dark.svg" alt="A small tree on raked sand." width="100%">
</picture>

## Wood: a new server in minutes

Choose the software and the Minecraft version. NeoDash finds the right Java and installs the matching Dash. It knows Paper, Purpur, Spigot, CraftBukkit, Fabric, Quilt, NeoForge and Vanilla.

![Installing a server: software, Minecraft version and Java.](https://raw.githubusercontent.com/Framepersecond/Dash/main/docs/images/neodash-install.png)

<br>

<picture>
  <source media="(prefers-color-scheme: light)" srcset="docs/images/fire-light.svg">
  <img src="docs/images/fire-dark.svg" alt="A stone lantern glowing at dusk." width="100%">
</picture>

## Fire: one community

**New in 3.2**: money, daily rewards, kits, vanish and ignore lists can be the same on every linked server. A player who changes the server keeps what they have. Needs Dash 5.3 and one switch on each module page.

<br>

<picture>
  <source media="(prefers-color-scheme: light)" srcset="docs/images/earth-light.svg">
  <img src="docs/images/earth-dark.svg" alt="Stones stacked with care." width="100%">
</picture>

## Earth: safe ground

Verified backups on your disk, with an optional copy on Google Drive. When a server is stopped, its files, plugins and mods can still be repaired from the browser.

<br>

<picture>
  <source media="(prefers-color-scheme: light)" srcset="docs/images/metal-light.svg">
  <img src="docs/images/metal-dark.svg" alt="A bell hanging in a wooden gate." width="100%">
</picture>

## Metal: clear borders

Roles and rights for each server, two-factor login and passkeys, a signed audit log, and signed connections between NeoDash and every panel.

<br>

<picture>
  <source media="(prefers-color-scheme: light)" srcset="docs/images/water-light.svg">
  <img src="docs/images/water-dark.svg" alt="Rings spreading over still water." width="100%">
</picture>

## Water: everything in view

Status, tick health, memory and versions of all servers on one page. If a plugin causes trouble on one server, NeoDash checks the others that run it too.

<br>

## Set sail

```bash
curl -sSL https://raw.githubusercontent.com/Framepersecond/NeoDash/main/install.sh | bash
```

The installer uses a short-lived one-time setup, writes sensitive files with restrictive permissions and can create a hardened systemd service. The web interface never asks for a root password.

- Java 25 or newer for Minecraft 26.2 management
- Linux recommended
- `screen` for native lifecycle control
- Java Attach/JMX host permission for native JVM metrics
- Docker only for intentionally containerized deployments

<details>
<summary>Look after the service</summary>
<br>

```bash
sudo systemctl status neodash
sudo systemctl restart neodash
journalctl -u neodash -f
```

</details>

<details>
<summary>Start it by hand</summary>
<br>

```bash
java \
  -Dneodash.port=8080 \
  -Dneodash.serverDir=/home/user/servers \
  -Dneodash.dataDir=/home/user/NeoDash/data \
  -jar NeoDash-3.2.0.jar
```

</details>

<details>
<summary>Docker</summary>
<br>

```bash
mvn clean package
docker compose up -d
```

The container runs as UID/GID `10001:10001` with a read-only root filesystem and dropped Linux capabilities. Host-mounted data and server directories must already be writable by that identity. Java versions that NeoDash installs for your servers are kept in the data volume. Players can only join through published ports: remove the `#` in front of the port range in `docker-compose.yml` and give your servers ports from that range. Native Linux remains the preferred deployment when direct `screen`, JMX, startup script and host path access is required.

</details>

<details>
<summary>Behind a reverse proxy</summary>
<br>

Use NeoDash behind TLS or a trusted reverse proxy and expose it only to staff networks.

Set Settings -> General -> Base Path when the panel is served below a sub-path, for example `/admin`
for `https://example.org/admin/`. Every link, form target and asset URL is then
emitted with that prefix. Configure the proxy to strip the prefix before
forwarding, for example `proxy_pass http://127.0.0.1:8080/` with the trailing slash in
nginx, or Traefik's `StripPrefix` middleware. When it is left blank, an
`X-Forwarded-Prefix` header sent by the proxy is honoured instead. Forward
`Host` (or `X-Forwarded-Host`) and `X-Forwarded-Proto` so the same-origin checks
see the browser-facing address.

</details>

<details>
<summary>Everything in the panel</summary>
<br>

| Area | Capability |
|---|---|
| Fleet dashboard | Server status, TPS, RAM, runner, bridge version, groups and update visibility. |
| Lifecycle | Start, stop and restart through configured runners with startup logs and safety backups. |
| Provisioning | Paper, Purpur, Spigot, Bukkit, Fabric, Quilt, NeoForge and Vanilla server creation. |
| Bridge install | Installs the matching Dash variant and writes coordinated bridge settings. |
| Signed handoff | HMAC-signed SSO, replay protection, approval-aware users and restart callbacks. |
| Offline recovery | Whole-row files, upload/folder upload, edit, rename, download and guarded delete for stopped servers. |
| Plugins and mods | Native server-scoped artifact and data-folder management plus loader-dashboard handoff. |
| Guardian | Server selection, cases, rollback, incidents, scores and compact paged activity. |
| Backups | Verified local archives, scoped restore, safety backup and optional Google Drive mirror. |
| Operations | Maintenance plans, incident mode, handover, restore drills, drift, alerts and automation. |
| Security | RBAC, custom roles, server scopes, audit trail, bridge secrets and action guardrails. |
| Updates | GitHub-backed release state for NeoDash, Dash, FabricDash and ForgeDash. |

</details>

<details>
<summary>Fleet Intelligence</summary>
<br>

Each managed server owns an isolated Intelligence state. Operators can switch server context without leaking incidents, support cases, grants, snapshots or status data between instances.

| Workspace | Fleet capability |
|---|---|
| Investigate | Shadow Boot Lab, Root Cause Explorer, Performance Regression Radar, Resource Attribution, Guided Safe Mode and Dependency and Impact Map. |
| Change | State Time Machine, Backup Content Explorer, Adaptive Maintenance Window and Action Guardrails. |
| Players | Player Journey Replay, Support and Appeals Inbox, Cross-Server Player Identity and Player Experience Score. |
| Policy | Just-in-Time Staff Access, Dual-Control Actions and Retention Center. |
| Supply | Supply Chain Center, Config Schema Assistant and Fleet Universal Search. |
| Reliability | World Health Center, Storage Intelligence and Service Level Dashboard. |
| Response | Operator War Room and per-service Public Status Page. |

### What fleet context adds

- Universal Search finds servers, players, support cases, incidents and operational records from one query.
- Cross-Server Player Identity correlates literal player identifiers without SQL wildcard ambiguity.
- Just-in-Time access can grant a narrow right for a bounded period on the selected server.
- Server selectors keep the seven workspaces compact while preserving exact ownership boundaries.
- Public status and war rooms share incident truth without exposing the authenticated admin interface.

</details>

<details>
<summary>Security model</summary>
<br>

- First-run Main-Admin setup uses short-lived, one-time credentials and authenticated cookies.
- Built-in and custom roles are enforced server-side, including server-scoped lifecycle, console, file and settings rights.
- CSRF checks, bounded request bodies, rate limits and audit records protect mutations.
- Bridge SSO uses HMAC-SHA256, timestamp windows, nonce replay protection and approval before bridge users become trusted.
- File and archive operations enforce canonical roots, symlink boundaries, protected lock/pid files and extraction limits.
- Update and installer downloads validate hosts, redirects, size and release digests when available.
- Secrets are fingerprinted in UI, excluded from logs and retained when credential edit fields are left blank.
- Guardrails can require a reason, quiet hours, verified backups, JIT rights or dual approval.

Use NeoDash behind TLS or a trusted reverse proxy and expose it only to staff networks.

</details>

<details>
<summary>Languages</summary>
<br>

The whole interface is available in **English, German (Deutsch), Spanish (Español), French (Français), Italian, Portuguese, Dutch, Polish, Turkish, Russian, Japanese, Korean, Simplified Chinese (简体中文) and Traditional Chinese (繁體中文)**.

- Pick a language from the translate button in the top bar (or the drawer on phones), in *Settings → Language*, or choose **Automatic** to follow the browser. The sign-in page follows the browser or the last choice too.
- Every user keeps their own choice; it is saved with the account and a `dash_lang` cookie.
- Translations ship as one dictionary per language (`web/i18n/<code>.json`), served as an immutable, content-hashed asset, so a page only loads the language it needs.
- German, Spanish, French and both Chinese variants are translated by hand end to end; the other languages are hand-translated for all labels and buttons, with long explanatory sentences machine-translated with MADLAD-400 (Apache-2.0) and checked for placeholders. Anything still untranslated falls back to English.

</details>

<details>
<summary>How NeoDash grew</summary>
<br>

- **2.0:** unified the Dash-family motion system, compact Guardian, in-place offline uploads, native plugin/mod pages, GitHub visibility and stronger bridge lifecycle flows.
- **2.1:** completed notifications, backup destinations and beta gating; protected OAuth credentials; verified installers and made every return path honor the configured HTTPS panel address.
- **2.2:** added persistent Fleet Operations for maintenance, incidents, handover, restore drills, compatibility, capacity, permission simulation and executable recipes.
- **2.3:** adds 25 fleet-aware Intelligence features, universal search, identity correlation, JIT rights, dual control, transactional recovery, public status and deeper action validation.
- **2.4:** adds Minecraft 26.2 and complete 1.21.x provisioning, Paper Fill v3 downloads, Java 25 runtime selection, modern NeoForge resolution and a focused Intelligence-only advanced workspace.

</details>

## One family

| Project | For | In the picture |
| :--- | :--- | :--- |
| **[Dash](https://github.com/Framepersecond/Dash)** | Paper, Purpur, Spigot, CraftBukkit | the garden |
| **[FabricDash](https://github.com/Framepersecond/FabricDash)** | Fabric | the same garden in spring |
| **[ForgeDash](https://github.com/Framepersecond/ForgeDash)** | NeoForge | the same garden in autumn |
| **[NeoDash](https://github.com/Framepersecond/NeoDash)** | all your servers from one place | the shore they share |

## Thank you

Dash is partnered with **EmeraldHost**, a Minecraft server host. The code **Frxme10** gives you **10% off** your server.
If Dash saves you time, you can [buy me a coffee](https://buymeacoffee.com/frxme). Thank you!

<p align="center"><sub>NeoDash 3.2.0 · GNU Affero General Public License v3.0 · <a href="https://github.com/Framepersecond/NeoDash/issues">Report an issue</a></sub></p>

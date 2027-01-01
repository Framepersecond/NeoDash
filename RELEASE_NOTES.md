# NeoDash Release Notes

## 3.3.0 - 2027-01-01

Back up your NeoDash folder before updating.

### Experimental: Pumpkin

- NeoDash can install [Pumpkin](https://github.com/Pumpkin-MC/Pumpkin), the Minecraft server written in Rust, together with PatchBukkit and Dash 5.5.0. The first installation builds it on your computer and takes several minutes.
- Only Minecraft 26.3. Not possible on Windows and in the Docker image.
- If a new plugin keeps a Pumpkin server from starting, it is set aside and the server starts again.
- This is an experiment. Make backups, and do not use it for a server you cannot lose.

### Fixed

- **Server panels behind HTTPS:** when you open NeoDash through HTTPS, the panel of a server on the same computer opens under the address of NeoDash. Before, the browser could not connect.
- The registration link for the first owner uses the real address.
- A running server without the Dash panel is no longer shown as offline.
- The number of players counted players who were offline.
- Sign-in: password managers such as Bitwarden fill in the 6-digit code. Recovery codes have their own field.
- Phone: the page can be scrolled while a text field is open.

## 3.2.0 - 2026-12-29

Back up your NeoDash folder before updating.

### New

- **Shared data for Dash modules:** servers with Dash, ForgeDash or FabricDash 5.3.0 can share money, daily rewards, kits, vanish and private messages. Switch it on in the module on each server. NeoDash keeps the data in `shared-modules.db`; include this file in your backups.
- If NeoDash is not running for a while, the servers keep working and send their changes later.

## 3.1.1 - 2026-12-28

Back up your NeoDash folder before updating.

### Fixed

- **Restarts from the server panel:** when Dash, ForgeDash or FabricDash 5.2.4 asks for a restart, NeoDash starts the server again as soon as it has stopped. Start each server once from NeoDash after this update, so that it knows about it.
- A restart waits longer for big worlds to be saved. If the server ignores the stop, NeoDash repeats it and then asks the process to end. Stopping a server by hand cancels a restart that is still waiting.
- A server is no longer mixed up with another one whose folder name starts the same way, for example `survival` and `survival2`.
- The source code on GitHub was missing seven files and did not compile. They are included now.

### Security

Please update if other people have access to your NeoDash. All of these needed a signed-in account.

- Only the Main-Admin can change a server's address, panel port, bridge port and public URL. NeoDash sends the bridge secret and signed logins there.
- Only the Main-Admin can add a folder that already belongs to a server.
- Only the Main-Admin can change the Google Drive connection for backups, or use a custom Java path.
- Folders that contain NeoDash's own data cannot be renamed, deleted or overwritten by a restored backup.
- API tokens end when their user is deleted.
- The addresses in sign-on links to server panels are signed.

## 3.1.0 - 2026-12-26

NeoDash 3.1 installs servers up to Minecraft 26.4.1 and picks the right Java by itself.

- Installer: Paper, Purpur, Fabric, Quilt, NeoForge, Vanilla, Spigot and CraftBukkit up to 26.4.1. Each type was installed and started for real before this release.
- Java: NeoDash now chooses the version Minecraft needs and installs it. Servers up to 1.20.4 used to get the wrong one.
- The install page marks Minecraft versions that only have beta builds and preselects the newest stable one. It also says when a version is too old for the web panel (Minecraft 1.21 or newer).
- Docker: the image contains the programs the installer needs, and servers start as the restricted user. Tested in a copy of the image environment, not yet with Docker itself.
- Choose the visible pages (Light, Normal, Full) again at any time under Settings, Features.
- Linux installer `install.sh` rewritten, with a checksum test for the download.
- Interface texts translated in all 14 languages.
- Security: updated libraries with known vulnerabilities, stricter single sign-on, login limiter.
- Quilt on Minecraft 26.4.x is installed without the web panel until Quilt can load the needed Fabric API.

## 3.0.0 - 2026-10-25

- Fleet warnings: a problem plugin on one server triggers a check of all other servers that run it (page Fleet warnings, MCP tool `fleet_warnings`).
- Fixed: opening a server interface while the server is still starting shows a "starting" page instead of an error.

- Two-step verification for every user: authenticator app (TOTP, locally generated QR code), ten one-time recovery codes and passkeys (WebAuthn). A policy can require it for everybody or for selected roles, with a grace period. Page: Security.
- Sessions page: see where you are signed in, sign out one or all other sessions; the main admin can end the sessions of any user. New devices raise an alert (in the panel, in the audit log and in the new "Security" webhook event).
- Panel IP allow-list (IPv4/IPv6, trusted proxies, "would I be locked out?" preview). Emergency bypass: `allowlist off` in the NeoDash console, `java -jar NeoDash.jar allowlist off`, or `NEODASH_ALLOWLIST_OFF=1` at start.
- Audit log is now a hash chain with signed checkpoints; export as JSON Lines with public key and verify it in the panel or offline.
- Secret rotation page: per-server bridge secret with connection test and automatic rollback, Discord webhook re-test, API token age.
- Removed the beta opt-in: Intelligence, Maintenance and Guardian are regular features and switched on again on installs that had the opt-in off.
- The internal Dash AI no longer exists; AI assistants connect through the MCP server (AI access page).

## 3.0.0 - 2026-10-16

NeoDash 3.0 is the Material 3 Expressive release with complete language support, system control and a hardened installer.

- Rebuilt the whole interface on Material 3 Expressive: new shell with rail and drawer, phone layout, shared components, dark and light themes.
- Added full multi-language support: 14 languages with a language switcher in the top bar, per-user preference, an Automatic mode that follows the browser, and a language-aware sign-in page.
- Translations ship as content-hashed dictionaries (`web/i18n/*.json`); the test suite verifies that every language keeps all placeholders intact.
- Stylesheets and scripts use content-hashed paths so updates are never shown with stale cached assets.
- Removed the unused 4.3 stylesheet, Tailwind and Chart.js remnants and replaced placeholder error pages with Material 3 pages.
- Added system control: upload a new NeoDash jar, restart or stop NeoDash. Only the main administrator can grant it.
- Hardened the server installer (Quilt, Fabric API, NeoForge launch script, exact Dash bridge jar selection) and added the fleet history graph.

## 2.5.1 - 2026-09-17

NeoDash 2.5.1 brings the installer up to Minecraft 26.3.

- Added 26.3 to the supported install versions and made it the default in the Install Server form.
- Loader versions are now read from `maven-metadata.xml` instead of the repository's HTML index, which does not list NeoForge's 26.3 builds at all; 26.3 servers could not be provisioned before.
- Paper and NeoForge installs now fall back to the newest experimental build when a Minecraft version has no stable one yet, and say so in the install log. 26.3 has only ALPHA Paper builds and only beta NeoForge builds today.
- The Dash/FabricDash/ForgeDash bridge artifact keyword is derived from the Minecraft version, so future releases need no code change.
- Fixed same-origin form actions such as Restart and Stop being rejected as cross-site requests over plain HTTP.
- Added a Base Path setting so the panel can be served below a sub-path of a reverse proxy.
- Fixed the Docker build still referencing the 2.4 JAR.

## 2.5 - 2026-08-31

NeoDash 2.5 introduces fleet-aware Dash AI and completes the compact workspace refresh across every managed server.

### Fleet-aware Dash AI

- Made Test Key and Save securely non-blocking, with visible progress and strict client/provider timeouts so a slow Google request cannot hold the dashboard page open indefinitely.
- Added optional backend-only Gemini Interactions support with encrypted or environment-provided keys, owner and per-operator consent, sanitized visible context selections, 30-day local conversations, SSE responses, cancellation, retries, and isolated user history.
- Added explicit server-aware tool contracts. The agent can read only servers assigned to the operator and every native mutation is reauthorized against the selected server at approval time.
- Added expiring hashed proposals, reasons, typed high-risk confirmation, restore points, replay prevention, guarded bridge calls, server-thread scheduling, and prompt-free administrative action audits.
- Kept AI disabled by default and retained local diagnostics in Maintenance; `/doctor` now redirects to `/ai`.

### Fleet interface

- Added a direct Tickets entry backed by the existing server-scoped Staff workflow.
- Rebuilt Notifications as Overview, Destinations, Events, and Delivery Health without disconnecting Discord or Google Drive actions.
- Added live/pause Graphs, 1h/6h/24h/7d browser history, tooltips, empty states, fleet metric strips, and JSON/CSV export.
- Condensed Guardian into Investigate, Cases, Protection, Recovery, and Retention while preserving cross-server search, bridge health, CoreProtect import, recovery previews, and paged activity.
- Expanded English and Spanish across fleet navigation, Dash AI, Intelligence, Guardian, Tickets, Notifications, Graphs, Maintenance, forms, states, and errors; language choices remain user-scoped.

## 2.3 - 2026-07-13

NeoDash 2.3 is the Fleet Intelligence release. It adds 25 server-isolated operator workflows plus deliberate fleet-wide search, identity and temporary-access coordination.

### Fleet Intelligence

- Added Shadow Boot Lab, Root Cause Explorer, Performance Regression Radar, Resource Attribution, Guided Safe Mode and Dependency and Impact Map.
- Added State Time Machine, Backup Content Explorer, Adaptive Maintenance Window and Action Guardrails.
- Added Player Journey Replay, Support and Appeals Inbox, Cross-Server Player Identity and Player Experience Score.
- Added Just-in-Time Staff Access, Dual-Control Actions and Retention Center.
- Added Supply Chain Center, Config Schema Assistant and Fleet Universal Search.
- Added World Health Center, Storage Intelligence and Service Level Dashboard.
- Added Operator War Room and per-service Public Status Page.

### Fleet isolation and recovery

- Gave every managed server its own Intelligence manager and durable state.
- Added explicit fleet aggregation for universal search, identity and JIT grants without cross-server record leakage.
- Made restore staged, integrity verified, safety-snapshotted and rollback capable.
- Made Shadow Boot copies independent from live server files.

### Security and interface completion

- Added reason, quiet-hour, backup and approval guardrails to every Intelligence mutation.
- Tightened config, support, retention, JIT, war-room, status and performance input validation.
- Reworked route swaps to avoid blank and competing entry frames while preserving reduced-motion.
- Replaced the browser-side Tailwind compiler with a minified, immutable local stylesheet for faster and more deterministic first paint.
- Retained SSL-aware return links, in-place offline uploads, whole-row files, paged Guardian and full-width tools.
- Verified all actions, selections, server scopes, persistence paths and guardrail challenge contracts.

### Release metadata

- Updated Maven, Docker, downloader, Modrinth and maintenance identities to `2.3`.
- Added publication-ready GitHub and Modrinth descriptions covering the full 2.x evolution.

## 2.2 - 2026-07-12

NeoDash 2.2 introduces Fleet Operations: durable, server-scoped workflows that connect preparation, response, recovery and evidence without hiding behind placeholder controls.

### Fleet Operations

- Added Maintenance Planner, Change Preview, verified-backup preflight and Maintenance Calendar per managed server.
- Added Incident Mode, Shift Handover, Smart Alert Bundles and generated Post-Incident Reports.
- Added Restore Drill with full-stream CRC verification, Configuration Drift, Capacity Forecasting and loader-aware Compatibility Center.
- Added NeoDash-backed Player 360, Contextual Quick Actions and Mobile Operations Mode.

### Automation and security

- Added persistent automation recipes for verified backups, safe restart, save-all and maintenance notices.
- Enabled active recipes to restore automatically when NeoDash restarts.
- Added Permission Simulator and downloadable security evidence JSON without host-path or secret disclosure.
- Added coordinated secret rotation with Main-Admin enforcement, current-fingerprint confirmation, live Bearer handshake to Dash/FabricDash/ForgeDash, offline atomic config writes and rollback on failure.
- Expanded the command palette to include contextual actions.
- Added end-to-end operations and interface regression tests across all four variants. Deployment Rings remain intentionally excluded.

## 2.1 - 2026-07-12

NeoDash 2.1 completes the 2.x fleet refresh by making every visible beta delivery and backup option correspond to a working backend.

### Delivery and backups

- Rebuilt Notifications around the configured Discord webhook subscriptions, real test delivery and persistent smart alerts.
- Reduced cloud backup choices to verified local archives and the implemented Google Drive OAuth flow.
- Added server-side rejection for unsupported backup targets.
- Stopped rendering stored OAuth client secrets and now keeps an existing secret when the replacement field is blank.
- Replaced the inactive alert-preset form with live local, Discord and smart-alert status.
- Completed individual read, dismiss, mark-all and clear-read notification states with per-server isolation.
- Verified full, configuration and per-world backup scopes, safe rollback with an automatic pre-restore backup, and clear Google Drive connection errors.
- Verified Modrinth, Spigot and trusted-URL installer branches, all release channels, update scanning and digest-checked update application.

### Product introduction and operations

- Added an accessible, once-per-version 2.1 introduction.
- Preserved in-place file rescue uploads, scroll restoration, whole-row file interaction, shorter Guardian paging and full-width Guardian tools.
- Kept SSL-aware bridge return links, signed SSO, approval workflow and startup-log restart routing.
- Made signed plugin-dashboard handoff prefer the configured NeoDash HTTPS panel URL and retain it after plugin-dashboard reloads.
- Enforced the Beta switch on both page navigation and direct mutation requests without allowing hidden writes.

### Security and release metadata

- Retained the full security baseline for CSRF, RBAC, bounded bodies and uploads, canonical paths, SSRF, webhooks, updater digests and protected credentials.
- Updated Maven, Docker, downloader and publication metadata to `2.1`.

## 2.0 - 2026-07-06

NeoDash 2.0 is the major fleet-operations release that brings the newest Dash family work together: smoother motion, stronger bridge flows, GitHub update visibility, native plugin/mod access, improved file rescue and a cleaner Guardian interface.

### Motion and interface polish

- Rebuilt the shared animation layer across NeoDash, Dash, FabricDash and ForgeDash.
- Removed the bumpy page-switch feel so navigation responds directly to user input.
- Improved content swaps, page reveals, card entrances, row motion, hover lift, press feedback, status flips and value flashes.
- Preserved reduced-motion support.
- Tuned the motion layer for browser-friendly transform/opacity behavior.

### Guardian

- Shortened the Guardian activity section with bounded table height and sticky headers.
- Added paging for Timeline, Blocks and Containers.
- Spread Guardian tools across a full-width responsive grid instead of stacking every function on the right side.
- Kept server selection, bridge status, bridge doctor, cross-search, cases, notes, rollback, incidents, scores, timeline replay, container restore, regions, rules, retention, purge and import tools available.

### Files and server-scoped work

- Offline file rescue uploads now refresh in place and preserve scroll position instead of jumping the operator back to the top.
- File and folder rows can be opened from the whole bubble instead of only the name.
- Added a native Plugins/Mods page for server-scoped jar upload, jar/data browsing, editing, download and guarded delete.
- Server Tools now links into the Plugins/Mods page when the user has file access.
- Protected lock and pid files remain guarded from destructive operations.

### GitHub update integration

- Added clearer GitHub-backed update visibility for NeoDash and the loader-specific Dash variants.
- Surfaced Dash, FabricDash and ForgeDash version state in the fleet context.
- Kept update flows aligned with the bridge split: NeoDash handles fleet visibility, plugin dashboards handle loader-local maintenance.

### Bridge and lifecycle

- Signed SSO handoff remains the primary path from NeoDash into Dash, FabricDash and ForgeDash.
- Bridge-created users continue through the approval workflow before trust is granted.
- Restart callbacks route plugin-dashboard restarts through NeoDash's configured start path.
- Startup-log routing keeps operators in a live boot view while servers come back online.

### Operations Hub

- Continued the NeoDash focus on fleet-level risk, smart alerts, backups, crash/log signals, audit exports, notifications, staff workflow, groups and graph snapshots.
- Loader-specific plugin/mod installation, detailed crash diagnosis, profiler views and player intelligence remain in the local Dash variant where server context is exact.

### Release metadata

- Maven project version updated to `2.0`.

## 1.5.1 - Previous Release

NeoDash 1.5.1 introduced startup-log restart routing, offline file rescue, the first premium motion pass, mobile navigation fixes, the Ops Hub, smart alerts, verified backups, Google Drive backup mirror, audit exports, groups, graph snapshots, staff workflow and the maintenance split between NeoDash and the loader dashboards.
# 2.4

- Minecraft 26.2 and every 1.21.x release available in provisioning.
- Paper Fill v3 downloads with stable-channel selection and SHA-256 verification.
- Java 25 and NeoForge 26.2 version resolution.
- Operations removed; Intelligence is the focused advanced workspace.

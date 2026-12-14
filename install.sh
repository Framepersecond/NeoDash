#!/usr/bin/env bash
# ==============================================================================
#  NeoDash installer for Linux (systemd, or screen when systemd is missing)
#
#  Fresh install, update and uninstall in one script:
#     curl -fsSL https://raw.githubusercontent.com/Framepersecond/NeoDash/main/install.sh | sudo bash
#     sudo bash install.sh                 interactive install, or update when NeoDash is already installed
#     sudo bash install.sh --yes           unattended, defaults (or the values of an existing install)
#     sudo bash install.sh --uninstall     remove the service, keep data and servers (--purge also removes data)
#
#  Options: --port N  --server-dir DIR  --data-dir DIR  --user NAME  --version X.Y.Z  --jar FILE
#           --open-firewall  --no-start  --no-animation  --yes  --uninstall  --purge  --help
# ==============================================================================
set -Eeuo pipefail
umask 022

INSTALLER_VERSION="4.0"
REPO="Framepersecond/NeoDash"
LOG_FILE="/var/log/neodash-install.log"
JRE_DIR="/opt/neodash/jre"
HELPER="/usr/local/bin/neodash"
SERVICE_FILE="/etc/systemd/system/neodash.service"

# ------------------------------------------------------------------ arguments
ORIG_ARGS=("$@")
OPT_PORT=""; OPT_SERVER_DIR=""; OPT_DATA_DIR=""; OPT_USER=""; OPT_VERSION=""; OPT_JAR=""
OPT_YES=0; OPT_UNINSTALL=0; OPT_PURGE=0; OPT_FIREWALL=0; OPT_NO_START=0; OPT_NO_ANIM=0

usage() {
    sed -n '2,14p' "${BASH_SOURCE[0]:-/dev/null}" 2>/dev/null | sed 's/^# \{0,1\}//' || true
    exit 0
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --port) OPT_PORT="${2:-}"; shift 2 ;;
        --server-dir) OPT_SERVER_DIR="${2:-}"; shift 2 ;;
        --data-dir) OPT_DATA_DIR="${2:-}"; shift 2 ;;
        --user) OPT_USER="${2:-}"; shift 2 ;;
        --version) OPT_VERSION="${2:-}"; shift 2 ;;
        --jar) OPT_JAR="${2:-}"; shift 2 ;;
        -y|--yes|--unattended) OPT_YES=1; shift ;;
        --uninstall) OPT_UNINSTALL=1; shift ;;
        --purge) OPT_PURGE=1; shift ;;
        --open-firewall) OPT_FIREWALL=1; shift ;;
        --no-start) OPT_NO_START=1; shift ;;
        --no-animation) OPT_NO_ANIM=1; shift ;;
        -h|--help) usage ;;
        *) echo "Unknown option: $1 (see --help)" >&2; exit 64 ;;
    esac
done

# ------------------------------------------------------------------ terminal & animation
IS_TTY=0
[[ -t 1 ]] && IS_TTY=1
if [[ $IS_TTY -eq 1 && -z "${NO_COLOR:-}" ]]; then
    R=$'\033[0m'; B=$'\033[1m'; D=$'\033[2m'
    RED=$'\033[38;5;203m'; GRN=$'\033[38;5;114m'; YEL=$'\033[38;5;221m'; BLU=$'\033[38;5;111m'
    MAG=$'\033[38;5;177m'; CYN=$'\033[38;5;80m'; GRY=$'\033[38;5;245m'
    HIDE=$'\033[?25l'; SHOW=$'\033[?25h'; CLR=$'\r\033[2K'
else
    R=""; B=""; D=""; RED=""; GRN=""; YEL=""; BLU=""; MAG=""; CYN=""; GRY=""; HIDE=""; SHOW=""; CLR=$'\r'
fi
ANIM=1
[[ $IS_TTY -eq 0 || $OPT_NO_ANIM -eq 1 || -n "${NEODASH_NO_ANIM:-}" ]] && ANIM=0

TTY_IN=""
if [[ -r /dev/tty ]] && { : < /dev/tty; } 2>/dev/null; then TTY_IN="/dev/tty"; fi
[[ -z "$TTY_IN" ]] && OPT_YES=1     # no keyboard (CI, cloud-init): use defaults

restore_cursor() { printf '%s' "$SHOW"; }
trap restore_cursor EXIT
trap 'restore_cursor; echo; echo "${RED}Aborted.${R}"; exit 130' INT TERM

pause() { [[ $ANIM -eq 1 ]] && sleep "$1" || true; }

typewrite() {   # typewrite "text" [delay]
    local text="$1" delay="${2:-0.012}" i
    if [[ $ANIM -eq 0 ]]; then printf '%s' "$text"; return; fi
    for ((i = 0; i < ${#text}; i++)); do printf '%s' "${text:i:1}"; sleep "$delay"; done
}

banner() {
    local lines=(
        "    _   __           ____             __  "
        "   / | / /__  ____  / __ \\____ ______/ /_ "
        "  /  |/ / _ \\/ __ \\/ / / / __ \`/ ___/ __ \\"
        " / /|  /  __/ /_/ / /_/ / /_/ (__  ) / / /"
        "/_/ |_/\\___/\\____/_____/\\__,_/____/_/ /_/ "
    )
    local colors=($'\033[38;5;111m' $'\033[38;5;117m' $'\033[38;5;123m' $'\033[38;5;159m' $'\033[38;5;177m')
    [[ -z "$R" ]] && colors=("" "" "" "" "")
    echo
    local i
    for i in "${!lines[@]}"; do
        printf '  %s%s%s%s\n' "$B" "${colors[$i]}" "${lines[$i]}" "$R"
        pause 0.06
    done
    printf '  %s' "$GRY"; typewrite "Minecraft server panel  ·  installer $INSTALLER_VERSION" 0.008; printf '%s\n\n' "$R"
}

STEP=0; STEPS=8
step() {
    STEP=$((STEP + 1))
    local filled=$((STEP * 24 / STEPS)) done_bar="" todo_bar="" i
    for ((i = 0; i < filled; i++)); do done_bar+="━"; done
    for ((i = filled; i < 24; i++)); do todo_bar+="─"; done
    echo
    printf '  %s%s%s%s%s %s[%d/%d]%s %s%s%s\n' "$MAG" "$done_bar" "$GRY" "$todo_bar" "$R" "$GRY" "$STEP" "$STEPS" "$R" "$B" "$1" "$R"
}

ok()   { printf '%s  %s✔%s %s\n' "$CLR" "$GRN" "$R" "$*"; }
info() { printf '  %s•%s %s\n' "$BLU" "$R" "$*"; }
warn() { printf '%s  %s!%s %s\n' "$CLR" "$YEL" "$R" "$*"; }
die()  {
    printf '%s  %s✘ %s%s\n' "$CLR" "$RED" "$*" "$R" >&2
    [[ -f "$LOG_FILE" ]] && printf '  %sDetails: %s%s\n' "$GRY" "$LOG_FILE" "$R" >&2
    exit 1
}

# run "label" command...   -> spinner while running, output goes to the log; tail of the log on failure
run() {
    local label="$1"; shift
    echo "### $(date '+%F %T') $label: $*" >> "$LOG_FILE"
    if [[ $ANIM -eq 0 ]]; then
        printf '  … %s\n' "$label"
        if "$@" >> "$LOG_FILE" 2>&1; then ok "$label"; return 0; fi
    else
        "$@" >> "$LOG_FILE" 2>&1 &
        local pid=$! frames='⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏' i=0 start=$SECONDS
        printf '%s' "$HIDE"
        while kill -0 "$pid" 2>/dev/null; do
            printf '%s  %s%s%s %s %s(%ds)%s' "$CLR" "$CYN" "${frames:i++%10:1}" "$R" "$label" "$GRY" $((SECONDS - start)) "$R"
            sleep 0.08
        done
        printf '%s' "$SHOW"
        if wait "$pid"; then ok "$label"; return 0; fi
    fi
    printf '%s  %s✘%s %s\n' "$CLR" "$RED" "$R" "$label"
    tail -n 15 "$LOG_FILE" | sed "s/^/    ${GRY}│${R} /"
    return 1
}

ask() {     # ask "question" "default" -> REPLY
    local q="$1" def="${2:-}"
    if [[ $OPT_YES -eq 1 ]]; then REPLY="$def"; return; fi
    printf '  %s?%s %s %s[%s]%s ' "$MAG" "$R" "$q" "$GRY" "$def" "$R"
    IFS= read -r REPLY < "$TTY_IN" || REPLY=""
    REPLY="${REPLY:-$def}"
}

confirm() { # confirm "question" default(y/n)
    local def="${2:-y}"
    if [[ $OPT_YES -eq 1 ]]; then [[ "$def" == y ]]; return; fi
    local hint="Y/n"; [[ "$def" == n ]] && hint="y/N"
    printf '  %s?%s %s %s[%s]%s ' "$MAG" "$R" "$1" "$GRY" "$hint" "$R"
    local a; IFS= read -r a < "$TTY_IN" || a=""
    a="${a:-$def}"
    [[ "$a" =~ ^[YyJj] ]]
}

# ------------------------------------------------------------------ root
if [[ $EUID -ne 0 ]]; then
    if [[ -f "${BASH_SOURCE[0]:-}" ]] && command -v sudo >/dev/null 2>&1; then
        echo "NeoDash installer needs root rights, asking sudo..."
        exec sudo -E bash "${BASH_SOURCE[0]}" ${ORIG_ARGS[@]+"${ORIG_ARGS[@]}"}
    fi
    echo "Please run as root:  curl -fsSL https://raw.githubusercontent.com/$REPO/main/install.sh | sudo bash" >&2
    exit 1
fi
mkdir -p "$(dirname "$LOG_FILE")"; : >> "$LOG_FILE"; chmod 600 "$LOG_FILE"
[[ "$(uname -s)" == "Linux" ]] || die "NeoDash needs Linux."

# ------------------------------------------------------------------ helpers
HAS_SYSTEMD=0
[[ -d /run/systemd/system ]] && command -v systemctl >/dev/null 2>&1 && HAS_SYSTEMD=1

home_of() {
    local h
    h="$(getent passwd "$1" 2>/dev/null | cut -d: -f6)" || true
    [[ -z "$h" ]] && h="$(awk -F: -v u="$1" '$1 == u { print $6; exit }' /etc/passwd)"
    echo "$h"
}

java_major() {  # java_major /path/to/java -> 21 (or 0)
    local v
    v="$("$1" -version 2>&1 | grep -oE 'version "[0-9]+' | grep -oE '[0-9]+$' | head -1)" || true
    echo "${v:-0}"
}

find_java() {   # best java >= 21: our own JRE, PATH, /usr/lib/jvm
    local c best="" best_v=0 v
    for c in "$JRE_DIR/bin/java" "$(command -v java 2>/dev/null || true)" /usr/lib/jvm/*/bin/java /usr/lib64/jvm/*/bin/java; do
        [[ -n "$c" && -x "$c" ]] || continue
        c="$(readlink -f "$c")"
        v="$(java_major "$c")"
        if (( v >= 21 && v > best_v )); then best="$c"; best_v=$v; fi
    done
    [[ -n "$best" ]] && echo "$best"
}

env_value() {   # env_value FILE KEY  (no sourcing: the file belongs to the panel user)
    local line
    line="$(grep -E "^$2=" "$1" 2>/dev/null | tail -1)" || true
    line="${line#*=}"
    line="${line//\\/}"
    line="${line#\'}"; line="${line%\'}"
    [[ "$line" =~ ^[A-Za-z0-9_./:@+-]*$ ]] && echo "$line"
    return 0
}

port_in_use() {
    if command -v ss >/dev/null 2>&1; then
        ss -Hltn "sport = :$1" 2>/dev/null | grep -q .
    else
        (echo > "/dev/tcp/127.0.0.1/$1") >/dev/null 2>&1
    fi
}

# ------------------------------------------------------------------ uninstall
if [[ $OPT_UNINSTALL -eq 1 ]]; then
    banner
    U="${OPT_USER:-$(systemctl show -p User --value neodash 2>/dev/null || true)}"
    [[ -z "$U" ]] && U="${SUDO_USER:-neodash}"
    H="$(home_of "$U")"; ND="$H/NeoDash"
    echo "  This removes the NeoDash service and the 'neodash' command."
    echo "  Minecraft servers keep running and their folders are kept."
    if [[ $OPT_YES -eq 0 ]]; then confirm "Uninstall NeoDash?" n || exit 0; fi
    if [[ $HAS_SYSTEMD -eq 1 && -f "$SERVICE_FILE" ]]; then
        run "Stopping service" systemctl disable --now neodash || true
        rm -f "$SERVICE_FILE"; systemctl daemon-reload || true
    fi
    if [[ -x "$ND/stop.sh" ]]; then run "Stopping panel" sudo -u "$U" "$ND/stop.sh" || true; fi
    if command -v crontab >/dev/null 2>&1; then
        (crontab -l -u "$U" 2>/dev/null | grep -v "NeoDash/start.sh" || true) | crontab -u "$U" - 2>/dev/null || true
    fi
    rm -f "$HELPER"
    ok "Service and command removed"
    if [[ $OPT_PURGE -eq 1 && -d "$ND" ]]; then
        printf '  %sType "delete" to remove %s (panel data, users, backups):%s ' "$RED" "$ND" "$R"
        a=""; [[ -n "$TTY_IN" ]] && IFS= read -r a < "$TTY_IN"
        if [[ "$a" == "delete" ]]; then rm -rf -- "$ND"; ok "Removed $ND"; else info "Kept $ND"; fi
    else
        info "Panel data kept in $ND"
    fi
    exit 0
fi

# ================================================================== install / update
banner
printf '  %sLog: %s%s\n' "$GRY" "$LOG_FILE" "$R"

# ------------------------------------------------------------------ 1. system
step "Checking the system"
. /etc/os-release 2>/dev/null || true
ARCH_RAW="$(uname -m)"
case "$ARCH_RAW" in
    x86_64|amd64) ARCH="x64" ;;
    aarch64|arm64) ARCH="aarch64" ;;
    armv7l|armv7*) ARCH="arm" ;;
    *) die "Unsupported CPU architecture: $ARCH_RAW" ;;
esac
ok "${PRETTY_NAME:-Linux} on $ARCH_RAW"

if   command -v apt-get >/dev/null 2>&1; then PM=apt
elif command -v dnf     >/dev/null 2>&1; then PM=dnf
elif command -v yum     >/dev/null 2>&1; then PM=yum
elif command -v pacman  >/dev/null 2>&1; then PM=pacman
elif command -v zypper  >/dev/null 2>&1; then PM=zypper
elif command -v apk     >/dev/null 2>&1; then PM=apk
else die "No supported package manager (apt, dnf, yum, pacman, zypper, apk)."; fi
ok "Package manager: $PM"
[[ $HAS_SYSTEMD -eq 1 ]] && ok "systemd available" || warn "No systemd: NeoDash will run in a screen session with auto-restart"

MEM_MB=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 0)
(( MEM_MB > 0 && MEM_MB < 2048 )) && warn "Only ${MEM_MB} MB RAM: Minecraft servers need at least 2 GB each"
(( MEM_MB >= 2048 )) && ok "${MEM_MB} MB RAM"

# ------------------------------------------------------------------ 2. packages
step "Installing required packages"
pkg_install() {     # pkg_install pkg...  (quiet, non-interactive)
    case "$PM" in
        apt) DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends "$@" ;;
        dnf) dnf install -y -q "$@" ;;
        yum) yum install -y -q "$@" ;;
        pacman) pacman -S --noconfirm --needed "$@" ;;
        zypper) zypper --non-interactive install --no-recommends "$@" ;;
        apk) apk add --no-cache "$@" ;;
    esac
}
pkg_refresh() {
    case "$PM" in
        apt) DEBIAN_FRONTEND=noninteractive apt-get update -q ;;
        dnf|yum) "$PM" makecache -q || true ;;
        pacman) pacman -Sy --noconfirm ;;
        zypper) zypper --non-interactive refresh ;;
        apk) apk update ;;
    esac
}
run "Refreshing package lists" pkg_refresh || die "Package lists could not be refreshed (network or mirror problem)."

case "$PM" in
    apt)    BASE=(ca-certificates curl screen unzip tar gzip git procps iproute2 coreutils) ;;
    dnf|yum) BASE=(ca-certificates curl screen unzip tar gzip git procps-ng iproute coreutils)
             if ! "$PM" list -q screen >/dev/null 2>&1 && [[ "${ID:-}" != fedora ]]; then
                 run "Enabling EPEL (screen lives there on RHEL)" pkg_install epel-release || true
             fi ;;
    pacman) BASE=(ca-certificates curl screen unzip tar gzip git procps-ng iproute2 coreutils) ;;
    zypper) BASE=(ca-certificates curl screen unzip tar gzip git procps iproute2 coreutils) ;;
    apk)    BASE=(ca-certificates curl screen unzip tar gzip git procps iproute2 coreutils bash shadow) ;;
esac
[[ $HAS_SYSTEMD -eq 0 ]] && case "$PM" in
    apt) BASE+=(cron) ;; dnf|yum) BASE+=(cronie) ;; pacman) BASE+=(cronie) ;; zypper) BASE+=(cron) ;; apk) BASE+=(dcron) ;;
esac
run "Installing ${BASE[*]}" pkg_install "${BASE[@]}" || die "Could not install the base packages."
for tool in curl screen unzip tar git sha256sum; do
    command -v "$tool" >/dev/null 2>&1 || die "'$tool' is still missing after the package install."
done

# ------------------------------------------------------------------ 3. java
step "Java runtime"
JAVA_BIN="$(find_java || true)"
[[ -n "${NEODASH_FORCE_TEMURIN:-}" ]] && JAVA_BIN=""     # test hook: exercise the Temurin download path
if [[ -z "$JAVA_BIN" && -z "${NEODASH_FORCE_TEMURIN:-}" ]]; then
    case "$PM" in
        apt) CANDIDATES=(openjdk-25-jre-headless openjdk-21-jre-headless) ;;
        dnf|yum) CANDIDATES=(java-25-openjdk-headless java-21-openjdk-headless) ;;
        pacman) CANDIDATES=(jre25-openjdk-headless jre-openjdk-headless jre21-openjdk-headless) ;;
        zypper) CANDIDATES=(java-25-openjdk-headless java-21-openjdk-headless) ;;
        apk) CANDIDATES=(openjdk25-jre-headless openjdk21-jre-headless) ;;
    esac
    for p in "${CANDIDATES[@]}"; do
        if run "Trying package $p" pkg_install "$p"; then JAVA_BIN="$(find_java || true)"; [[ -n "$JAVA_BIN" ]] && break; fi
    done
fi
if [[ -z "$JAVA_BIN" ]]; then
    info "No Java 21+ package on this distribution: installing Eclipse Temurin 25 JRE"
    ADOPT_OS="linux"; [[ "$PM" == apk ]] && ADOPT_OS="alpine-linux"
    ASSET_JSON="$(curl --proto '=https' --tlsv1.2 -fsSL \
        "https://api.adoptium.net/v3/assets/latest/25/hotspot?architecture=$ARCH&image_type=jre&os=$ADOPT_OS&vendor=eclipse")" \
        || die "Could not reach api.adoptium.net."
    JRE_URL="$(grep -oE '"link": *"[^"]+\.tar\.gz"' <<<"$ASSET_JSON" | head -1 | cut -d'"' -f4)" || true
    JRE_SHA="$(grep -oE '"checksum": *"[a-f0-9]{64}"' <<<"$ASSET_JSON" | head -1 | cut -d'"' -f4)" || true
    [[ "$JRE_URL" == https://github.com/adoptium/* && -n "$JRE_SHA" ]] || die "Unexpected answer from the Adoptium API."
    TMP_JRE="$(mktemp -d)"
    run "Downloading Temurin 25 JRE" curl --proto '=https' --tlsv1.2 -fsSL "$JRE_URL" -o "$TMP_JRE/jre.tar.gz" || die "JRE download failed."
    echo "$JRE_SHA  $TMP_JRE/jre.tar.gz" | sha256sum -c --status || die "JRE checksum mismatch: download refused."
    ok "Checksum verified"
    rm -rf "$JRE_DIR"; mkdir -p "$JRE_DIR"
    run "Unpacking JRE to $JRE_DIR" tar -xzf "$TMP_JRE/jre.tar.gz" -C "$JRE_DIR" --strip-components=1 || die "Could not unpack the JRE."
    rm -rf "$TMP_JRE"
    JAVA_BIN="$JRE_DIR/bin/java"
fi
JAVA_V="$(java_major "$JAVA_BIN")"
(( JAVA_V >= 21 )) || die "Java 21+ is required, found Java $JAVA_V at $JAVA_BIN."
JAVA_HOME_DIR="$(dirname "$(dirname "$JAVA_BIN")")"
ok "Java $JAVA_V  ($JAVA_BIN)"
info "Minecraft 26.x servers need Java 25: NeoDash downloads the right Java per server by itself"

# ------------------------------------------------------------------ 4. user & folders
step "User and folders"
PREV_USER=""
[[ $HAS_SYSTEMD -eq 1 && -f "$SERVICE_FILE" ]] && PREV_USER="$(systemctl show -p User --value neodash 2>/dev/null || true)"
DEFAULT_USER="${OPT_USER:-${PREV_USER:-${SUDO_USER:-neodash}}}"
[[ "$DEFAULT_USER" == root ]] && DEFAULT_USER="neodash"
if [[ -n "$OPT_USER" || -n "$PREV_USER" ]]; then RUN_USER="$DEFAULT_USER"; else
    ask "Linux user that runs NeoDash and the servers" "$DEFAULT_USER"; RUN_USER="$REPLY"
fi
[[ "$RUN_USER" =~ ^[a-z_][a-z0-9_-]{0,31}$ ]] || die "Invalid user name: $RUN_USER"
[[ "$RUN_USER" != root ]] || die "NeoDash must not run as root."
if ! id "$RUN_USER" >/dev/null 2>&1; then
    run "Creating user $RUN_USER" useradd -m -s /bin/bash "$RUN_USER" || die "Could not create user $RUN_USER."
fi
RUN_GROUP="$(id -gn "$RUN_USER")"
RUN_HOME="$(home_of "$RUN_USER")"
[[ -n "$RUN_HOME" && -d "$RUN_HOME" ]] || die "User $RUN_USER has no home folder."
ok "User $RUN_USER  ($RUN_HOME)"

ND_DIR="$RUN_HOME/NeoDash"
ENV_FILE="$ND_DIR/.env"
UPDATE=0
if [[ -f "$ENV_FILE" && -f "$ND_DIR/neodash.jar" ]]; then
    UPDATE=1
    info "Existing installation found: updating it and keeping its settings"
fi

PORT="${OPT_PORT:-$( [[ $UPDATE -eq 1 ]] && env_value "$ENV_FILE" PANEL_PORT || true )}"
SERVER_DIR="${OPT_SERVER_DIR:-$( [[ $UPDATE -eq 1 ]] && env_value "$ENV_FILE" SERVER_PATH || true )}"
DATA_DIR="${OPT_DATA_DIR:-$( [[ $UPDATE -eq 1 ]] && env_value "$ENV_FILE" DATA_PATH || true )}"

if [[ -z "$PORT" ]]; then
    while :; do
        ask "Web panel port" "8080"; PORT="$REPLY"
        if [[ ! "$PORT" =~ ^[0-9]+$ ]] || (( PORT < 1 || PORT > 65535 )); then warn "Port must be 1-65535"; [[ $OPT_YES -eq 1 ]] && die "Invalid port"; continue; fi
        if port_in_use "$PORT"; then warn "Port $PORT is already in use"; [[ $OPT_YES -eq 1 ]] && die "Port $PORT is busy (use --port)"; continue; fi
        break
    done
fi
[[ "$PORT" =~ ^[0-9]+$ ]] && (( PORT >= 1 && PORT <= 65535 )) || die "Invalid port: $PORT"
if [[ -z "$SERVER_DIR" ]]; then ask "Folder for Minecraft servers" "$RUN_HOME/servers"; SERVER_DIR="$REPLY"; fi
if [[ -z "$DATA_DIR" ]]; then ask "Folder for NeoDash data (users, settings, backups)" "$ND_DIR/data"; DATA_DIR="$REPLY"; fi
SERVER_DIR="${SERVER_DIR/#\~/$RUN_HOME}"; DATA_DIR="${DATA_DIR/#\~/$RUN_HOME}"

prepare_dir() {  # prepare_dir PATH label -> prints the real path
    local p="$1"
    [[ "$p" == /* && "$p" =~ ^[A-Za-z0-9_./-]+$ ]] || die "$2 folder must be an absolute path made of letters, digits, '_', '-', '.' and '/': $p"
    [[ ! -L "$p" ]] || die "$2 folder must not be a symbolic link: $p"
    [[ ! -e "$p" || -d "$p" ]] || die "$2 path exists but is not a folder: $p"
    case "$p" in /|/bin*|/boot*|/dev*|/etc*|/lib*|/proc*|/root|/sbin*|/sys*|/usr*) die "$2 folder $p is a system folder." ;; esac
    if [[ ! -d "$p" ]]; then install -d -m 0750 -o "$RUN_USER" -g "$RUN_GROUP" "$p"; fi
    sudo -u "$RUN_USER" test -w "$p" 2>/dev/null || chown "$RUN_USER:$RUN_GROUP" "$p"
    sudo -u "$RUN_USER" test -w "$p" 2>/dev/null || die "$2 folder $p is not writable for $RUN_USER."
    readlink -f "$p"
}
command -v sudo >/dev/null 2>&1 || run "Installing sudo" pkg_install sudo || die "sudo is needed to act as $RUN_USER."
install -d -m 0750 -o "$RUN_USER" -g "$RUN_GROUP" "$ND_DIR"
SERVER_DIR="$(prepare_dir "$SERVER_DIR" Server)" || exit 1
DATA_DIR="$(prepare_dir "$DATA_DIR" Data)" || exit 1
[[ -n "$SERVER_DIR" && -n "$DATA_DIR" ]] || exit 1
if [[ "$DATA_DIR" == "$SERVER_DIR" || "$DATA_DIR" == "$SERVER_DIR"/* || "$SERVER_DIR" == "$DATA_DIR"/* ]]; then
    die "Data and server folders must not be inside each other."
fi
ok "Servers: $SERVER_DIR"
ok "Data:    $DATA_DIR"

# ------------------------------------------------------------------ 5. download
step "Downloading NeoDash"
JAR_PATH="$ND_DIR/neodash.jar"
TMP_JAR="$(mktemp "$ND_DIR/.neodash.jar.XXXXXX")"
cleanup() { rm -f -- "$TMP_JAR"; restore_cursor; }
trap cleanup EXIT
if [[ -n "$OPT_JAR" ]]; then
    [[ -f "$OPT_JAR" ]] || die "--jar file not found: $OPT_JAR"
    cp -- "$OPT_JAR" "$TMP_JAR"
    NEW_VERSION="local ($(basename "$OPT_JAR"))"
    ok "Using local jar $OPT_JAR"
else
    if [[ -n "$OPT_VERSION" ]]; then API="https://api.github.com/repos/$REPO/releases/tags/v${OPT_VERSION#v}"
    else API="https://api.github.com/repos/$REPO/releases/latest"; fi
    RELEASE_JSON="$(curl --proto '=https' --tlsv1.2 -fsSL -H 'Accept: application/vnd.github+json' "$API")" \
        || die "GitHub did not answer ($API). Check the network or use --jar."
    NEW_VERSION="$(grep -m1 -oE '"tag_name": *"[^"]+"' <<<"$RELEASE_JSON" | cut -d'"' -f4)" || true
    NEW_VERSION="${NEW_VERSION#[vV]}"
    # Pick the NeoDash jar of this version (fallback: any NeoDash jar that is not sources/javadoc).
    JAR_URL="$(grep -oE '"browser_download_url": *"[^"]+"' <<<"$RELEASE_JSON" | cut -d'"' -f4 \
        | grep -E "/NeoDash-${NEW_VERSION//./\\.}\.jar$" | head -1)" || true
    [[ -z "$JAR_URL" ]] && JAR_URL="$(grep -oE '"browser_download_url": *"[^"]+\.jar"' <<<"$RELEASE_JSON" | cut -d'"' -f4 \
        | grep -viE 'sources|javadoc|original' | grep -i neodash | head -1)" || true
    [[ "$JAR_URL" == "https://github.com/$REPO/releases/download/"* ]] || die "No NeoDash jar found in release $NEW_VERSION."
    JAR_NAME="${JAR_URL##*/}"
    # GitHub publishes a sha256 digest for every asset; a .sha256 asset is used when present.
    # In each asset object "digest" comes right before "browser_download_url" (only counters and dates in between).
    EXPECTED="$(tr -d '\n' <<<"$RELEASE_JSON" \
        | grep -oE "\"digest\": *\"sha256:[a-f0-9]{64}\"[^{}]*\"browser_download_url\": *\"[^\"]*/${JAR_NAME//./\\.}\"" \
        | grep -oE 'sha256:[a-f0-9]{64}' | head -1 | cut -d: -f2)" || true
    if [[ -z "$EXPECTED" ]]; then
        SUM_URL="$(grep -oE '"browser_download_url": *"[^"]+"' <<<"$RELEASE_JSON" | cut -d'"' -f4 | grep -F "/${JAR_NAME}.sha256" | head -1)" || true
        [[ -n "$SUM_URL" ]] && EXPECTED="$(curl --proto '=https' --tlsv1.2 -fsSL "$SUM_URL" | grep -oiE '[a-f0-9]{64}' | head -1 | tr 'A-F' 'a-f')" || true
    fi
    [[ -n "$EXPECTED" ]] || die "Release $NEW_VERSION publishes no SHA-256 for $JAR_NAME: refusing an unverified download."
    run "Downloading $JAR_NAME ($NEW_VERSION)" curl --proto '=https' --tlsv1.2 -fsSL --retry 3 "$JAR_URL" -o "$TMP_JAR" \
        || die "Download failed."
    echo "$EXPECTED  $TMP_JAR" | sha256sum -c --status || die "Checksum mismatch: the download was refused."
    ok "SHA-256 verified"
fi
unzip -tq "$TMP_JAR" >/dev/null 2>&1 || die "The downloaded file is not a valid jar."
if [[ $UPDATE -eq 1 ]]; then cp -p -- "$JAR_PATH" "$JAR_PATH.previous"; info "Previous jar kept as neodash.jar.previous"; fi
chown "$RUN_USER:$RUN_GROUP" "$TMP_JAR"; chmod 0644 "$TMP_JAR"
mv -f -- "$TMP_JAR" "$JAR_PATH"
ok "NeoDash $NEW_VERSION installed to $JAR_PATH"

# ------------------------------------------------------------------ 6. configuration
step "Writing configuration"
{
    printf '# NeoDash settings, written by install.sh %s on %s\n' "$INSTALLER_VERSION" "$(date '+%F %T')"
    printf 'PANEL_PORT=%s\nSERVER_PATH=%s\nDATA_PATH=%s\nJAR_PATH=%s\nJAVA_BIN=%s\n' \
        "$PORT" "$SERVER_DIR" "$DATA_DIR" "$JAR_PATH" "$JAVA_BIN"
} > "$ENV_FILE"
chown "$RUN_USER:$RUN_GROUP" "$ENV_FILE"; chmod 0600 "$ENV_FILE"
ok "Settings: $ENV_FILE"

RUN_SCRIPT="$ND_DIR/run-neodash.sh"
cat > "$RUN_SCRIPT" <<RUNEOF
#!/usr/bin/env bash
# Starts NeoDash in the foreground (used by systemd and by start.sh). Generated by install.sh.
export NEODASH_DATA_PATH='$DATA_DIR'
export NEODASH_SERVER_PATH='$SERVER_DIR'
export JAVA_HOME='$JAVA_HOME_DIR'
export PATH="\$JAVA_HOME/bin:/usr/local/bin:/usr/bin:/bin"
cd '$DATA_DIR' || exit 1
exec '$JAVA_BIN' -Dfile.encoding=UTF-8 --enable-native-access=ALL-UNNAMED \\
    -Dneodash.port='$PORT' -Dneodash.serverDir='$SERVER_DIR' -Dneodash.dataDir='$DATA_DIR' \\
    -jar '$JAR_PATH'
RUNEOF
chown "$RUN_USER:$RUN_GROUP" "$RUN_SCRIPT"; chmod 0750 "$RUN_SCRIPT"
ok "Launcher: $RUN_SCRIPT"

# ------------------------------------------------------------------ 7. service
step "Setting up the service"
if [[ $HAS_SYSTEMD -eq 1 ]]; then
    cat > "$SERVICE_FILE" <<UNIT
[Unit]
Description=NeoDash Minecraft server panel
Documentation=https://github.com/$REPO
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$RUN_USER
Group=$RUN_GROUP
WorkingDirectory=$DATA_DIR
ExecStart=$RUN_SCRIPT
# NeoDash exits with 1 to restart itself (updates, "Restart" button) and with 0 to stay stopped.
Restart=on-failure
RestartSec=3
# Minecraft servers run in screen sessions started by NeoDash: a panel restart must not kill them.
KillMode=process
TimeoutStopSec=30
LimitNOFILE=65535
SyslogIdentifier=neodash
UMask=0027
NoNewPrivileges=true
# No PrivateTmp: some distributions keep screen sockets in /tmp, and NeoDash must find its server sessions again.
ProtectSystem=full
ProtectKernelTunables=true
ProtectKernelModules=true
ProtectControlGroups=true
RestrictSUIDSGID=true
LockPersonality=true

[Install]
WantedBy=multi-user.target
UNIT
    chmod 0644 "$SERVICE_FILE"
    run "Registering systemd service" systemctl daemon-reload || die "systemctl daemon-reload failed."
    run "Enabling start on boot" systemctl enable neodash || die "Could not enable the service."
    SERVICE_KIND="systemd"
else
    START_SCRIPT="$ND_DIR/start.sh"; STOP_SCRIPT="$ND_DIR/stop.sh"
    cat > "$START_SCRIPT" <<'STARTEOF'
#!/usr/bin/env bash
# Starts NeoDash in a screen session named "neodash" and restarts it when it exits with code 1.
DIR="$(cd "$(dirname "$0")" && pwd)"
if screen -ls 2>/dev/null | grep -qE '[0-9]+\.neodash[[:space:]]'; then echo "NeoDash is already running (screen -r neodash)."; exit 0; fi
screen -dmS neodash bash -c "while :; do '$DIR/run-neodash.sh'; code=\$?; [ \$code -eq 0 ] && break; echo \"NeoDash exited (\$code), restarting in 3 s\"; sleep 3; done"
echo "NeoDash started. Console: screen -r neodash"
STARTEOF
    cat > "$STOP_SCRIPT" <<'STOPEOF'
#!/usr/bin/env bash
screen -S neodash -X quit >/dev/null 2>&1 && echo "NeoDash stopped." || echo "NeoDash was not running."
STOPEOF
    chown "$RUN_USER:$RUN_GROUP" "$START_SCRIPT" "$STOP_SCRIPT"; chmod 0750 "$START_SCRIPT" "$STOP_SCRIPT"
    if command -v crontab >/dev/null 2>&1; then
        (crontab -l -u "$RUN_USER" 2>/dev/null | grep -v "NeoDash/start.sh" || true; echo "@reboot $START_SCRIPT") \
            | crontab -u "$RUN_USER" - && ok "Start on boot via crontab"
        if [[ "$PM" == apk ]]; then rc-update add dcron default >/dev/null 2>&1 || true; rc-service dcron start >/dev/null 2>&1 || true; fi
    else
        warn "No crontab: start NeoDash after a reboot with $START_SCRIPT"
    fi
    SERVICE_KIND="screen"
fi
ok "Service type: $SERVICE_KIND"

# The 'neodash' command: everyday tasks without remembering paths.
cat > "$HELPER" <<HELPEOF
#!/usr/bin/env bash
# NeoDash helper, generated by install.sh $INSTALLER_VERSION
KIND='$SERVICE_KIND'; USER_NAME='$RUN_USER'; DIR='$ND_DIR'; DATA='$DATA_DIR'; PORT='$PORT'; JAVA='$JAVA_BIN'
as_user() { if [ "\$(id -un)" = "\$USER_NAME" ]; then "\$@"; else sudo -u "\$USER_NAME" "\$@"; fi; }
case "\${1:-help}" in
  status)  if [ "\$KIND" = systemd ]; then systemctl status neodash --no-pager; else as_user screen -ls | grep neodash || echo "not running"; fi
           curl -fsS -m 3 "http://127.0.0.1:\$PORT/health" >/dev/null 2>&1 && echo "panel answers on port \$PORT" || echo "panel does not answer on port \$PORT" ;;
  start)   if [ "\$KIND" = systemd ]; then sudo systemctl start neodash; else as_user "\$DIR/start.sh"; fi ;;
  stop)    if [ "\$KIND" = systemd ]; then sudo systemctl stop neodash; else as_user "\$DIR/stop.sh"; fi ;;
  restart) if [ "\$KIND" = systemd ]; then sudo systemctl restart neodash; else as_user "\$DIR/stop.sh"; sleep 2; as_user "\$DIR/start.sh"; fi ;;
  logs)    if [ "\$KIND" = systemd ]; then journalctl -u neodash -f -n 100; else echo "Detach with Ctrl+A then D"; sleep 1; as_user screen -r neodash; fi ;;
  token)   if [ -f "\$DATA/setup.completed" ]; then echo "Setup is already completed."; else
             curl -fsS -m 5 -o /dev/null "http://127.0.0.1:\$PORT/setup" 2>/dev/null; sleep 1
             sudo grep -E '^token=' "\$DATA/setup.token" | cut -d= -f2-; fi ;;
  url)     echo "http://\$(hostname -I 2>/dev/null | awk '{print \$1}'):\$PORT" ;;
  2fa|allowlist) cd "\$DATA" && as_user env NEODASH_DATA_PATH="\$DATA" "\$JAVA" -jar "\$DIR/neodash.jar" "\$@" ;;
  update)  shift; curl -fsSL https://raw.githubusercontent.com/$REPO/main/install.sh | sudo bash -s -- --yes "\$@" ;;
  uninstall) shift; curl -fsSL https://raw.githubusercontent.com/$REPO/main/install.sh | sudo bash -s -- --uninstall "\$@" ;;
  *) cat <<'TXT'
neodash status | start | stop | restart | logs | url
neodash token              one-time setup token (until setup is completed)
neodash update [--version X.Y.Z]
neodash 2fa reset <user>   |  neodash allowlist off
neodash uninstall [--purge]
TXT
  ;;
esac
HELPEOF
chmod 0755 "$HELPER"
ok "Command 'neodash' installed ($HELPER)"

# Firewall
FW_DONE=""
if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q "Status: active"; then
    if [[ $OPT_FIREWALL -eq 1 ]] || { [[ $OPT_YES -eq 0 ]] && confirm "ufw is active: open port $PORT/tcp for the panel?" y; }; then
        run "Opening port $PORT in ufw" ufw allow "$PORT/tcp" && FW_DONE=ufw
    else info "ufw is active: open the port yourself with  ufw allow $PORT/tcp"; fi
elif command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
    if [[ $OPT_FIREWALL -eq 1 ]] || { [[ $OPT_YES -eq 0 ]] && confirm "firewalld is active: open port $PORT/tcp for the panel?" y; }; then
        run "Opening port $PORT in firewalld" bash -c "firewall-cmd -q --permanent --add-port=$PORT/tcp && firewall-cmd -q --reload" && FW_DONE=firewalld
    else info "firewalld is active: open the port with  firewall-cmd --permanent --add-port=$PORT/tcp"; fi
fi

# ------------------------------------------------------------------ 8. start
step "Starting NeoDash"
if [[ $OPT_NO_START -eq 1 ]]; then
    info "Not started (--no-start). Start it with: neodash start"
else
    if [[ $SERVICE_KIND == systemd ]]; then
        run "Starting service" systemctl restart neodash || die "The service did not start: journalctl -u neodash -n 50"
    else
        sudo -u "$RUN_USER" "$ND_DIR/stop.sh" >/dev/null 2>&1 || true
        run "Starting screen session" sudo -u "$RUN_USER" "$ND_DIR/start.sh" || die "Could not start NeoDash."
    fi
    wait_health() {
        local i
        for ((i = 0; i < 120; i++)); do
            curl -fsS -m 2 "http://127.0.0.1:$PORT/health" >/dev/null 2>&1 && return 0
            sleep 1
        done
        return 1
    }
    if run "Waiting for the panel on port $PORT" wait_health; then
        :
    else
        warn "The panel does not answer yet."
        [[ $SERVICE_KIND == systemd ]] && journalctl -u neodash -n 25 --no-pager 2>/dev/null | sed "s/^/    ${GRY}│${R} /"
        die "Check the log with: neodash logs"
    fi
fi

# ------------------------------------------------------------------ summary
IP_LAN="$(hostname -I 2>/dev/null | awk '{print $1}')"
IP_PUB="$(curl --proto '=https' --tlsv1.2 -fsS -m 4 https://api.ipify.org 2>/dev/null || true)"
URL="http://${IP_PUB:-${IP_LAN:-localhost}}:$PORT"
TOKEN=""
if [[ $OPT_NO_START -eq 0 && ! -f "$DATA_DIR/setup.completed" ]]; then
    # The one-time token is created when the setup page is first opened.
    curl -fsS -m 5 -o /dev/null "http://127.0.0.1:$PORT/setup" 2>/dev/null || true
    for _ in 1 2 3 4 5; do [[ -f "$DATA_DIR/setup.token" ]] && break; sleep 1; done
    [[ -f "$DATA_DIR/setup.token" ]] && TOKEN="$(grep -E '^token=' "$DATA_DIR/setup.token" | cut -d= -f2-)" || true
fi

line() { printf '  %s│%s %-14s %s\n' "$MAG" "$R" "$1" "$2"; }
echo
printf '  %s╭────────────────────────────────────────────────────────────╮%s\n' "$MAG" "$R"
if [[ $UPDATE -eq 1 ]]; then
    printf '  %s│%s  %s%sNeoDash %s is updated and running%s\n' "$MAG" "$R" "$B" "$GRN" "$NEW_VERSION" "$R"
else
    printf '  %s│%s  %s%sNeoDash %s is installed and running%s\n' "$MAG" "$R" "$B" "$GRN" "$NEW_VERSION" "$R"
fi
printf '  %s├────────────────────────────────────────────────────────────┤%s\n' "$MAG" "$R"
line "Panel" "${CYN}${URL}${R}"
[[ -n "$IP_LAN" && -n "$IP_PUB" && "$IP_LAN" != "$IP_PUB" ]] && line "Local network" "http://$IP_LAN:$PORT"
line "Servers" "$SERVER_DIR"
line "Data" "$DATA_DIR"
line "Java" "$JAVA_V ($JAVA_BIN)"
line "Runs as" "$RUN_USER via $SERVICE_KIND"
[[ -n "$FW_DONE" ]] && line "Firewall" "port $PORT opened ($FW_DONE)"
if [[ -n "$TOKEN" ]]; then
    printf '  %s├────────────────────────────────────────────────────────────┤%s\n' "$MAG" "$R"
    printf '  %s│%s  %sFirst start:%s open the panel and enter this one-time token:\n' "$MAG" "$R" "$B" "$R"
    printf '  %s│%s  %s%s%s\n' "$MAG" "$R" "$YEL$B" "$TOKEN" "$R"
    printf '  %s│%s  %s(show it again with: neodash token)%s\n' "$MAG" "$R" "$GRY" "$R"
fi
printf '  %s╰────────────────────────────────────────────────────────────╯%s\n' "$MAG" "$R"
echo
printf '  %sneodash status · logs · restart · update · uninstall%s\n' "$GRY" "$R"
printf '  %sHTTPS: put a reverse proxy (Caddy, nginx) or a Cloudflare Tunnel in front of the panel.%s\n\n' "$GRY" "$R"

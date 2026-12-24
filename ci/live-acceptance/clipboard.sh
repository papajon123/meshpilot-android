#!/usr/bin/env bash
# Sourced by stand.sh, then called by the emulator harness and the always-cleanup step.
set -euo pipefail
test "${RUNNER_ENVIRONMENT:-}" = github-hosted
test "${RUNNER_OS:-}" = Linux
test "${LIVE_SUITE:-}" = clipboard-x11
python3 ci/live-acceptance/verify_package.py "$LIVE_SUITE" "$MESH_VERSION" >/dev/null
base=/opt/meshpilot-live-agent
runtime=/run/meshpilot-clipboard
namespace=/run/netns/mpclip
xorg=/etc/X11/meshpilot.conf
entry=/usr/share/xsessions/meshpilot.desktop

prepare_network() {
  test ! -e "$namespace" && test ! -e "$base" && test ! -e "$runtime" || return 1
  sudo ip netns add mpclip
  touch "$state/mpclip-created"
  sudo ip -n mpclip link set lo up
  sudo apt-get -q update > "$logs/apt.log" 2>&1
  sudo DEBIAN_FRONTEND=noninteractive apt-get -qy install --no-install-recommends socat >> "$logs/apt.log" 2>&1
}

isolated() {
  local unit=$1 user=$2 dir=$3
  shift 3
  sudo systemd-run --quiet --collect --service-type=exec --unit="mpclip-$unit" \
    -p NetworkNamespacePath="$namespace" -p User="$user" -p WorkingDirectory="$dir" "$@"
}

start_isolated_server() {
  # Only loopback in the service namespace. Expose one TLS port to the emulator via a
  # private Unix socket, never a veth, LAN interface or wildcard TCP listener.
  isolated server "$(id -un)" "$mc" "$(command -v node)" node_modules/meshcentral --wanonly
  isolated bridge "$(id -un)" "$mc" /usr/bin/socat \
    "UNIX-LISTEN:$state/tls.sock,fork,mode=0600" TCP4:127.0.0.1:19856
  sudo systemd-run --quiet --collect --service-type=exec --unit=mpclip-local -p User="$(id -un)" \
    /usr/bin/socat TCP4-LISTEN:19856,bind=127.0.0.1,reuseaddr,fork "UNIX-CONNECT:$state/tls.sock"
  timeout 300 curl -kf --silent --retry-all-errors --retry 60 --retry-delay 3 -o /dev/null https://127.0.0.1:19856/ ||
    { echo "Isolated MeshCentral HTTPS not ready"; return 1; }
  test -s meshcentral-data/agentserver-cert-public.crt
}

start_control() {
  test ! -e /tmp/.X11-unix/X0
  isolated control mpagent "$base" "$base/meshagent" run
}

bootstrap() {
  local state=$LIVE_STATE mc=$RUNNER_TEMP/meshcentral name
  node ci/live-acceptance/provision.cjs agent "$mc" "$state" | tee -a "$GITHUB_STEP_SUMMARY"
  # Inherit mpagent on the runner's private control socket and one-shot field signals.
  sudo install -d -o "$(id -un)" -g mpagent -m 2750 "$runtime"
  if [[ $MESH_VERSION == 1.3.3 ]]; then
    for name in {,reference-}{desktop,keys,unicode}; do
      mkfifo -m 620 "$runtime/$name"
      mkfifo -m 640 "$runtime/ready-$name"
    done
  fi
  python3 -c '
import json, sys
from pathlib import Path
root = Path(sys.argv[1])
access = json.loads((root / "access.json").read_text())
access["node"] = json.loads((root / "agent.json").read_text())["agentNodeId"]
config = {"access": access}
if sys.argv[2] == "1.3.3":
    config["desktopDir"] = sys.argv[3]
(root / "fixture-config.json").write_text(json.dumps(config))
' "$state" "$MESH_VERSION" "$runtime"
  sudo systemd-run --quiet --collect --service-type=exec --unit=mpclip-fixture -p User="$(id -un)" \
    /usr/bin/python3 -I "$PWD/ci/live-acceptance/fixture_service.py" --config "$state/fixture-config.json"
  timeout 30 curl --silent --fail --retry-connrefused --retry 15 --retry-delay 1 -o /dev/null http://127.0.0.1:19857/access
}

# Keep a sibling hard link as proof of ownership across workflow steps. ln -T
# publishes atomically without replacing a file or following a directory link.
publish_file() {
  local source=$1 target=$2 marker="$LIVE_STATE/${2##*/}.link" link
  sudo mktemp "$target.XXXXXXXX" > "$marker"
  read -r link < "$marker"
  sudo install -m 644 "$source" "$link"
  sudo ln -T -- "$link" "$target"
}

remove_file() {
  local target=$1 marker="$LIVE_STATE/${1##*/}.link" link
  [[ -s "$marker" ]] || return 0
  read -r link < "$marker"
  [[ ${link%.*} == "$target" && ${link##*.} =~ ^[[:alnum:]]{8}$ && ! -L "$link" ]] || return 1
  if [[ ! -L "$target" && "$target" -ef "$link" ]]; then
    sudo rm -f -- "$target"
  fi
  sudo rm -f -- "$link"
  rm -f -- "$marker"
}

desktop() {
  sudo systemctl stop mpclip-control
  [[ ! -e "$xorg" && ! -L "$xorg" && ! -e "$entry" && ! -L "$entry" ]]
  if systemctl is-active --quiet display-manager; then return 1; fi
  local extras=()
  if [[ $MESH_VERSION == 1.3.3 ]]; then extras=(python3-tk python3-xlib libxtst6); fi
  sudo DEBIAN_FRONTEND=noninteractive apt-get -qy install --no-install-recommends "${extras[@]}" \
    lightdm xserver-xorg-core xserver-xorg-video-dummy xclip openbox xauth dbus-x11 fonts-dejavu-core
  sudo systemctl stop lightdm
  publish_file ci/live-acceptance/xorg.conf "$xorg"
  sudo install -m 644 ci/live-acceptance/clipboard.py "$runtime/session.py"
  printf '%s\n' '[Desktop Entry]' 'Name=MeshPilot' 'Type=Application' \
    "Exec=/usr/bin/python3 -I $runtime/session.py --session" > "$LIVE_STATE/session.desktop"
  publish_file "$LIVE_STATE/session.desktop" "$entry"
  isolated desktop root / /usr/sbin/lightdm --config="$PWD/ci/live-acceptance/lightdm.conf"
}

cleanup() {
  if [[ -f "$LIVE_STATE/mpclip-created" && -e "$namespace" ]]; then
    sudo systemctl stop mpclip-desktop mpclip-control mpclip-server mpclip-bridge mpclip-local mpclip-fixture 2>/dev/null || true
    remove_file "$entry"
    remove_file "$xorg"
    if [[ -d "$runtime" ]]; then
      sudo loginctl terminate-user mpagent 2>/dev/null || true
      sudo rm -rf -- "$runtime"
    fi
    if [[ -d "$base" ]]; then
      sudo rm -rf -- "$base"
      sudo userdel -r mpagent 2>/dev/null || true
    fi
    sudo ip netns delete mpclip
  fi
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
  umask 077
  case $1 in
    bootstrap) bootstrap ;;
    desktop) desktop ;;
    cleanup) cleanup ;;
    *) exit 2 ;;
  esac
fi

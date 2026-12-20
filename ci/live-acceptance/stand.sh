#!/usr/bin/env bash
# Brings up the throw-away live acceptance stand on a disposable GitHub-hosted Ubuntu VM:
# MeshCentral <version> on 127.0.0.1:19856 with the Mobile Companion plugin, one Linux Mesh
# Agent, OpenSSH with a shell/SFTP account, and the loopback fixture
# services (fixture_service.py). Every password is generated here for this run only, masked
# in the log and kept in a private directory that is never uploaded.
#
#   ci/live-acceptance/stand.sh <meshcentral-version> <state-dir> <log-dir>
set -euo pipefail
version=$1
state=$2
logs=$3
repo=$(pwd)
mc="$RUNNER_TEMP/meshcentral"
shell_user=mpshell
server_user=live-tester

# Only on a disposable GitHub-hosted Linux VM: this script adds system users and SSH settings.
test "${RUNNER_ENVIRONMENT:-}" = github-hosted
test "${RUNNER_OS:-}" = Linux
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "Invalid MeshCentral version: $version" >&2; exit 2; }

install -d -m 700 "$state"
install -d -m 700 "$logs"
umask 077
clipboard=false
if [[ ${LIVE_SUITE:-ordinary} == clipboard-x11 ]]; then
  test "$version" = 1.3.2
  clipboard=true
  source ci/live-acceptance/clipboard.sh
  prepare_network
fi

secret() { python3 -c 'import secrets; print(secrets.token_urlsafe(24))'; }
server_password=$(secret)
shell_password=$(secret)
for value in "$server_password" "$shell_password"; do echo "::add-mask::$value"; done
SERVER_PASSWORD=$server_password python3 - "$state/secrets.json" "$server_user" <<'PY'
import json, os, sys
with open(sys.argv[1], "x", encoding="utf-8") as handle:
    json.dump({"username": sys.argv[2], "password": os.environ["SERVER_PASSWORD"]}, handle)
PY

echo "::group::Install MeshCentral $version"
install -d -m 755 "$mc"
cd "$mc"
printf '{"private":true}\n' > package.json
npm install --no-audit --no-fund --save-exact "meshcentral@$version" > "$logs/npm-install.log" 2>&1 || { echo "MeshCentral installation failed"; exit 1; }
installed=$(node -p "require('./node_modules/meshcentral/package.json').version")
integrity=$(node -p "require('./package-lock.json').packages['node_modules/meshcentral'].integrity")
pinned=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["versions"].get(sys.argv[2], ""))' "$repo/ci/live-acceptance/meshcentral-integrity.json" "$version")
test "$installed" = "$version" || { echo "npm installed MeshCentral $installed instead of $version" >&2; exit 1; }
if [ -n "$pinned" ]; then
  test "$integrity" = "$pinned" || { echo "MeshCentral $version integrity differs from the pinned value" >&2; exit 1; }
  integrity_note="matches the pinned value"
else
  integrity_note="not pinned in ci/live-acceptance/meshcentral-integrity.json; npm registry integrity only"
fi
echo "MeshCentral $installed, $integrity ($integrity_note)"
# Record the actual installed version even if later stand setup fails.
MC_VERSION=$installed python3 - "$logs/stand-versions.json" <<'PYTHON'
import json, os, sys
with open(sys.argv[1], "w", encoding="utf-8") as handle:
    json.dump({"meshcentral": os.environ["MC_VERSION"]}, handle)
PYTHON
echo "::endgroup::"

echo "::group::Configure MeshCentral"
install -d -m 700 meshcentral-data meshcentral-data/plugins
cp -R "$repo/server/mobile-companion" meshcentral-data/plugins/mobilecompanion
rm -rf meshcentral-data/plugins/mobilecompanion/test
# Hybrid mode (no WANonly): SSH to local devices uses the server's local relay.
# The certificate name has dots, so 1.3.x does not force LAN mode, and matches the emulator address.
cat > meshcentral-data/config.json <<'JSON'
{
  "settings": {
    "cert": "10.0.2.2",
    "port": 19856,
    "redirPort": 0,
    "mpsPort": 0,
    "exactPorts": true,
    "portBind": "127.0.0.1",
    "selfUpdate": false,
    "plugins": { "enabled": true, "list": ["mobilecompanion"] }
  },
  "domains": {
    "": { "title": "MeshPilot live acceptance", "newAccounts": false, "ssh": true }
  }
}
JSON
# The password reaches MeshCentral through its MESHCENTRAL_<argument> environment form, not argv.
MESHCENTRAL_PASS=$server_password timeout 600 node node_modules/meshcentral --createaccount "$server_user" > "$logs/meshcentral-createaccount.log" 2>&1
grep -q '^Done' "$logs/meshcentral-createaccount.log" || { echo "MeshCentral account creation failed"; exit 1; }
echo "::endgroup::"

if [[ ${LIVE_SUITE:-ordinary} == access ]] || $clipboard; then
  node "$repo/ci/live-acceptance/provision.cjs" accounts "$mc" "$state"
fi
echo "::group::Start MeshCentral"
if $clipboard; then
  start_isolated_server
else
  nohup node node_modules/meshcentral > "$logs/meshcentral.log" 2>&1 &
  echo $! > "$state/meshcentral.pid"
  for _ in $(seq 1 150); do
    if curl -ksf -o /dev/null https://127.0.0.1:19856/ && [ -f meshcentral-data/agentserver-cert-public.crt ]; then break; fi
    kill -0 "$(cat "$state/meshcentral.pid")" || { echo "MeshCentral startup or plugin check failed"; exit 1; }
    sleep 2
  done
fi
curl -ksf -o /dev/null https://127.0.0.1:19856/ || { echo "MeshCentral startup or plugin check failed"; exit 1; }
# Fail closed before enrolling any fixture if the listener is not strictly local.
listeners=$(ss -H -ltn 'sport = :19856' | awk '{print $4}')
test "$listeners" = '127.0.0.1:19856' || { echo "Unexpected MeshCentral bind address"; exit 1; }
if ! $clipboard && grep -q 'Error loading plugin' "$logs/meshcentral.log"; then echo "Mobile Companion did not load" >&2; echo "MeshCentral startup or plugin check failed"; exit 1; fi
echo "::endgroup::"
cd "$repo"

echo "::group::Device groups and SSH devices"
node ci/live-acceptance/provision.cjs groups "$mc" "$state"
if [[ ${LIVE_SUITE:-ordinary} == access ]] || $clipboard; then
  node ci/live-acceptance/provision.cjs access "$mc" "$state"
fi
echo "::endgroup::"

echo "::group::Linux Mesh Agent"
# The agent release and its SHA-384 come from the installed MeshCentral's own agent manifest.
read -r agent_tag agent_sha384 < <(python3 - "$mc/node_modules/meshcentral/agents/agent-defaults.json" <<'PY'
import json, sys
manifest = json.load(open(sys.argv[1], encoding="utf-8"))
for release in manifest["releases"]:
    for item in release["files"]:
        if item["filename"] == "meshagent_x86-64":
            if release["repository"] != "Ylianst/MeshAgent":
                sys.exit("unexpected agent repository")
            print(release["tag"], item["sha384"])
            sys.exit(0)
sys.exit("meshagent_x86-64 is not in the MeshCentral agent manifest")
PY
)
[[ "$agent_tag" =~ ^[A-Za-z0-9._-]+$ && "$agent_sha384" =~ ^[0-9a-f]{96}$ ]]
agent_download=$(mktemp -d)
curl -fsSL --retry 3 -o "$agent_download/meshagent" "https://github.com/Ylianst/MeshAgent/releases/download/$agent_tag/meshagent_x86-64"
echo "$agent_sha384  $agent_download/meshagent" | sha384sum -c --quiet
# The agent's own terminal requires a normal login shell; the account remains
# password-locked and sshd below only permits the separate synthetic SSH account.
sudo useradd --create-home --shell /bin/bash mpagent
sudo install -d -o mpagent -g mpagent -m 700 /opt/meshpilot-live-agent
sudo install -o mpagent -g mpagent -m 700 "$agent_download/meshagent" /opt/meshpilot-live-agent/meshagent
sudo install -o mpagent -g mpagent -m 600 "$state/agent/meshagent.msh" /opt/meshpilot-live-agent/meshagent.msh
rm -rf "$agent_download"
if $clipboard; then
  start_control
  echo "MeshCentral $installed, Linux Agent $agent_tag (manifest verified)"
  echo "::endgroup::"
  exit 0
fi
sudo -H -u mpagent bash -c 'cd /opt/meshpilot-live-agent && nohup ./meshagent run' > "$logs/meshagent.log" 2>&1 &
node ci/live-acceptance/provision.cjs agent "$mc" "$state"
echo "::endgroup::"

echo "::group::OpenSSH accounts and fixture directories"
if [ ! -x /usr/sbin/sshd ]; then
  sudo apt-get update -q
  sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -q openssh-server
fi
sudo useradd --create-home --shell /bin/bash "$shell_user"
printf '%s:%s\n' "$shell_user" "$shell_password" | sudo chpasswd
sudo install -d -o root -g root -m 1777 /tmp/mesh-fixture
# A dedicated sshd, on this disposable runner only; never expose the fixture on a public interface.
sudo systemctl stop ssh.socket ssh.service 2>/dev/null || true
sudo ssh-keygen -A
sudo install -d -m 755 /run/sshd
cat > "$state/sshd_config" <<CONF
Port 22
ListenAddress 127.0.0.1
HostKey /etc/ssh/ssh_host_ed25519_key
PidFile $state/sshd.pid
AllowUsers $shell_user
PasswordAuthentication yes
KbdInteractiveAuthentication no
PermitRootLogin no
AllowTcpForwarding no
X11Forwarding no
Subsystem sftp internal-sftp
CONF
sudo /usr/sbin/sshd -t -f "$state/sshd_config"
sudo /usr/sbin/sshd -f "$state/sshd_config" -E "$logs/sshd.log"
for _ in $(seq 1 30); do (exec 3<>/dev/tcp/127.0.0.1/22) 2> /dev/null && break; sleep 1; done
(exec 3<>/dev/tcp/127.0.0.1/22)
echo "::endgroup::"

echo "::group::Fixture services"
SHELL_PASSWORD=$shell_password python3 - "$state" "$shell_user" <<'PYTHON'
import json, os, sys
state, shell_user = sys.argv[1:]
secrets = json.load(open(os.path.join(state, "secrets.json"), encoding="utf-8"))
groups = json.load(open(os.path.join(state, "groups.json"), encoding="utf-8"))
agent = json.load(open(os.path.join(state, "agent.json"), encoding="utf-8"))
config = {
    "liveFixture": {
        "serverUrl": "https://10.0.2.2:19856",
        "username": secrets["username"],
        "password": secrets["password"],
        "agentNodeId": agent["agentNodeId"],
        "sshNodeId": groups["sshShellNodeId"],
        "sshUsername": shell_user,
        "sshPassword": os.environ["SHELL_PASSWORD"],
        "testDirectory": "/tmp/mesh-fixture",
    },
}
if os.environ.get("LIVE_SUITE") == "access":
    config["access"] = json.load(open(os.path.join(state, "access.json"), encoding="utf-8"))
    config["access"]["node"] = agent["agentNodeId"]
with open(os.path.join(state, "fixture-config.json"), "x", encoding="utf-8") as handle:
    json.dump(config, handle)
PYTHON
bootstrap=fixture
if [[ ${LIVE_SUITE:-ordinary} == access ]]; then bootstrap=access; fi
nohup python3 -I ci/live-acceptance/fixture_service.py --config "$state/fixture-config.json" > "$logs/fixture-service.log" 2>&1 &
echo $! > "$state/fixture.pid"
timeout 60s curl -sf --retry-connrefused --retry 59 --retry-delay 1 -o /dev/null "http://127.0.0.1:19857/$bootstrap"
node ci/live-acceptance/provision.cjs ssh-check "$mc" "$state"
echo "::endgroup::"

echo "::group::Stand versions"
openssh=$(dpkg-query -W -f='${Version}' openssh-server 2> /dev/null || true)
MC_VERSION=$installed MC_INTEGRITY=$integrity MC_INTEGRITY_NOTE=$integrity_note AGENT_TAG=$agent_tag \
AGENT_SHA384=$agent_sha384 OPENSSH=$openssh python3 - "$state/agent.json" "$logs/stand-versions.json" <<'PY'
import json, os, platform, subprocess, sys
agent = json.load(open(sys.argv[1], encoding="utf-8"))
versions = {
    "meshcentral": os.environ["MC_VERSION"],
    "meshcentralIntegrity": os.environ["MC_INTEGRITY"],
    "meshcentralIntegrityNote": os.environ["MC_INTEGRITY_NOTE"],
    "node": subprocess.run(["node", "--version"], capture_output=True, text=True, check=True).stdout.strip(),
    "agentRelease": "Ylianst/MeshAgent %s meshagent_x86-64" % os.environ["AGENT_TAG"],
    "agentSha384": os.environ["AGENT_SHA384"],
    "agentReportedVersion": agent.get("agentVersion"),
    "agentCore": agent.get("agentCore"),
    "agentOs": agent.get("osdesc"),
    "openssh": os.environ["OPENSSH"] or "unknown",
    "mobileCompanion": json.load(open("server/mobile-companion/config.json", encoding="utf-8"))["version"],
    "runnerKernel": platform.release(),
}
with open(sys.argv[2], "w", encoding="utf-8") as handle:
    json.dump(versions, handle, indent=2)
PY
cat "$logs/stand-versions.json"
echo "::endgroup::"

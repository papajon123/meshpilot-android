"""One disposable comparison. The LightDM session owns both the Agent and xclip."""
from dataclasses import dataclass
import os
from pathlib import Path
import pwd
import re
import socket
import struct
import subprocess as sp
import sys

SOCKET = "/run/meshpilot-clipboard/control"
MARKER = "meshpilot133"
BASE = "/opt/meshpilot-live-agent"
SCRIPT = "ci/live-acceptance/clipboard.sh"
CLASS = "ru.papajon.meshcentralmobile.mesh.LiveClipboardAcceptanceTest"
DESKTOP_CLASS = "ru.papajon.meshcentralmobile.mesh.LiveDesktopAcceptanceTest"
FAILURES = {"denied", "rejected", "failed"}
READS = FAILURES | {"timeout", "exact", "empty", "missing", "different"}
WRITES = FAILURES | {"unconfirmed", "acknowledged"}
CASES = ("headless-viewer", "headless-owner", "x11-viewer", "x11-owner")


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def verify_session(agent, desktop):
    sid = os.environ["XDG_SESSION_ID"]
    props = sp.check_output(["loginctl", "show-session", sid], text=True).splitlines()
    require({"Active=yes", "Remote=no", "Type=x11", "Class=user", "Service=lightdm-autologin",
             "Name=mpagent"} <= set(props), "inactive or unexpected login")
    require(agent.poll() is None and desktop.poll() is None, "desktop or agent exited")
    require(f"/session-{sid}.scope" in Path(f"/proc/{agent.pid}/cgroup").read_text(),
            "agent outside login")
    require(os.environ["DISPLAY"].startswith(":"), "nonlocal display")


def xclip(value=None):
    cmd = ["xclip", "-selection", "clipboard"]
    if value is None:
        return sp.check_output(cmd + ["-out"], timeout=5)
    sp.run(cmd + ["-in"], input=value, check=True, timeout=5)


def watch_field(value, focused, pipe):
    signalled = False

    def changed(*_):
        nonlocal signalled
        if not signalled and value.get() == MARKER and focused():
            with os.fdopen(os.open(pipe, os.O_WRONLY | os.O_NONBLOCK), "wb") as writer:
                writer.write(b"M")
            signalled = True

    value.trace_add("write", changed)


def desktop_target(channel, agent, desktop):
    # A non-executable text field. The only host commands are single-byte synchronization.
    import tkinter as tk

    window = tk.Tk()
    window.overrideredirect(True)
    window.geometry(f"{window.winfo_screenwidth()}x{window.winfo_screenheight()}+0+0")
    window.configure(background="red")
    tk.Frame(window, background="blue").place(relx=0.5, relwidth=0.5, relheight=1)
    value = tk.StringVar(window)
    field = tk.Entry(window, textvariable=value)
    field.place(relx=0.5, rely=0.8, anchor="center")
    window.wait_visibility()
    field.focus_force()
    window.update()
    require(window.focus_get() == field and not field.get(), "input target unavailable")
    watch_field(value, lambda: window.focus_get() == field, Path(SOCKET).with_name("field"))
    verify_session(agent, desktop)
    channel.sendall(b"R")
    # Keep X events flowing during instrumentation, including the final key releases.
    def done(sock, _):
        window.deletefilehandler(sock)
        window.after(1000, window.quit)

    window.createfilehandler(channel, tk.READABLE, done)
    window.after(120000, window.quit)
    window.mainloop()
    require(channel.recv(1) == b"D", "missing desktop result")
    verify_session(agent, desktop)
    require(window.focus_get() == field, "input target lost focus")
    channel.sendall(b"M" if field.get() == MARKER else b"E" if not field.get() else b"O")
    window.destroy()


def session():
    # This process is the X session, launched by LightDM as the locked synthetic user.
    with socket.socket(socket.AF_UNIX) as channel:
        channel.connect(SOCKET)
        channel.settimeout(150)
        desktop = sp.Popen(["openbox", "--sm-disable"])
        agent = sp.Popen(["./meshagent", "run"], cwd=BASE)
        try:
            for role in ("viewer", "owner"):
                seed = f"seed-x11-{role}".encode()
                target = f"write-x11-{role}".encode()
                xclip(seed)
                require(xclip() == seed, "seed mismatch")
                verify_session(agent, desktop)
                channel.sendall(b"R")
                require(channel.recv(1) == b"D", "missing Android result")
                actual = xclip()
                verify_session(agent, desktop)
                channel.sendall(b"W" if actual == target else b"S" if actual == seed else b"O")
            if channel.recv(1) == b"K":
                desktop_target(channel, agent, desktop)
                channel.recv(1)  # Keep the session alive until the host has the last result.
        finally:
            agent.terminate()
            desktop.terminate()


def failure_stage(output):
    # Never include Android's stack trace or an arbitrary exception message.
    if "INSTRUMENTATION_RESULT: shortMsg=" in output:
        return "runner failure"
    if "INSTRUMENTATION_STATUS_CODE: -4" in output or "INSTRUMENTATION_STATUS_CODE: -3" in output:
        return "skipped"
    if "java.lang.AssertionError: Unexpected device rights" in output:
        return "rights mismatch"
    for stage in ("load isolated access fixture", "open pinned client", "verify node and rights",
                  "read clipboard", "write clipboard"):
        if f"java.lang.AssertionError: Live fixture step failed: {stage} (" in output:
            return stage
    if "INSTRUMENTATION_STATUS: comparison=" in output:
        return "invalid instrumentation envelope"
    return "no observation"


def statuses(output, key):
    return re.findall(rf"^INSTRUMENTATION_STATUS: {key}=(.*)$", output, re.M)


def comparison_events(output, row, test_class=CLASS):
    """Return closed observations and a test code only if the runner also finished in order."""
    display, role = row.split("-")
    identity = {"class": test_class, "test": display + role.title()}
    events = []
    offset = 0
    for match in re.finditer(r"^INSTRUMENTATION_STATUS_CODE: (.*)\n", output, re.M):
        bundle = output[offset:match.start()]
        code = match[1]
        if re.search(r"^INSTRUMENTATION_(?!STATUS: )", bundle, re.M):
            return events, None
        values = statuses(bundle, "comparison")
        matching = all(statuses(bundle, k) == [v] for k, v in identity.items())
        if offset == 0:
            if code != "1" or values or not matching:
                return [], None
        elif code == "2":
            if any(statuses(bundle, key) for key in identity):
                return (events if matching else []), None
            events.append(values[0] if len(values) == 1 else None)
        elif code in {"0", "-1", "-2", "-3", "-4"}:
            tail = output[match.end():]
            if any(value != v for k, v in identity.items() for value in statuses(bundle + tail, k)):
                return [], None
            if (not matching or values or not runner_finished(tail)
                    or "INSTRUMENTATION_FAILED:" in output or "INSTRUMENTATION_RESULT: shortMsg=" in output):
                return events, None
            return events, code
        else:
            return [], None
        offset = match.end()

    # ADB can cut off the repeated test/class at the end of the final bundle.
    # Ignore only a trailing prefix of this case, never a conflicting identity.
    before, _, last = output.removesuffix("\n").rpartition("\n")
    if last and any(f"INSTRUMENTATION_STATUS: {k}={v}".startswith(last) for k, v in identity.items()):
        output = before
    if any(statuses(output, k) not in ([v], [v, v]) for k, v in identity.items()):
        return [], None
    return events, None


def runner_finished(tail):
    # Android may print a multiline result stream between test and runner completion.
    markers = re.findall(r"^INSTRUMENTATION_.*$", tail, re.M)
    return (bool(markers) and markers[-1] == "INSTRUMENTATION_CODE: -1"
            and all(line.startswith("INSTRUMENTATION_RESULT: ") for line in markers[:-1]))


def observations(output, row):
    # Partial stdout is evidence only. Never copy arbitrary adb text into the summary.
    events, _ = comparison_events(output, row)
    values = statuses(output, "comparison")

    def outcome(operation, allowed):
        prefix = f"{row} {operation} "
        matches = [line for line in values if line.startswith(prefix)]
        if len(matches) != 1 or matches[0] not in events:
            return "unknown"
        value = matches[0][len(prefix):]
        return value if value in allowed else "unknown"

    # A local stop is diagnostic evidence only. No write request was sent.
    return [outcome("read", READS), outcome("write", WRITES | {"local-restricted"})]


def finished(output, row):
    _, terminal = comparison_events(output, row)
    return terminal is not None


def parse(output, row):
    read, write = observations(output, row)
    events, terminal = comparison_events(output, row)
    require(terminal == "0" and read in READS and write in WRITES
            and events == [f"{row} read {read}", f"{row} write {write}"],
            "incomplete instrumentation")
    return [read, write]


def accepted(rows):
    # The control has no independent clipboard. Only the exact live pair verifies the owner.
    return (set(rows) == set(CASES)
            and all(rows[case][0] in READS - {"failed", "exact"}
                    and rows[case][1] in WRITES - {"failed"} and rows[case][2] == "unavailable"
                    for case in ("headless-viewer", "headless-owner"))
            and rows.get("x11-owner") == ["exact", "acknowledged", "written"]
            and rows.get("x11-viewer") == ["exact", "denied", "original"])


def report(message):
    print(message, flush=True)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        print(message, file=summary)


def control():
    pid = int(sp.check_output(["systemctl", "show", "mpclip-control", "-p", "MainPID", "--value"], timeout=5))
    require(pid > 0, "control agent stopped")
    keys = sp.check_output(["sudo", "cat", f"/proc/{pid}/environ"], timeout=5).split(b"\0")
    require(not any(k.startswith((b"DISPLAY=", b"WAYLAND_DISPLAY=", b"XDG_SESSION_ID=")) for k in keys)
            and not list(Path("/tmp/.X11-unix").glob("X*")), "control has display")
    sessions = sp.check_output(["loginctl", "list-sessions", "--no-legend"], text=True, timeout=5)
    require(not any("mpagent" in line.split() for line in sessions.splitlines()), "control has login")


@dataclass
class Observation:
    seed: str = "skipped"
    read: str = "skipped"
    write: str = "skipped"
    after: str = "skipped"
    status: str = "skipped"

    def publish(self, row):
        if row == CASES[0]:
            report("\n| Session and rights | Seed | Android read | Android write | xclip after | Evidence |\n"
                   "| --- | --- | --- | --- | --- | --- |")
        report(f"| {row} | {self.seed} | {self.read} | {self.write} | {self.after} | {self.status} |")


def measure(runner, row, result, channel=None):
    display, role = row.split("-")
    print(f"Starting {row}", flush=True)
    result.seed = "unavailable"
    result.status = "control unavailable" if channel is None else "X11 seed unavailable"
    if channel is None:
        control()
    else:
        require(channel.recv(1) == b"R", "active X11 session or seed not verified")
        result.seed = "verified"

    cmd = ["adb", "shell", "am", "instrument", "-w", "-r", "-e", "class",
           f"{CLASS}#{display}{role.title()}", "-e", "liveAccess", "isolated",
           "-e", "clipboardComparison", "isolated", runner]
    result.read = result.write = "unknown"
    result.after = "unavailable"
    result.status = "adb unavailable"
    try:
        output = sp.check_output(cmd, timeout=100, text=True, errors="replace", stderr=sp.STDOUT)
    except (sp.CalledProcessError, sp.TimeoutExpired) as error:
        output = error.output or ""
        if isinstance(output, bytes):
            output = output.decode(errors="replace").replace("\r\n", "\n")
        result.read, result.write = observations(output, row)
        result.status = "adb timeout" if isinstance(error, sp.TimeoutExpired) else "adb error"
        raise RuntimeError(result.status) from None

    try:
        result.read, result.write = parse(output, row)
        status = "complete"
    except RuntimeError:
        result.read, result.write = observations(output, row)
        status = result.status = failure_stage(output)
        # A missing terminal event may mean the previous test is still running.
        require(finished(output, row), "instrumentation completion not verified")
    if channel is None:
        result.status = "control lost"
        control()
    else:
        result.status = "X11 readback unavailable"
        channel.sendall(b"D")
        result.after = {b"W": "written", b"S": "original", b"O": "different"}.get(channel.recv(1), "unavailable")
        require(result.after != "unavailable", "X11 readback unavailable")
    result.status = status


def record_x11_agent():
    result = sp.run(["node", "ci/live-acceptance/provision.cjs", "x11-agent",
                     Path(os.environ["RUNNER_TEMP"]) / "meshcentral", os.environ["LIVE_STATE"]],
                    check=True, timeout=60, stdout=sp.PIPE, text=True)
    report("\n" + result.stdout.strip())


def check_desktop(runner, channel):
    frame = sent = delivery = after = "unavailable"
    try:
        channel.sendall(b"K")
        require(channel.recv(1) == b"R", "desktop target unavailable")
        cmd = ["adb", "shell", "am", "instrument", "-w", "-r", "-e", "class",
               f"{DESKTOP_CLASS}#x11Owner", "-e", "liveAccess", "isolated",
               "-e", "desktopComparison", "isolated", runner]
        output = sp.check_output(cmd, timeout=100, text=True, errors="replace", stderr=sp.STDOUT)
        events, terminal = comparison_events(output, "x11-owner", DESKTOP_CLASS)
        expected = ["x11-owner desktop frame", "x11-owner desktop queued", "x11-owner desktop matched"]
        require(terminal is not None, "desktop instrumentation incomplete")
        if events[:1] == expected[:1]:
            frame = "matched"
        if events[:2] == expected[:2]:
            sent = "queued"
        if events == expected:
            delivery = "matched"
        elif events == expected[:2] + ["x11-owner desktop timeout"]:
            delivery = "timeout"
        channel.sendall(b"D")
        after = {b"M": "matched", b"E": "empty", b"O": "different"}.get(channel.recv(1), "unavailable")
        require(terminal == "0" and events == expected and after == "matched",
                "desktop frame or text delivery not verified")
    finally:
        report(f"\nOwner desktop · frame {frame} · text {sent} · delivery {delivery} · X11 field {after}")


def run_cases(record, pending, runner):
    pending["headless-viewer"].status = "Android API 35 unavailable"
    require(sp.check_output(["adb", "shell", "getprop", "ro.build.version.sdk"], timeout=10).strip() == b"35",
            "expected Android API 35")
    pending["headless-viewer"].status = "fixture unavailable"
    sp.run(["bash", SCRIPT, "bootstrap"], check=True, timeout=60)
    for row in CASES[:2]:
        record(row)
    pending["x11-viewer"].seed = "unavailable"
    pending["x11-viewer"].status = "desktop unavailable"
    with socket.socket(socket.AF_UNIX) as listener:
        listener.bind(SOCKET)
        os.chmod(SOCKET, 0o660)
        listener.listen(1)
        listener.settimeout(60)
        print("Starting LightDM", flush=True)
        sp.run(["bash", SCRIPT, "desktop"], check=True, timeout=240, stdout=sp.DEVNULL, stderr=sp.DEVNULL)
        try:
            channel, _ = listener.accept()
        except TimeoutError:
            active = sp.run(["systemctl", "is-active", "--quiet", "mpclip-desktop"], timeout=5).returncode == 0
            raise RuntimeError("LightDM did not launch the test session" if active else "LightDM exited")
        with channel:
            channel.settimeout(25)
            _, uid, _ = struct.unpack("3i", channel.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
            require(uid == pwd.getpwnam("mpagent").pw_uid, "unexpected session user")
            for row in CASES[2:]:
                record(row, channel)
            if os.environ.get("MESH_VERSION") == "1.3.3":
                record_x11_agent()
                check_desktop(runner, channel)


def compare(runner):
    require(os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted" and
            os.environ.get("LIVE_SUITE") == "clipboard-x11", "unexpected runner")
    pending = {row: Observation() for row in CASES}
    rows = {}

    def record(row, channel=None):
        result = pending.pop(row)
        try:
            measure(runner, row, result, channel)
        finally:
            result.publish(row)
        if result.status == "complete":
            rows[row] = [result.read, result.write, result.after]

    version = os.environ.get("MESH_VERSION")
    require(version in ("1.3.2", "1.3.3"), "unexpected clipboard version")
    report(f"### Clipboard comparison · Android API 35 · MeshCentral {version}\n")
    try:
        if runner == "--setup-failed":
            for result in pending.values():
                result.status = "adb setup failed"
            raise RuntimeError("adb setup failed")
        run_cases(record, pending, runner)
    finally:
        for row, result in pending.items():
            result.publish(row)
    report("\nLightDM · local X11 · active logind user session and Agent in its scope "
           "verified before and after each graphical case. Control without login or display.")
    require(len(rows) == 4, "incomplete Android observations")
    require(accepted(rows), "full readback or explicit view-only denial not verified")


if __name__ == "__main__":
    try:
        if sys.argv[1] == "--session":
            session()
        else:
            compare(sys.argv[1])
    except Exception as error:
        # Never echo instrumentation, shell output, environment or session identifiers.
        sys.exit(str(error) if isinstance(error, RuntimeError) else type(error).__name__)

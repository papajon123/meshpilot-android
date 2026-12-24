"""Real XTEST delivery on a private Xvfb, never the caller's display."""
from concurrent.futures import ThreadPoolExecutor
from importlib.util import find_spec
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch


def exercise():
    from Xlib import X, display
    from test_live_clipboard import clip

    check = unittest.TestCase()

    # Start with focus on a different window, as with Openbox's support window.
    connection = display.Display()
    sink = connection.screen().root.create_window(
        0, 0, 1, 1, 0, X.CopyFromParent, event_mask=X.KeyPressMask | X.KeyReleaseMask)
    sink.map()

    def divert():
        sink.set_input_focus(X.RevertToParent, X.CurrentTime)
        connection.sync()

    inject = clip.inject_local

    def send(marker):
        if steal_focus:
            divert()
        inject(marker)

    def finish():
        ready = host.recv(1)
        host.sendall(b"D")
        return ready

    for steal_focus in (False, True):
        divert()
        host, session = socket.socketpair()
        host.settimeout(5)
        with (host, session, ThreadPoolExecutor(1) as pool,
              patch.object(clip, "verify_session"), patch.object(clip, "inject_local", send)):
            ready = pool.submit(finish)
            clip.desktop_target(session, None, None, b"L")
            check.assertEqual(ready.result(), b"R")
            field = clip.FIELD.unpack(host.recv(clip.FIELD.size, socket.MSG_WAITALL))
            connection.sync()
            events = [connection.next_event().type for _ in range(connection.pending_events())]
            diverted = events.count(X.KeyPress), events.count(X.KeyRelease)
            if steal_focus:
                check.assertEqual(field, (b"L", b"F", 0, 0, 0, 1))
                check.assertEqual(diverted, (8, 8))
            else:
                check.assertEqual((field, diverted), ((b"L", b"M", 8, 8, 0, 0), (0, 0)))
    connection.close()


class XTestDeliveryTest(unittest.TestCase):
    @unittest.skipUnless(all(shutil.which(tool) for tool in ("xvfb-run", "Xvfb", "xauth"))
                         and find_spec("Xlib") and find_spec("tkinter"), "needs Xvfb, xauth, Tk and python-xlib")
    def test_delivery_and_diverted_input(self):
        with tempfile.TemporaryDirectory() as home:
            child = subprocess.run(
                ["xvfb-run", "-a", "-s", "-screen 0 1024x768x24 -nolisten tcp",
                 sys.executable, "-c", "from test_live_xtest import exercise; exercise()"],
                cwd=Path(__file__).parent, env=dict(os.environ, HOME=home), timeout=15,
                text=True, capture_output=True)
        self.assertEqual(child.returncode, 0, child.stderr)

"""Run only the X11 file lifecycle, with fake services and temporary destinations."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class DesktopFilesTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        (self.root / "mpclip-created").touch()
        (self.root / "namespace").touch()
        (self.root / "runtime").mkdir()
        self.config = self.root / "meshpilot.conf"
        self.entry = self.root / "meshpilot.desktop"

    def run_step(self, step, success=True):
        result = subprocess.run(["bash", "-c", """
            source ci/live-acceptance/clipboard.sh
            namespace=$LIVE_STATE/namespace
            runtime=$LIVE_STATE/runtime
            base=$LIVE_STATE/absent
            xorg=$LIVE_STATE/meshpilot.conf
            entry=$LIVE_STATE/meshpilot.desktop
            systemctl() { return 1; }
            isolated() { :; }
            sudo() {
                case $1 in
                    systemctl|loginctl|ip) return 0 ;;
                    DEBIAN_FRONTEND=*)
                        if [[ -f $LIVE_STATE/collision ]]; then echo foreign > "$entry"; fi
                        return 0 ;;
                    install|mktemp|ln|rm)
                        [[ ${!#} == "$LIVE_STATE/"* ]] || exit 99
                        command "$@" ;;
                    *) exit 99 ;;
                esac
            }
            "$1"
        """, "test", step], cwd=Path(__file__).resolve().parents[1], capture_output=True,
            env=dict(os.environ, LIVE_STATE=str(self.root), RUNNER_ENVIRONMENT="github-hosted",
                     RUNNER_OS="Linux", LIVE_SUITE="clipboard-x11", MESH_VERSION="1.3.2"))
        self.assertEqual(result.returncode, 0 if success else 1, result.stderr)

    def test_existing_paths_and_dangling_links_survive_refusal(self):
        self.config.write_text("foreign")
        self.run_step("desktop", False)
        self.run_step("cleanup")
        self.assertEqual(self.config.read_text(), "foreign")
        self.config.unlink()
        self.entry.symlink_to(self.root / "missing")
        self.run_step("desktop", False)
        self.run_step("cleanup")
        self.assertTrue(self.entry.is_symlink())
        self.assertFalse(self.config.exists())

    def test_collision_during_install_only_removes_first_file(self):
        (self.root / "collision").touch()
        self.run_step("desktop", False)
        self.assertTrue(self.config.is_file())
        self.run_step("cleanup")
        self.assertEqual(list(self.root.glob("meshpilot.*")), [self.entry])
        self.assertEqual(self.entry.read_text(), "foreign\n")

    def test_replacement_and_repeated_cleanup(self):
        self.run_step("desktop")
        self.assertIn("--session", self.entry.read_text())
        self.entry.unlink()
        self.entry.write_text("replacement")
        self.run_step("cleanup")
        self.assertFalse(self.config.exists())
        self.config.write_text("new")
        self.run_step("cleanup")
        self.assertEqual(self.entry.read_text(), "replacement")
        self.assertEqual(self.config.read_text(), "new")

    def test_successful_install_leaves_no_links_after_cleanup(self):
        self.run_step("desktop")
        self.run_step("cleanup")
        self.assertEqual(list(self.root.glob("meshpilot.*")), [])

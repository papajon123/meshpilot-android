"""Execute the same independent disk checks as the Android live fixture, offline."""
import base64
import contextlib
import hashlib
import io
from pathlib import Path
import runpy
import tempfile
import unittest

disk = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'app/src/androidTest/assets/live_disk.py'))


class DiskTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve() / 'test'
        self.owner = b'synthetic'
        self.files = [self.root / name for name in ('original', 'complete', 'partial')]
        self.partial = self.files[-1]
        self.data = bytes(i % 251 for i in range(32760))

    def test_partial_requires_all_of_block_one_and_correct_tail(self):
        disk['reserve'](self.root, self.owner)
        for data, reason, prefix in (
            (b'', 'short', 'unknown'), (self.data[:12288], 'short', 'match'),
            (self.data[:16380], 'ok', 'match'), (self.data[:28672], 'ok', 'match'),
            (self.data, 'ok', 'match'), (b'x' + self.data[1:], 'content', 'mismatch'),
            (self.data[:16380] + b'x', 'content', 'mismatch'), (self.data + b'x', 'long', 'unknown'),
        ):
            self.partial.write_bytes(data)
            self.assertEqual(disk['inspect_file'](self.partial, 'partial', 32760),
                             ('partial', reason, len(data), prefix))
        self.partial.unlink()
        self.assertEqual(disk['inspect_file'](self.partial, 'partial', 32760)[1], 'missing')
        self.assertEqual(disk['inspect_file'](self.partial, 'partial', 32760, None, True)[1], 'absent')

    def test_verification_error_identifies_object_and_still_allows_cleanup(self):
        disk['reserve'](self.root, self.owner)
        original, copy, partial = self.files
        digest = base64.b64encode(hashlib.sha256(b'one').digest())
        checks = [(original, 'original', 3, digest), (copy, 'complete', 3, digest),
                  (partial, 'partial', 32760, None, True)]
        for target in ('original', 'complete'):
            original.write_bytes(b'bad' if target == 'original' else b'one')
            copy.write_bytes(b'bad')
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                disk['verify'](checks)
            self.assertEqual(output.getvalue(), f'MC_DISK {target} digest 3 unknown\n')
        disk['cleanup'](self.root, self.owner, self.files, False)
        self.assertFalse(self.root.exists())

    def test_lost_creation_marker_and_absent_directory(self):
        disk['reserve'](self.root, self.owner)  # no response or seed step
        for _ in range(2):
            disk['cleanup'](self.root, self.owner, self.files, False)
            self.assertFalse(self.root.exists())

    def test_foreign_directory_or_symlink_never_cleaned(self):
        disk['reserve'](self.root, b'other')
        self.partial.write_bytes(b'foreign')
        with self.assertRaises(FileExistsError):
            disk['reserve'](self.root, self.owner)
        with self.assertRaises(ValueError):
            disk['cleanup'](self.root, self.owner, self.files, False)
        link = self.root.with_name('link')
        link.symlink_to(self.root)
        with self.assertRaises(ValueError):
            disk['cleanup'](link, b'other', [link / 'partial'], False)
        self.assertEqual(self.partial.read_bytes(), b'foreign')

    def test_unknown_files_survive_and_fail_cleanup(self):
        disk['reserve'](self.root, self.owner)
        extra = self.root / 'unexpected'
        extra.write_bytes(b'foreign')
        with self.assertRaises(ValueError):
            disk['cleanup'](self.root, self.owner, self.files, False)
        self.assertEqual(extra.read_bytes(), b'foreign')

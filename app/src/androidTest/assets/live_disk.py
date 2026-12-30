"""Disk checks run by the independent Linux terminal in the disposable fixture."""
import base64
import hashlib
import os
import stat


def reserve(root, owner):
    if root.parent.resolve(strict=True) != root.parent:
        raise ValueError()
    root.mkdir(mode=0o700)
    try:
        with (root / '.owner').open('xb') as marker:
            marker.write(owner)
    except Exception:
        root.rmdir()
        raise


def owned(root, owner):
    marker = root / '.owner'
    if (root.resolve(strict=True) != root or not stat.S_ISREG(marker.lstat().st_mode)
            or marker.stat().st_size != len(owner) or marker.read_bytes() != owner):
        raise ValueError()
    return marker


def cleanup(root, owner, files, probe_required):
    try:
        root.lstat()
    except FileNotFoundError:
        return
    marker = owned(root, owner)
    if any(p.parent != root for p in files):
        raise ValueError()
    for path in files[:-1] if probe_required else files:
        path.unlink(missing_ok=True)
    if probe_required:
        # Exercise the leftover detector with the quoted Unicode name.
        probe = files[-1]
        if set(root.iterdir()) != {marker, probe}:
            raise ValueError()
        probe.unlink()
    if set(root.iterdir()) != {marker}:
        raise ValueError()
    marker.unlink()
    root.rmdir()
    if os.path.lexists(root):
        raise ValueError()


def inspect_file(path, target, size, digest=None, after=False):
    """Report one bounded observation. A missing file is allowed only after interruption."""
    try:
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode):
            return target, 'type', 'none', 'unknown'
        if info.st_size > size:
            return target, 'long', min(info.st_size, 49160), 'unknown'
        data = path.read_bytes()
    except FileNotFoundError:
        return target, 'absent' if after and target == 'partial' else 'missing', 'none', 'unknown'
    except OSError:
        return target, 'io', 'none', 'unknown'
    if len(data) != info.st_size:
        return target, 'changed', info.st_size, 'unknown'
    if digest is not None:
        if len(data) != size:
            return target, 'short', len(data), 'unknown'
        matches = hashlib.sha256(data).digest() == base64.b64decode(digest)
        return target, 'ok' if matches else 'digest', len(data), 'unknown'
    # Same deterministic payload as the Android content URI. Validate every visible byte.
    matches = data == bytes(i % 251 for i in range(len(data)))
    if not matches:
        return target, 'content', len(data), 'mismatch'
    if len(data) < 16380:
        return target, 'short', len(data), 'match' if data else 'unknown'
    return target, 'ok', len(data), 'match'


def verify(checks):
    for check in checks:
        result = inspect_file(*check)
        if result[1] != 'ok':
            break
    print('MC_DISK', *result)

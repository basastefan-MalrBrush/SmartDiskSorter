"""Full dry-run + execute cycles on temporary 'disks'."""

from __future__ import annotations

import os
from pathlib import Path

from smartdisksorter.config import META_DIR_NAME, MiB
from smartdisksorter.core.executor import Executor
from smartdisksorter.core.planner import Planner
from smartdisksorter.core.store import MetadataStore
from smartdisksorter.models import ActionType

from .conftest import make_disk, write_bytes, write_mp4


def _plan(settings, disks, staging=None):
    return Planner(settings).plan(list(disks), staging, refresh_usage=False)


def _files(root: Path) -> set[str]:
    return {
        p.relative_to(root).as_posix() for p in root.rglob("*")
        if p.is_file() and META_DIR_NAME not in p.parts
    }


def test_dry_run_changes_nothing(settings, two_disks):
    big, small = two_disks
    write_bytes(small.mount / "notes.txt", b"hello")
    write_mp4(big.mount / "clip.mp4", 1000)
    before = _files(big.mount) | _files(small.mount)
    plan = _plan(settings, two_disks)
    assert plan.actions
    assert (_files(big.mount) | _files(small.mount)) == before


def test_large_to_large_small_to_small_and_incremental(settings, two_disks):
    big, small = two_disks
    write_mp4(small.mount / "Holiday" / "a.mp4", 3 * MiB)
    write_mp4(small.mount / "Holiday" / "b.mp4", 3 * MiB)
    write_mp4(small.mount / "Holiday" / "c.mp4", 3 * MiB)
    write_bytes(big.mount / "readme.txt", b"tiny text file")
    plan = _plan(settings, two_disks)
    by_name = {a.item.name: a for a in plan.actions}
    assert by_name["a.mp4"].dst_disk == big.mount
    assert by_name["a.mp4"].dst_rel == "SmartSorted/Video/Projects/Holiday/a.mp4"
    assert by_name["readme.txt"].dst_disk == small.mount

    result = Executor(settings).execute(plan)
    assert not result.failed and result.done == 4
    assert (big.mount / "SmartSorted/Video/Projects/Holiday/b.mp4").is_file()
    assert not (small.mount / "Holiday").exists()  # empty folder cleaned up

    # Second run: everything is already processed -> nothing to do.
    again = _plan(settings, two_disks)
    assert not again.actions
    assert all(s.reason.startswith("already processed") for s in again.skipped)

    # A new file is the only thing analysed.
    write_bytes(big.mount / "new.txt", b"new")
    third = _plan(settings, two_disks)
    assert [a.item.name for a in third.actions] == ["new.txt"]


def test_duplicates_go_to_todelete_never_overwrite(settings, two_disks):
    big, small = two_disks
    data = os.urandom(5000)
    write_bytes(big.mount / "photo.jpg", b"\xff\xd8\xff" + data)
    write_bytes(small.mount / "copy" / "photo.jpg", b"\xff\xd8\xff" + data)
    plan = _plan(settings, two_disks)
    dups = plan.actions_of(ActionType.DUPLICATE)
    assert len(dups) == 1
    dup = dups[0]
    assert dup.dst_disk == dup.src_disk and dup.dst_rel.startswith("_ToDelete/Duplicates/")
    Executor(settings).execute(plan)
    assert (dup.src_disk / dup.dst_rel).is_file()


def test_name_clash_is_renamed(settings, tmp_path):
    disk = make_disk(tmp_path / "Solo", total=10 * MiB * 100)
    write_bytes(disk.mount / "a" / "report.pdf", b"%PDF-1.4 first")
    write_bytes(disk.mount / "b" / "report.pdf", b"%PDF-1.4 second")
    plan = _plan(settings, [disk])
    targets = sorted(a.dst_rel for a in plan.actions)
    assert targets == ["SmartSorted/Documents/PDF/report (2).pdf", "SmartSorted/Documents/PDF/report.pdf"]
    assert plan.conflicts
    Executor(settings).execute(plan)
    assert len(list((disk.mount / "SmartSorted/Documents/PDF").iterdir())) == 2


def test_file_changed_after_dry_run_is_skipped(settings, two_disks):
    big, small = two_disks
    f = write_bytes(small.mount / "doc.txt", b"version 1")
    plan = _plan(settings, two_disks)
    f.write_bytes(b"version 2 - longer")
    result = Executor(settings).execute(plan)
    assert result.skipped_changed and f.read_bytes() == b"version 2 - longer"


def test_bundles_and_sidecars_stay_intact(settings, tmp_path):
    disk = make_disk(tmp_path / "D", total=1 << 34)
    repo = disk.mount / "work" / "myrepo"
    write_bytes(repo / ".git" / "HEAD", b"ref: refs/heads/main")
    write_bytes(repo / "src" / "main.py", b"print('hi')")
    write_bytes(disk.mount / "cam" / "IMG_1.JPG", b"\xff\xd8\xff" + os.urandom(100))
    write_bytes(disk.mount / "cam" / "IMG_1.xmp", b"<x:xmpmeta/>")
    plan = _plan(settings, [disk])
    Executor(settings).execute(plan)
    assert (disk.mount / "SmartSorted/Code/Projects/myrepo/src/main.py").is_file()
    jpgs = list((disk.mount / "SmartSorted/Photo").rglob("IMG_1.*"))
    assert {p.suffix for p in jpgs} == {".JPG", ".xmp"} and jpgs[0].parent == jpgs[1].parent


def test_inventory_and_policy_written(settings, two_disks):
    big, small = two_disks
    write_bytes(small.mount / "a.txt", b"abc")
    Executor(settings).execute(_plan(settings, two_disks))
    for disk in two_disks:
        assert (disk.mount / META_DIR_NAME / "policy_version.txt").is_file()
    with MetadataStore(big.mount) as s1, MetadataStore(small.mount) as s2:
        rows = list(s1.iter_records()) + list(s2.iter_records())
    placed = [r for r in rows if r.status == "placed"]
    assert len(placed) == 1 and placed[0].hash and placed[0].category == "Documents"


def test_staging_breaks_space_deadlock(settings, tmp_path, monkeypatch):
    """A->B and B->A while both are 'full': the executor parks one file on staging."""
    a = make_disk(tmp_path / "A", total=1000 * MiB)
    b = make_disk(tmp_path / "B", total=100 * MiB)
    stage = make_disk(tmp_path / "Stage", total=1000 * MiB)
    write_mp4(b.mount / "big.mp4", 2 * MiB)            # should go to A
    write_bytes(a.mount / "small.txt", b"x" * 100)    # should go to B
    plan = _plan(settings, [a, b], stage)
    assert len(plan.actions_of(ActionType.MOVE_CROSS_DISK)) == 2

    # Simulate: nothing fits until big.mp4 has left B.
    def fake_space(self, mount, size):
        if mount == stage.mount:
            return True
        return not (b.mount / "big.mp4").exists()

    monkeypatch.setattr(Executor, "_has_space", fake_space)
    result = Executor(settings).execute(plan)
    assert not result.failed, result.failed
    assert len(list((a.mount / "SmartSorted/Video").rglob("big.mp4"))) == 1
    assert not (b.mount / "big.mp4").exists()
    assert len(list((b.mount / "SmartSorted").rglob("small.txt"))) == 1
    assert not list((stage.mount / ".sds-staging").rglob("*.mp4"))
    with MetadataStore(b.mount) as store:
        actions = [r[0] for r in store._conn.execute("SELECT action FROM history")]
    assert "park" in actions  # the deadlock was really resolved through staging



def test_source_changed_after_copy_is_not_deleted(settings, two_disks, monkeypatch):
    """Same-size edits with a restored mtime must not be lost after copying."""
    big, small = two_disks
    source = write_mp4(small.mount / "clip.mp4", 3 * MiB)
    plan = _plan(settings, two_disks)
    action = next(a for a in plan.actions if a.item.name == "clip.mp4")
    assert action.action is ActionType.MOVE_CROSS_DISK

    original_copy = Executor._copy

    def copy_then_mutate(self, src, dst_dir, kind, expected):
        temporary = original_copy(self, src, dst_dir, kind, expected)
        before = src.stat()
        current = src.read_bytes()
        changed = current[:-1] + bytes([current[-1] ^ 0x01])
        src.write_bytes(changed)
        os.utime(src, ns=(before.st_atime_ns, before.st_mtime_ns))
        return temporary

    monkeypatch.setattr(Executor, "_copy", copy_then_mutate)
    result = Executor(settings).execute(plan)

    assert source.is_file()
    assert source.read_bytes()[-1] != 0  # content is still present at the source
    assert result.skipped_changed
    assert not action.dst_abs.exists()

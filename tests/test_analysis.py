from datetime import datetime
from pathlib import Path

from smartdisksorter.analysis.extractors import date_from_filename, extract_mp4
from smartdisksorter.analysis.project import detect_project, is_generic_folder
from smartdisksorter.analysis.sniff import sniff
from smartdisksorter.core.structure import FolderRequest, choose_folders
from smartdisksorter.utils import numbered_name, safe_filename

from .conftest import write_mp4


def test_sniff_common_signatures():
    assert sniff(b"\xff\xd8\xff\xe0rest")[1] == "jpeg"
    assert sniff(b"%PDF-1.7")[1] == "pdf"
    assert sniff(b"\0\0\0\x18ftypqt  ")[1] == "mov"
    assert sniff(b"\0\0\0\x18ftypheic")[1] == "heic"
    assert sniff(b"RIFF\0\0\0\0WAVEfmt ")[1] == "wav"
    assert sniff(b"hello world\n")[1] == "text"
    assert sniff(b"")[1] == "empty"


def test_project_detection_skips_generic_names():
    assert detect_project("Dance Show 2024/Footage/A001/clip.mov") == "Dance Show 2024"
    assert detect_project("DCIM/100CANON/IMG_1.JPG") is None
    assert detect_project("Users/stefan/Desktop/x.jpg") is None
    assert detect_project("photo.jpg") is None
    assert is_generic_folder("2024-05") and is_generic_folder("May 2024")
    assert not is_generic_folder("Wedding Ana")


def test_filename_dates():
    assert date_from_filename("IMG_20240512_101500.jpg") == datetime(2024, 5, 12)
    assert date_from_filename("2023-08-01 party.mov") == datetime(2023, 8, 1)
    assert date_from_filename("invoice_123.pdf") is None


def test_mp4_creation_date(tmp_path: Path):
    path = tmp_path / "x.mp4"
    write_mp4(path, 100)
    meta = extract_mp4(path)
    assert meta["captured"].year == 2023 and meta["duration_s"] == 5.0


def test_structure_collapses_small_and_splits_large():
    reqs = [FolderRequest(f"p{i}", "d", ["Photo/2024/Trip", "Photo/2024"], "2024-05") for i in range(2)]
    chosen = choose_folders(reqs, lambda d, f: False, min_items=3, max_items=100)
    assert set(chosen.values()) == {"Photo/2024"}  # 2 < 3 -> no "Trip" folder
    reqs = [FolderRequest(f"q{i}", "d", ["Photo/2024"], f"2024-{i % 12 + 1:02d}") for i in range(20)]
    chosen = choose_folders(reqs, lambda d, f: False, min_items=3, max_items=10)
    assert all(v.startswith("Photo/2024/2024-") for v in chosen.values())


def test_existing_folder_is_reused_even_for_one_item():
    reqs = [FolderRequest("a", "d", ["Photo/2024/Trip", "Photo/2024"])]
    chosen = choose_folders(reqs, lambda d, f: f == "Photo/2024/Trip", min_items=3)
    assert chosen["a"] == "Photo/2024/Trip"


def test_name_helpers():
    assert numbered_name("a.tar.gz", 2) == "a (2).tar.gz"
    assert safe_filename('bad:name?.jpg') == "bad_name_.jpg"

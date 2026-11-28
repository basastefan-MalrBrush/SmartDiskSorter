from smartdisksorter.core.allocator import INFINITY, AllocUnit, DiskCapacity, allocate, compute_bands


def disks():
    return [DiskCapacity("big", 4000, 4000, 0), DiskCapacity("small", 1000, 1000, 0)]


def test_bands_put_large_files_on_large_disk():
    sizes = [500, 400, 300, 10, 5, 1]
    bands = compute_bands(sizes, disks())
    assert bands["big"][1] == INFINITY and bands["small"][0] == 0
    assert bands["big"][0] == bands["small"][1]
    assert bands["big"][0] > 10  # small files are below the threshold


def test_single_huge_file_goes_to_largest_disk():
    bands = compute_bands([900], disks())
    assert bands["big"][0] <= 900 < bands["big"][1]


def test_allocation_moves_by_size_and_respects_hysteresis():
    units = [
        AllocUnit("huge", 500, "small"),
        AllocUnit("tiny", 1, "big"),
        AllocUnit("mid", 300, "big"),
    ]
    result = allocate(units, disks(), [u.size for u in units], hysteresis=0.0)
    assert result.assignment["huge"] == "big"
    assert result.assignment["tiny"] == "small"


def test_capacity_fallback_when_preferred_disk_is_full():
    full_big = [DiskCapacity("big", 4000, 0, 0), DiskCapacity("small", 1000, 1000, 0)]
    units = [AllocUnit("a", 800, "small"), AllocUnit("b", 10, "small")]
    result = allocate(units, full_big, [800, 10])
    # big disk has 0 free and nothing to lift off -> everything stays on small
    assert set(result.assignment.values()) == {"small"}


def test_unplaceable_unit_stays_on_current_disk():
    tiny = [DiskCapacity("x", 100, 10, 0), DiskCapacity("y", 50, 5, 0)]
    # z is bigger than x's free space: it can only stay where it already is.
    result = allocate([AllocUnit("z", 1000, "y")], tiny, [1000])
    assert result.assignment["z"] == "y"

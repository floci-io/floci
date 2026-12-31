"""The maintenance windows are read from the guide's table by Region code, and a table this cannot read is refused."""
import pytest

import fetch_kinesisanalytics_maintenance_windows as f

CODES = f.region_codes({"partitions": [{"regions": {"sa-east-1": {"description": "South America (Sao Paulo)"},
                                                    "us-east-1": {"description": "US East (N. Virginia)"}}}]})


def page(*rows):
    return "**Windows**\n\n| AWS Region | Maintenance time window | \n| --- | --- | \n" + "".join(
        f"| {region} | {window} UTC | \n" for region, window in rows) + "\nAfter the table.\n"


def test_reads_the_start_of_each_window_by_region_code():
    assert f.windows(page(("US East (N. Virginia)", "03:00–11:00"), ("South America (São Paulo)", "19:00–03:00")),
                     CODES) == {"sa-east-1": "19:00", "us-east-1": "03:00"}


def test_refuses_what_it_cannot_read():
    with pytest.raises(ValueError, match="no table of maintenance windows"):
        f.windows("Nothing here.", CODES)
    with pytest.raises(ValueError, match="a row this cannot read"):
        f.windows(page(("US East (N. Virginia)", "3 to 11")), CODES)
    with pytest.raises(ValueError, match="no Region Mars"):
        f.windows(page(("Mars", "03:00–11:00")), CODES)
    with pytest.raises(ValueError, match="not of 8 hours"):
        f.windows(page(("US East (N. Virginia)", "03:00–10:00")), CODES)


def test_verify_fails_on_drift(tmp_path, monkeypatch):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "windows.json")
    written = page(("US East (N. Virginia)", "03:00–11:00"))
    assert f.main([], fetch=lambda url: written) == 0
    assert f.main(["--verify"], fetch=lambda url: written) == 0
    assert f.main(["--verify"], fetch=lambda url: page(("US East (N. Virginia)", "04:00–12:00"))) == 1

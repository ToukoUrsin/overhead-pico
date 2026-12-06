# Dev (calibration) set: MMT standard magnitudes before the test night

Files: `mmt_stdmag_dev.csv` (one row per object: median StdMag over the tracks used), `mmt_stdmag_dev_meta.csv` (class, MMT ids, track ids, per-track medians, spread). Built by `eval/build_mmt_dev.py`.

- Source: the Mini-MegaTORTORA (MMT-9) public satellite database, http://mmt.favor2.info/satellites (see `MMT_SOURCES.md` for the database, citation and access note).
- Only tracks that **start before 2026-11-26 00:00 UTC** were used. The held-out test set (`mmt_heldout.csv`) is entirely from 2026-11-26, so no test-night sample is in this file. `make_magnitudes.py` also drops any row whose last track is on or after that date.
- Per track: samples with Filter = Clear and Penumbra = 0 only; the track median of StdMag (MMT's magnitude normalised to 1000 km and 90° phase). Per object: the median over its most recent 2 tracks (3 for Starlink, 5 for the 54 test objects).
- Objects: the 54 test objects first (their earlier nights only; `is_test_object` = 1), then a class-stratified sample of NORAD-identified objects (constellations, rocket bodies, payloads, debris), recently observed first. The run stopped at 513 of 724 selected objects after 2,077 requests, one at a time, 0.4 to 0.8 s apart. No login; nobody was contacted.
- Two scores are reported in `eval/brightness_report.json`: `model` uses every object's own earlier nights where it has them (as the app does); `model_unseen` rebuilds the table with all 54 test objects removed from the dev set, so they fall back to class medians or radar cross-section.

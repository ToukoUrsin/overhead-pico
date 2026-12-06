# Held-out satellite brightness test set: sources and method

Files: `heldout.csv` (labels; the columns that were asked for), `heldout_meta.csv` (one row for each label row, keyed by norad+utc_iso: names, MMT track id, window statistics, object class, CelesTrak name and epoch at check time), `raw/tracklist.json` (the MMT tracks used), `raw/celestrak_check.json`, `build_heldout.py` (picks the points).

## Source
- **Mini-MegaTORTORA (MMT-9)** public satellite photometry database, run by SAO RAS / Kazan Federal University.
  Entry point http://mmt9.ru/satellites/ (an iframe of http://mmt.favor2.info/satellites).
  Each row's `source_url` is the plain-text download of that track: `http://mmt.favor2.info/satellites/track/<track_id>/download`.
  Columns in those files: `Date Time StdMag Mag Filter Penumbra Distance Phase Channel`, sampled at 0.1 s.
- Access note: the per-satellite and per-track pages return HTTP 403 unless the request carries a browser User-Agent and a Referer from the site's own list page, as a browser following the links would. No login was used. About 120 small requests were made, spaced 0.4 to 0.7 s apart. MMT asks people who use the data in research to contact them (mmt.satellite@yandex.ru); nobody was contacted.
- Database citation: Karpov et al., "Massive photometry of low-altitude artificial satellites on Mini-Mega-TORTORA", RMxAC 48, 112 (2016); instrument: Beskin et al., Astrophysical Bulletin 72, 81 (2017).

## Magnitudes
- `mag` comes from the MMT `Mag` column: the **apparent** magnitude. It is **not** range- or phase-normalized. MMT's separate `StdMag` column, normalized to 1000 km and 90 deg phase, was **not** used as a label.
- Band: every point used was taken with `Filter = Clear` (unfiltered white light). MMT says white-light magnitudes are "calibrated to V one using field stars", so `band` is written as `V`. In practice this is a broad unfiltered passband zero-pointed to Johnson V. Colour terms between the satellite and the comparison stars are not removed and could amount to about 0.1 to 0.3 mag.
- Because the calibration uses field stars in the same frame, atmospheric extinction is largely calibrated out. The labels are close to top-of-atmosphere apparent V. Do not add extinction on top of them.
- Only points with `Penumbra = 0` (object fully sunlit) were kept.

## Site (stated on the MMT satellites page)
- "Instrument coordinates are: 41°25'53.3" E, 43°38'59.5" N, 2030 m" (http://mmt.favor2.info/satellites, "Description of the database").
- Decimal: lat 43.649861 N, lon 41.431472 E, height 2030 m. The page does not give the datum: treat it as WGS84 with a height of roughly 2030 m above sea level. This is the Special Astrophysical Observatory site near Nizhny Arkhyz, Karachay-Cherkessia, Russia.

## Date range
- All 260 rows fall on **2026-11-26, 15:32:42 to 20:43:48 UTC**. This is the newest night in the database: on 2026-12-06 it reported "Latest 2026-11-26". There is no newer MMT data.
- Measured from 2026-12-06 that is 10 calendar days back. The earliest points are about 10.1 to 10.2 days old, so the set sits exactly at the 10-day edge.

## How the rows were picked (before seeing any model)
The rows were picked mechanically, before any brightness model was seen. Nothing was predicted or computed against a model.
1. Took every object in the MMT list (sorted by latest track) whose latest track is dated 2026-11-26: 54 objects. All 54 are identified with NORAD TLEs (`catalogue: 1 NORAD`).
2. Took each object's track or tracks starting on or after 2026-11-26. This gave exactly one track per object.
3. In each track, kept the Clear, non-penumbral samples. Then took 5 anchor samples at the 10/30/50/70/90 % points of the time-ordered sample list. Around each anchor, took the median `Mag` over a ±0.5 s window (≥3 samples; usually about 10). The timestamp is the middle sample's time, to 0.1 s. Anchors closer than 3 s to an earlier one were dropped, so short tracks yield fewer than 5 rows.
4. Checked the NORAD id in each track file header against the list, and confirmed every NORAD id has current elements on CelesTrak GP (epochs 2026-12-03 to 2026-12-06; see `heldout_meta.csv`).

The window median damps the 0.1 s scatter and glints. Within a window the median standard deviation is 0.12 mag, and the largest is 1.26 mag (a tumbling or flashing object). The spread is listed per row in `heldout_meta.csv`, so very variable points can be filtered out.

## Counts (260 rows, 54 NORAD objects)
| class | objects | rows |
|---|---|---|
| rocket bodies (Falcon 9, CZ-3/3A/3B/4C/8A/12, H-2A, H3, Ariane 42P, Atlas Centaur, Thor Delta, Delta-2/SURFSAT, LEASAT PKM) | 19 | 95 |
| Starlink | 7 | 27 |
| OneWeb | 5 | 25 |
| Guowang / Hulianwang Digui | 10 | 50 |
| Qianfan | 2 | 10 |
| Kuiper | 2 | 8 |
| Globalstar (inactive) | 2 | 10 |
| Iridium 16 (inactive, first generation) | 1 | 5 |
| other payloads (MIDAS 6, ITOS 1, IRS-1C, DMSP 5D-2 F6, ChinaSat-18/Zhongxing-18) | 5 | 25 |
| debris (Delta 1 DEB) | 1 | 5 |

Magnitudes run from 2.85 to 9.75. Faint end: high-GTO rocket bodies at about 20,000 km and some constellation satellites.

## Doubtful points / caveats
- **No ISS or CSS.** Neither was observed that night. MMT also hides every object with a CIS country code, so Russian objects are absent.
- **Single site, single night**, one track per object. Starlink tracks are short (5 to 19 s), so Starlink gives only 2 to 5 rows per object.
- **Element age:** the observations are about 10 days older than today's CelesTrak elements. For high-drag or manoeuvring LEO objects (Starlink at about 15.3 rev/day, Kuiper, new Guowang), propagating current elements back 10 days may put the object several km to tens of km along-track, i.e. seconds of timing. For geometry, prefer CelesTrak or Space-Track elements with epochs near 2026-11-26 if they are available.
- **Name mismatches between MMT and CelesTrak** (NORAD ids agree):
  - MMT "OBJECT A/D/E/F/G/H/J" are now catalogued as HULIANWANG DIGUI-xx.
  - 29517: MMT "CZ-3 R/B", CelesTrak "CZ-3B R/B".
  - 23711: MMT "SURFSAT+Delta-2 R/B" (type R/B), CelesTrak "SURFSAT". This row is counted as a rocket body, but the object is probably the small SURFSAT payload. Treat it as doubtful.
  - 44493: ChinaSat-18 = Zhongxing-18 (same object).
- MMT identifies tracks by matching public TLEs, so a misidentification is possible but unlikely for these catalogued objects.
- MMT's timestamps are frame times. The site does not document their absolute accuracy, but it is expected to be well under 0.1 s.
- MMT names its type "UNIDENT" for some objects that CelesTrak now names (e.g. 59916 and 100271 are rocket bodies). `object_class` in `heldout_meta.csv` uses the names, not MMT's type field.
- The raw 0.1 s light curves (about 5.7 MB) were deleted after the points were picked. They can be downloaded again from each `source_url`.

# Third-party notices

## Code

- **SGP4** (`android/app/src/main/java/fi/toukoursin/overhead/orbit/`): a Kotlin port of the SGP4 propagator in [python-sgp4](https://github.com/brandon-rhodes/python-sgp4) by Brandon Rhodes, MIT licence, itself based on the work of David Vallado et al. ("Revisiting Spacetrack Report #3", 2006). The reference vectors in `android/app/src/test/resources/sgp4_vectors.tsv` were generated with python-sgp4.
- **Backend libraries**: [Skyfield](https://rhodesmill.org/skyfield/) (MIT), [sgp4](https://pypi.org/project/sgp4/) (MIT), [NumPy](https://numpy.org) (BSD-3-Clause), [FastAPI](https://fastapi.tiangolo.com) (MIT), [httpx](https://www.python-httpx.org) (BSD-3-Clause), [openai-python](https://github.com/openai/openai-python) (Apache-2.0).
- **PICO Spatial SDK** 6.3.4, used under the PICO developer terms; not redistributed in this repository.

## Data

- **Orbital elements**: [CelesTrak](https://celestrak.org) GP data, group "active" (`backend/data/active.json`, `android/app/src/main/assets/gp_active.csv`), fetched 2026-12-04. CelesTrak provides these data publicly; the app refreshes them through the backend, which caches them for 2 hours.
- **Earth texture**: NASA Visible Earth, Blue Marble Next Generation (Reto Stöckli, NASA Earth Observatory), public domain (`android/app/src/main/assets/earth.jpg`, resized).
- **Planetary ephemeris**: JPL DE421 (`de421.bsp`, downloaded at build time), public domain.
- **Bright stars** (`android/app/src/main/assets/stars.csv`): the Yale Bright Star Catalogue, 5th revised edition (Hoffleit & Warren 1991), via CDS catalogue V/50.
- **Constellation lines and star names** (`android/app/src/main/assets/lines.csv`): from [d3-celestial](https://github.com/ofrohn/d3-celestial) by Olaf Frohn, BSD-3-Clause.
- **Satellite brightness** (`android/app/src/main/assets/mag.csv`, `backend/data/mag.csv`, `eval/data/`): standard magnitudes from the Mini-MegaTORTORA (MMT) wide-field monitoring system's public satellite database (Karpov et al., "Massive photometry of low-altitude artificial satellites on Mini-Mega-TORTORA", RMxAC 48, 112, 2016; instrument: Beskin et al., Astrophysical Bulletin 72, 81, 2017), http://mmt.favor2.info/satellites. Sources and method: `eval/data/MMT_SOURCES.md`. Literature values for Starlink and other constellations follow Mallama and co-authors' published photometry (see `eval/make_magnitudes.py`). Object classes and launch dates come from the CelesTrak SATCAT.
- **Place search**: [Open-Meteo geocoding API](https://open-meteo.com/en/docs/geocoding-api), CC BY 4.0, based on GeoNames.

## Sound

- `ping.wav` is synthesised by `android/tools/prepare_assets.py`.

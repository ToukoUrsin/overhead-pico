# Overhead

Every satellite above you, in your room. A mixed-reality app for PICO, built with the PICO Spatial SDK (Kotlin).

**New in v2.0.0: Sky Ceiling.** PICO scene understanding finds your ceiling and walls, and Overhead opens them onto the real sky above you: 1,627 bright stars with constellation lines, and every sunlit satellite where its true direction from your head meets the ceiling. Ask for a pass and it is drawn across the ceiling; replay it and the station crosses overhead. Look at it and its tag says whether your eye could see it, from a brightness model tested on real telescope measurements.

- A globe of every active satellite in the CelesTrak catalogue (about 17,000 objects) sits in front of you, propagated on the device with a Kotlin port of SGP4.
- Ask a question ("When can I see the ISS from here?"). An AI agent answers using real orbital tools (catalogue search, SGP4 state, Skyfield pass prediction, what is overhead, geocoding), and its tool calls drive the scene: it selects satellites, filters groups, moves the clock and draws the pass.
- **Sky Ceiling (v2.0.0).** The app asks PICO scene understanding for the room's planes (in the emulator's livingroom preset it gets the CEILING, WALLs, TABLE, CURTAINs and more) and draws the sky on them: Yale Bright Star Catalogue stars down to magnitude 5 with constellation lines, sunlit satellites as bright dots and the rest as faint ones, each placed where its real direction from your head meets the ceiling (or a wall, for low ones). Positions come from the same on-device SGP4 run as the globe. A pass the agent finds is drawn across the ceiling with its highest point marked; "Turn around" points you at it, and replay moves the satellite along it. Looking at a dot names it; while a pass is drawn, the tag follows that satellite and says "Sunlit, about mag −2.5: you could see it" or why you could not. "Set north from a wall" lines the sky up with a detected wall.
- **v2.0.1** (7 Dec 2026): a place name means its best-known place ("Tokio" is Tokyo); a named geostationary satellite (Astra 19.2°E, GOES 16) answers with its fixed elevation and direction instead of a pass search; the pass drawn in the room is always the one the answer describes; "tonight" and "morning" are checked against each pass's local time; cubesat brightness as above; the ceiling caption reads upright from where you face.
- **v2.0.2 and v2.0.3** (7 Dec 2026): the ceiling opens onto the sky the first time you look up, with a soft edge; satellites leave short trails at ×60 and faster; the drawn pass runs smoothly from ceiling to wall; tap a satellite on the ceiling to ask the agent about it; the agent understands named dates (Christmas Eve), ambiguous place names and the poles, and gives Earth-shadow entry and exit per pass.
- **v2.0.4** (7 Dec 2026): look at a satellite on the ceiling and keep looking: after about a second it is picked (height, speed, whether your eye could see it now), and after a few seconds more, with a bar filling under its tag, the agent is asked "What is it? Can I see it right now?" and answers from the satellite's live position and brightness.
- **v2.0.5** (7 Dec 2026): look to ask, faster and heard: the pick comes after 0.8 s; a ring fills beside the name while a soft tone rises, a chime sends the question at 1.7 s, and the agent's answer lands on the satellite's own tag with a three-note bell. The tag is larger, and calls anything fainter than magnitude 4.5 faint, needing a dark sky. The sounds are made in code (`app/Sfx.kt`, same formulas in `eval/sfx.py`).
- **v2.0.6** (7 Dec 2026): a look-to-ask answer no longer moves the clock or draws a later pass over the sky you are looking at; the headset wakes the backend when a satellite is picked, so the answer comes sooner. Backend: when CelesTrak does not answer the server (it stopped answering Fly's Amsterdam hosts on 7 Dec), each satellite's current elements come from the public TLE mirrors (tle.ivanstanojevic.me, SatNOGS) instead, and the agent goes straight to the selected satellite for "Can I see it right now?".
- **v2.0.7** (7 Dec 2026): bigger, easier-to-read satellite tags on the ceiling; the headset keeps the agent backend awake while the app runs (no 10 s cold start under a question); the release no longer requests android.permission.DUMP (it came in from a library). Agent: "when did it last pass" searches the past (look_back) and answers in the past tense; a satellite with only low passes is "no pass above 10°", not "never rises".
- **Naked-eye visible** (v2.0.0) means: at some point of the pass the satellite is sunlit, the observer's Sun is below −6°, and its estimated magnitude is brighter than the eye's limit for that sky (5.5 once the Sun is 12° down, 4.0 in nautical twilight). The magnitude is m = m1000 + 5 log10(range / 1000 km) − 2.5 log10 F(phase), F = (π − a) cos a + sin a. m1000 comes, in order, from the object's own Mini-MegaTORTORA measurements taken before the test night, a class median fitted on those, published Starlink and OneWeb photometry (Mallama et al.), or the SATCAT radar cross-section; cubesat fleets (Lemur, Flock, SpaceBEE, Astrocast) and unnamed rideshare objects with no radar size get a 3U cubesat's 9.2 instead of the payload median. Near the horizon the atmosphere dims it further (Kasten–Young air mass, 0.25 mag per air mass, zero at the zenith), and nothing below 5° counts as visible. The limits assume a dark site: city light hides the faintest, so the agent calls anything fainter than magnitude 4.5 faint and says it needs a dark sky. When nothing is bright enough, the agent says so and how many sunlit satellites are up but too faint. (v1.2 used a geometric rule: sunlit, dark sky and closer than 2,000 km.)
- The pass is drawn as an arc on a sky dome around you with rise, highest point and set labels, and a spatial sound plays along it on replay. Face north and tap "Set north" to line the arc up with the real sky. The headset recomputes the pass with its own SGP4 and pass finder, from the same orbital elements the agent used, and shows how far apart the two answers are.

Website and live agent demo: https://hk-pico-space-program.fly.dev

Demo video (85 s, real capture from the PICO emulator; opens with a live look-to-ask take on v2.0.7): https://youtu.be/5PvMntJJxwI

Built by Touko Ursin with AI coding agents (Claude Opus).

## Try it in the PICO emulator

1. Install the official PICO emulator 6.3, pick a room with a ceiling (`pico-cli emulator config set background livingroom_night`) and start it.
2. Download `overhead-v2.0.7.apk` from the [v2.0.7 release](https://github.com/ToukoUrsin/overhead-pico/releases/tag/v2.0.7). (The version first submitted, v1.2.0, stays at its own release.)
3. Install and launch it:
   ```
   pico-cli app install overhead-v2.0.7.apk
   pico-cli app launch fi.toukoursin.overhead
   ```
   (`adb install overhead-v2.0.7.apk` works too.)
4. The globe and panels appear in front of you; look up and the ceiling shows the sky over the observer right now. Tap "When can I see the ISS from here?" in the left panel. The answer, the agent's tool calls and the selected satellite appear in the panels; the next naked-eye pass is drawn on the sky around you, and an arrow above the globe says which way to turn to find it.
5. Other things to try: "When does the ISS go right over Seattle where I can see it?" (then "Turn around", look up and tap "Replay pass"), "What can I see by eye right now?", "Show me every GPS satellite", "What is overhead right now?", "Fast-forward 90 minutes", the time pills (−1 h, Now, +1 h, ×60, ×600), tapping a pass in the right panel, "Replay pass", "Set north", and tapping a highlighted satellite on the globe. "On my table" asks for spatial-data permission and seats the globe on a detected table (the emulator's livingroom rooms have a coffee table).

The app needs internet for the agent and for a fresh catalogue. It takes the catalogue from the backend; when the backend only has its snapshot, the headset downloads CelesTrak's catalogue itself and keeps it for 2 hours. Without internet, the globe still works from the catalogue snapshot bundled in the APK. The "Checked on this headset" panel says how old the orbits are. The observer defaults to Helsinki; ask "Show me the sky over Tokyo" to move it. North is the direction you faced when the app started (the headset has no compass); face true north and tap "Set north" on the pass card to align the sky.

## How it is built

- `android/`: the PICO app (Spatial SDK 6.3.4, Kotlin, Compose spatial panels).
  - `orbit/`: SGP4 (Kotlin port of python-sgp4), sidereal time, pass finder, catalogue parsers (the backend's CSV and CelesTrak's own CSV).
  - `scene/`: textured Earth, a point cloud of all satellites updated twice a second, orbit lines, the sky dome and pass arc.
  - `content/OverheadStage.kt` and `ui/Panels.kt`: the spatial layout, panels, gestures and the agent actions.
- `backend/`: FastAPI service on Fly.io. It caches the CelesTrak GP catalogue (2 h, respecting CelesTrak's update cadence; a freshly restarted machine that CelesTrak turns away within the same cycle serves the bundled snapshot and fetches current elements for each satellite the agent works with before answering; `/api/health` says which), runs the agent loop with Skyfield and python-sgp4 tools, and serves the website. The LLM key stays on the server.
- `eval/`: the measurements below. `eval/brightness_eval.py` scores the brightness model; `eval/data/MMT_SOURCES.md` says where every test magnitude came from and how the rows were picked.

### Build

Android (JDK 17, Android SDK 35):
```
cd android
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # Kotlin SGP4 vs python-sgp4 vectors; pass finder vs Skyfield passes; CelesTrak CSV parser
```
`android/build.sh` installs the JDK and SDK on a bare Linux machine and runs the same tasks. `android/tools/prepare_assets.py` rebuilds the bundled catalogue, Earth texture and sound.

Backend (Python 3.12):
```
cd backend
pip install -r requirements.txt
curl -sSLO https://ssd.jpl.nasa.gov/ftp/eph/planets/bsp/de421.bsp
RELAY_TOKEN=... RELAY_BASE_URL=https://your-openai-compatible-endpoint/v1 AGENT_MODEL=... uvicorn app:app --port 8080
```
`OVERHEAD_OFFLINE=1` uses the bundled catalogue snapshot instead of fetching CelesTrak.

## Measured

From `numbers.json` (see `eval/`):

- On-device SGP4 vs the python-sgp4 reference: largest position difference 35 µm over 17,071 test points from 283 satellites.
- On-device pass finder vs Skyfield: 2,828 of 2,831 reference passes matched (none missed that peak above 1°), rise time median 0.02 s, largest 0.28 s, over 40 satellites and 6 cities for 2 days (`android/tools/gen_pass_vectors.py`, `PassesReferenceTest`). Its "sunlit in a dark sky" flag agrees with Skyfield's on all 2,828 matched passes; 444 of them are sunlit but estimated too faint to see, so v2.0.0's "visible" (which adds brightness) differs from the plain geometric flag on exactly those.
- Agent pass rise times vs a separate Skyfield run: median 0.28 s, largest 0.41 s, over 10 questions (ISS, Tianhe and Hubble over Helsinki, Tokyo, New York and Sydney). The agent's own pass tool is Skyfield, so this measures that the agent reports its tools' numbers faithfully instead of inventing them; the baseline below shows what happens without tools.
- The same model without tools, told to give its best single estimate: a rise time for 7 of the 10 questions, off by a median 4.4 h (264 min), none within 5 min. Asked plainly without tools it gave a time in 1 of 40 tries over 4 runs (all runs are kept in numbers.json).

- Brightness (v2.0.0), on a held-out test set: 260 apparent magnitudes of 54 objects measured by the Mini-MegaTORTORA camera on 26 Nov 2026, picked mechanically before any model was run, from a night the model's measured values do not include. Mean absolute error 0.51 mag, against 1.40 mag for the strongest one-number baseline (one m1000 for every object, fitted on the test set itself). The naked-eye call (brighter than 5.5) is right for 92.7% of rows, against 69.2% for always answering "not visible" (180 of 260 rows are too faint), 68.5% for v1.2's 2,000 km rule (82 false "visible" calls, now 7) and 63.5% for the flat baseline. 95% bootstrap intervals over the test objects: error gain over flat 0.61 to 1.18 mag; accuracy gain over v1.2 12.1 to 37.1 points. With every test object's own measurements removed (objects it has never measured): 0.73 mag, eye call right 95%. Satellites only (rocket bodies and debris left out, flat baseline refitted on that subset): 160 rows of 34 objects, 0.56 mag against 1.29, eye call right 90% against 56% for v1.2, 95% intervals of the gains 0.45 to 1.00 mag and 16 to 51 points. The measured magnitudes are compared without the extinction term the app adds near the horizon. Limits: one site, one night; the test set has no ISS or Tiangong (their brightness comes from MMT's all-time ISS median and a literature value).
- Open questions: a separate AI agent that saw only the task brief wrote 30 questions of its own (other cities, languages, coordinates, Starlink trains, geostationary dishes, "tonight") and checked the live agent's answers against Skyfield: 27 of 30 right (`eval/open_questions.json`, failures included); 8 of the 27 are correct refusals of things it cannot track (Voyager, a Mars rover, the Moon, JWST, a phone...), so 19 of 22 sky questions. A second fresh agent, on 7 Dec against v2.0.7, wrote 30 new questions: 28 of 30 right (`eval/open_questions_2.json`; 7 of its questions are near-repeats of the first set); its two failures are fixed in the backend. On 8 Dec both sets were asked again after more backend fixes: 56 of 60 (`eval/open_questions_rerun_2026-12-08.json`).
- Agent answer time, 8 Dec (`eval/latency.json`): median about 5 to 6 s; slow model replies put the 95th percentile at 24 to 33 s for questions asked one after another. Several people asking at once queue behind a shared model rate limit (30 calls a minute): one run of 5 at once took 5 to 6 s each, but a judge sending several at once saw 16 to 53 s.

Rerun the brightness test from a fresh clone: `pip install -r backend/requirements.txt`, then `python3 eval/brightness_eval.py` writes `eval/brightness_report.json` (0.507 mag and 92.7%, checked from a fresh clone of this repo on a clean machine). `eval/run_brightness.sh` also rebuilds the magnitude tables from their sources first (needs network). The agent pass-time test is `eval/measure_agent.py` (run from `backend/`; it needs a key for the model).

## AI use

- In the app: the agent runs a tool-calling loop on an OpenAI-compatible model (gpt-6-luna). It may only state numbers its tools returned; every step is shown in plain words in the "How the agent found it" panel.
- Building it: the code, assets pipeline, tests and website were written by Touko Ursin with AI coding agents (Claude). The agents also drove the PICO emulator through pico-cli (install, camera moves, screen recordings) to check every build, and a separate agent that saw only the task brief wrote the open-question test.

## Licence

MIT, see [LICENSE](LICENSE). Third-party data and code: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

# Overhead

Every satellite above you, in your room. A mixed-reality app for PICO, built with the PICO Spatial SDK (Kotlin).

- A globe of every active satellite in the CelesTrak catalogue (about 17,000 objects) sits in front of you, propagated on the device with a Kotlin port of SGP4.
- Ask a question ("When can I see the ISS from here?"). An AI agent answers using real orbital tools (catalogue search, SGP4 state, Skyfield pass prediction, what is overhead, geocoding), and its tool calls drive the scene: it selects satellites, filters groups, moves the clock and draws the pass.
- "Naked-eye visible" means the satellite is sunlit while the observer's sky is dark (Sun below −6°) and it is within 2,000 km at its highest point; farther satellites (navigation, geostationary) are marked as too faint to see without a telescope. This is a geometric test, not a brightness model.
- The pass is drawn as an arc on a sky dome around you with rise, highest point and set labels, and a spatial sound plays along it on replay. Face north and tap "Set north" to line the arc up with the real sky. The headset recomputes the pass with its own SGP4 and pass finder, from the same orbital elements the agent used, and shows how far apart the two answers are.

Website and live agent demo: https://hk-pico-space-program.fly.dev

Demo video (88 s, real capture from the PICO emulator): https://youtu.be/fe2vN03_CD0

Built by Touko Ursin with AI agents (Claude).

## Try it in the PICO emulator

1. Install the official PICO emulator 6.3 and start it.
2. Download `overhead-v1.2.0.apk` from the [latest release](https://github.com/ToukoUrsin/overhead-pico/releases/latest).
3. Install and launch it:
   ```
   pico-cli app install overhead-v1.2.0.apk
   pico-cli app launch fi.toukoursin.overhead
   ```
   (`adb install overhead-v1.2.0.apk` works too.)
4. The globe and panels appear in front of you. Tap "When can I see the ISS from here?" in the left panel. The answer, the agent's tool calls and the selected satellite appear in the panels; the next naked-eye pass is drawn on the sky around you, and an arrow above the globe says which way to turn to find it.
5. Other things to try: "Show me every GPS satellite", "What is overhead right now?", "Fast-forward 90 minutes", the time pills (−1 h, Now, +1 h, ×60, ×600), tapping a pass in the right panel, "Replay pass", "Set north", and tapping a highlighted satellite on the globe. "On my table" asks for spatial-data permission and seats the globe on a detected table (on a headset; the emulator has no tables).

The app needs internet for the agent and for a fresh catalogue. It takes the catalogue from the backend; when the backend only has its snapshot, the headset downloads CelesTrak's catalogue itself and keeps it for 2 hours. Without internet, the globe still works from the catalogue snapshot bundled in the APK. The "Checked on this headset" panel says how old the orbits are. The observer defaults to Helsinki; ask "Show me the sky over Tokyo" to move it. North is the direction you faced when the app started (the headset has no compass); face true north and tap "Set north" on the pass card to align the sky.

## How it is built

- `android/`: the PICO app (Spatial SDK 6.3.4, Kotlin, Compose spatial panels).
  - `orbit/`: SGP4 (Kotlin port of python-sgp4), sidereal time, pass finder, catalogue parsers (the backend's CSV and CelesTrak's own CSV).
  - `scene/`: textured Earth, a point cloud of all satellites updated twice a second, orbit lines, the sky dome and pass arc.
  - `content/OverheadStage.kt` and `ui/Panels.kt`: the spatial layout, panels, gestures and the agent actions.
- `backend/`: FastAPI service on Fly.io. It caches the CelesTrak GP catalogue (2 h, respecting CelesTrak's update cadence; a freshly restarted machine that CelesTrak turns away within the same cycle serves the bundled snapshot and fetches current elements for each satellite the agent works with before answering; `/api/health` says which), runs the agent loop with Skyfield and python-sgp4 tools, and serves the website. The LLM key stays on the server.
- `eval/`: the measurements below.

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
- On-device pass finder vs Skyfield: 2,828 of 2,831 reference passes matched (none missed that peak above 1°), rise time median 0.02 s, largest 0.28 s, over 40 satellites and 6 cities for 2 days (`android/tools/gen_pass_vectors.py`, `PassesReferenceTest`).
- Agent pass rise times vs a separate Skyfield run: median 0.28 s, largest 0.41 s, over 10 questions (ISS, Tianhe and Hubble over Helsinki, Tokyo, New York and Sydney). The agent's own pass tool is Skyfield, so this measures that the agent reports its tools' numbers faithfully instead of inventing them; the baseline below shows what happens without tools.
- The same model without tools, told to give its best single estimate: a rise time for 7 of the 10 questions, off by a median 4.4 h (264 min), none within 5 min. Asked plainly without tools it gave a time in 1 of 40 tries over 4 runs (all runs are kept in numbers.json).

## AI use

- In the app: the agent runs a tool-calling loop on an OpenAI-compatible model (gpt-6-luna). It may only state numbers its tools returned; every step is shown in plain words in the "How the agent found it" panel.
- Building it: the code, assets pipeline, tests and website were written by Touko Ursin with AI coding agents (Claude).

## Licence

MIT, see [LICENSE](LICENSE). Third-party data and code: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

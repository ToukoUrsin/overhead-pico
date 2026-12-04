# Overhead

Every satellite above you, on your table. A mixed-reality app for PICO, built with the PICO Spatial SDK (Kotlin).

- A live globe of every active satellite in the CelesTrak catalogue (about 17,000 objects) sits in front of you, propagated on the headset with a Kotlin port of SGP4.
- Ask a question ("When can I see the ISS from here?"). An AI agent answers using real orbital tools (catalogue search, SGP4 state, Skyfield pass prediction, what is overhead, geocoding), and its tool calls drive the scene: it selects satellites, filters groups, moves the clock and draws the pass.
- The pass is drawn as an arc on a sky dome around you with rise, highest point and set labels, and a spatial sound plays along it on replay. The headset recomputes the pass itself and shows how far its answer is from the agent's.

Website and live agent demo: https://hk-pico-space-program.fly.dev

Built by Touko Ursin with AI agents (Claude).

## Try it in the PICO emulator

1. Install the official PICO emulator 6.3 and start it.
2. Download `overhead-v1.0.0.apk` from the [latest release](https://github.com/ToukoUrsin/overhead-pico/releases/latest).
3. Install and launch it:
   ```
   pico-cli app install overhead-v1.0.0.apk
   pico-cli app launch fi.toukoursin.overhead
   ```
   (`adb install overhead-v1.0.0.apk` works too.)
4. The globe and panels appear in front of you. Tap "When can I see the ISS from here?" in the left panel. The answer, the agent's tool calls and the selected satellite appear in the panels; turn around (the hint under the answer says which way) to see the pass drawn on the sky.
5. Other things to try: "Show me every GPS satellite", "What is overhead right now?", "Fast-forward 90 minutes", the time pills (−1 h, Now, +1 h, ×60, ×600), tapping a pass in the right panel, "Replay pass", and dragging the Earth to spin it. "On my table" asks for spatial-data permission and seats the globe on a detected table (on a headset; the emulator has no tables).

The app needs internet for the agent and for a fresh catalogue. Without it, the globe still works from the catalogue snapshot bundled in the APK. The observer defaults to Helsinki; ask "Show me the sky over Tokyo" to move it. North is the direction you faced when the app started (the headset has no compass).

## How it is built

- `android/`: the PICO app (Spatial SDK 6.3.4, Kotlin, Compose spatial panels).
  - `orbit/`: SGP4 (Kotlin port of python-sgp4), sidereal time, pass finder, catalogue parser.
  - `scene/`: textured Earth, a point cloud of all satellites updated twice a second, orbit lines, the sky dome and pass arc.
  - `content/OverheadStage.kt` and `ui/Panels.kt`: the spatial layout, panels, gestures and the agent actions.
- `backend/`: FastAPI service on Fly.io. It caches the CelesTrak GP catalogue (2 h, respecting CelesTrak's update cadence; a freshly restarted machine that CelesTrak turns away within the same cycle serves the bundled snapshot and fetches current elements for each satellite the agent works with), runs the agent loop with Skyfield and python-sgp4 tools, and serves the website. The LLM key stays on the server.
- `eval/`: the measurements below.

### Build

Android (JDK 17, Android SDK 35):
```
cd android
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # Kotlin SGP4 against python-sgp4 reference vectors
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
- Agent pass rise times vs Skyfield: median 0.28 s, largest 0.41 s, over 10 questions (ISS, Tianhe and Hubble over Helsinki, Tokyo, New York and Sydney).
- Without tools the same model gave a rise time in 1 of 20 tries (1 of 10, then 0 of 10 over 2 runs; all runs are kept in numbers.json).

## AI use

- In the app: the agent runs a tool-calling loop on an OpenAI-compatible model (gpt-6-luna). It may only state numbers its tools returned; every tool call is shown in the "What the agent did" panel.
- Building it: the code, assets pipeline, tests and website were written by Touko Ursin with AI coding agents (Claude).

## Licence

MIT, see [LICENSE](LICENSE). Third-party data and code: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

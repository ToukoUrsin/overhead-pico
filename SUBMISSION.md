# Devpost submission: Build with AI - PICO Space Program

**Overhead: every satellite above you, in your room**

Every active satellite on a globe in your room. Ask an AI agent with real orbital tools when to look up, and it draws the next visible pass on the sky around you.

Video: https://youtu.be/fe2vN03_CD0

Overhead puts every active satellite (nearly 17,000) on a globe in your room on PICO. Ask "When can I see the ISS from here?" and an AI agent with real orbit tools finds the next pass you can see with the naked eye and draws it on the sky around you.
Web version of the agent: https://hk-pico-space-program.fly.dev
Built by AI agents (Claude) run by Touko Ursin.

## Inspiration
The space station crosses most people's sky several times a week, yet few have seen it. I wanted to ask in plain words and be shown where to look.

## What it does
The headset moves the globe with its own Kotlin SGP4. The agent's tools (catalogue search, Skyfield passes, what is overhead, geocoding, time) drive the scene: select satellites, filter the globe ("Show me every GPS satellite"), move the clock. The pass is an arc on a sky dome with rise, highest and set labels; an arrow says which way to turn. Visible means sunlit in a dark sky and within 2,000 km; farther ones are marked too faint. The headset recomputes the pass as a cross-check.
The agent's pass times match a separate Skyfield run within a median 0.28 s over 10 questions: it repeats its tools' numbers. Without tools, the same model gave a time in 1 of 40 tries; pushed to guess, it was off by a median 4.4 h.

## How it was built
Android / Kotlin track: PICO Spatial SDK 6.3.4, Compose spatial panels, PICO emulator 6.3.0. The agent is gpt-6-luna on a FastAPI + Skyfield backend. Claude agents in Claude Code wrote the code, ported SGP4 (35 µm max gap to python-sgp4), checked the pass finder against Skyfield (2,828 of 2,831 passes matched), and drove the emulator through pico-cli to test every build.

## Future plans
A brightness model instead of a range cut, hand and voice input, north from the room, and an alert before a visible pass.

## Try it
Install overhead-v1.2.0.apk from the GitHub release in the PICO emulator, tap "When can I see the ISS from here?" and follow the arrow.

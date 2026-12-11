# Research log: JARVIS knows when the glasses are worn, and speaks up

**Date:** 2026-12-11 · **Status:** built on branch `jarvis-presence`, compiles; not yet tried on the glasses.

JARVIS (the speech engine's agent) can now hear whether the glasses are worn, give a report of waiting news when they are put on, and speak up on its own while they are worn and nobody is asking anything. Everything travels on the socket Visor already holds to the engine (`/v1/visor`). The engine's side is described in its `docs/VISOR_API.md` ("Worn or not, the put-on report, speaking up").

## What Visor does

- **Worn or not.** The put-on greeting's collector (`WearGreeting.kt`) also tells the engine `{"type":"presence","worn":true}` once the glasses have stayed on for a second, and `false` once they have stayed off, or the link has been down, for a second. It is sent again on every new socket.
- **The put-on report.** On a put-on (the same "once per wearing" rule as the greeting), Visor sends `{"type":"report","id":"report-1"}`. The engine answers with news as a turn of its own (`{"type":"report","news":true,"turn_id":"j4"}`, then sentences and audio), or `news:false` within about 3 s. News plays on the glasses instead of the greeting. With no news, no answer within 5 s, an engine not ready within 8 s, or an engine that does not list `report` in its `ready`, the greeting plays as before. A question asked meanwhile cancels both.
- **Speaking up.** While the glasses are worn and the engine lists `announce`, Visor keeps the socket open (it is not closed after the memory window) and reconnects when it drops. An `{"type":"announce","turn_id":"j5"}` turn plays on the glasses as it arrives. A question cancels it.
- **Heard.** These turns play as phone media over A2DP, like the greeting (`GlassesVoice.play`, `streamAloud`). Visor reports how much played from the audio track's play head: `{"type":"played","turn_id":"j5","played_s":7.4}` after the end, or with `"stopped":true` when cut short. The engine counts only that much as heard, so news that was not heard is told again later.
- **By hand.** `adb shell am broadcast -n com.macedonga.visor.capturetest/com.macedonga.visor.debug.DebugReceiver -a com.macedonga.visor.debug.REPORT` does what a put-on does: the report if there is news, else a greeting.

An engine older than this ignores the new messages (checked in its code), and lists none of them in `ready`, so Visor sends no report and does not keep the socket for it.

## Open tests

- The report and the greeting after a real put-on, with the engine warm, stopped, and unreachable.
- An announcement with the phone locked and dozing for a long time: whether the held socket survives and the audio plays.
- With music playing: whether the speech mixes, ducks or is lost, and whether the glasses' answer to a question cuts it.
- Whether the glasses pause phone media while the wake word opens the microphone (a question during an announcement).
- How far the play head runs ahead of what the wearer actually hears over Bluetooth.
- Glasses taken off mid-announcement: whether Android moves the stream to the phone's speaker before Visor stops it.

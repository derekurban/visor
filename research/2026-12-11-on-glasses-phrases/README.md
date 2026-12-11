# Research log: phrases the glasses handle before JARVIS hears them

**Date:** 2026-12-11 · **Status:** time questions fixed; the rest mapped, with open tests listed at the end.

Some spoken requests never reach the speech engine. The glasses understand them on their own, and either act on them or ask the phone to speak a line. This log records which phrases those are, what Visor does with each, and what can be changed.

## Setup

- Ray-Ban Meta Gen 2 (`zebra`), firmware `15394270056801290`, not a Display model.
- Visor Custom (`com.macedonga.visor.capturetest`) on the `custom` branch, with a speech engine address set, so answers come from JARVIS.
- Muse on (`hatch_enabled=true`) for the "Hey Jarvis" wake phrase, and `wearables_hatch.live_ai_enabled_when_hatch_is_selected=true` so Live AI still starts.
- Evidence comes from three places, and each row below says which:
  - **Log:** seen in this phone's Visor event log (8–11 Dec 2026).
  - **Code:** read in Visor's `Assistant.kt`, not seen happen on this pair.
  - **Config:** named in the glasses' MobileConfig or in Meta's app, not tested.

## How a spoken request is routed

Every wake-up starts the same way: the glasses open the microphone, transcribe the words themselves and label them with an intent such as `IN:HELLO`. Then one of three things happens.

1. **The glasses hand the question to the phone.** Visor gets the words, the intent label and the audio. This is the normal path, and it ends with JARVIS answering.
2. **The glasses act on it themselves and close the turn.** Visor only learns the words afterwards (`The glasses did "…" themselves`). JARVIS never hears it.
3. **The glasses work out a line and ask the phone to speak it** (`TtsRequest`, event 15). This happens with Muse on. Until today Visor ignored the request, so the turn ended in silence.

In Live AI none of this applies. The microphone goes straight to the speech engine. A time question asked inside Live AI on 11 Dec was answered by JARVIS.

## What happens to each kind of phrase

### Kept by the glasses

| Phrase | What the glasses do | What you get today | Evidence |
|---|---|---|---|
| "What time is it", "What's the time" | Work out the time. With Muse on they ask the phone to say `It's {08:03 AM}<@DATETIME>`. | JARVIS's voice says the phone's time (fixed 11 Dec, see below). | Log |
| "What day is it" | Answered by the glasses themselves on 9 Dec, with Muse off. | Not retried with Muse on. It should arrive as a line for the phone to speak, like the time. | Log (Muse off only) |
| "Start Live AI" | Switch to Live AI themselves. Visor stays quiet so it doesn't talk over it. | Worked on 9 Dec with Muse off. Not retried with Muse on. | Log (Muse off only) |
| "Hey Jarvis" with nothing after it | Close the turn after about 5 seconds. | Nothing. 236 of these in the log, most of them false wake-ups. | Log |
| Take a photo, start or stop recording | Expected to run on the glasses. | Not tested through Visor. | Config |
| Stop words: cancel, stop, exit, goodbye, never mind, thank you, good night | Expected to end the turn with a sound. | Not tested. | Config |

### Handled by Visor without JARVIS

These reach the phone, and Visor acts on the intent label instead of asking the engine.

| Phrase | What Visor does | Evidence |
|---|---|---|
| Pause, resume, stop, next, previous, start over (music, podcast, audiobook) | The phone's media player does it at once. | Code |
| "Reply …" to a message, and the cancel words while a reply is pending | Visor's own reply flow sends or cancels the message. | Code |
| Start, stop, pause or resume conversation focus | The phone's hearing feature. | Code |
| Start, join or leave a group conversation | The glasses' group app. | Code |
| A question that names an installed Visor app | Goes to that app. | Code |
| Volume and brightness | Handed back to the glasses, on Display models only. On this pair they go to JARVIS as a question. | Code |

### Passed to JARVIS

Everything else. The glasses still label these, and Visor ignores the label.

| Label the glasses gave | Example heard | Count in the log |
|---|---|---|
| `outOfDomain` | "hey jarvis what's new today" | 20 |
| `IN:HELLO` | "hello" | 9 |
| `IN:HOW_ARE_YOU` | "hey jarvis how's it going" | 2 |
| `IN:NEGATE_INTENT` | "no no it's working" | 2 |
| `IN:GENERAL_HELP`, `IN:GET_HELP` | "what tools do you have access to" | 2 |
| `IN:CROSS_TALK`, `IN:PROVIDE_SLOT_VALUE` | | 2 |

## Lines the glasses ask the phone to speak

With Muse on, the glasses send these as `TtsRequest` with source `hatch_async`.

| Line | Count | What Visor does now |
|---|---|---|
| `It's {08:03 AM}<@DATETIME>` | 5 | Speaks "It's 9:11 AM" in the engine's voice. |
| "I can't do that on your device." | 4 | Speaks it in the engine's voice from a kept recording (since 11 Dec, not yet seen on a real request). Before, the glasses said it themselves, late. |
| "Live AI stopped." | 3 | Same. Before, the wearer heard the glasses' own voice say it long after ending Live AI. |

## The time fix (11 Dec)

- `Assistant.ttsRequest` handles event 15. A line with a filled-in slot (`{value}<@KIND>`) is one the glasses leave to the phone.
- The slot markup is removed. A clock time is replaced with the phone's time, because the glasses' clock was an hour behind (they said 8:03 at 9:03).
- The line is recorded by the speech engine (`/api/visor/say`) and streamed as the turn's answer, so the glasses close the turn normally. If the engine can't record it, the glasses' own voice speaks it.
- A plain line with no slot is spoken the same way, and its recording is kept so it plays at once. The request reaches the phone 1.3 to 2.6 seconds after Live AI ends. The likely reason the glasses were late: they wait for the phone to speak and fall back to their own voice when it doesn't. Not yet confirmed.
- Measured once: request at 09:11:22.6, speech finished and turn closed at 09:11:26.0.

## What we can change

1. **Send a kept phrase to JARVIS instead.** The glasses' config has `wearables_ai_phone_call.skip_local_fulfillment_intents`, a list of intents they pass on instead of doing themselves. It already holds timers, alarms, messages and calls. Adding the time intent there might hand time questions to JARVIS. Two unknowns: the intent's name (the glasses never report it), and whether the list applies outside Meta's session path. A glasses bug report taken right after a time question would show the name.
2. **Give JARVIS the tools.** Timers, alarms and reminders reach JARVIS today, and he has no tools to act on them.
3. **Use Live AI** for anything the glasses would otherwise keep.

## Reference: intent lists in the glasses' config

- `wearables_ai_phone_call.skip_local_fulfillment_intents` (not done on the glasses): send, reply, forward and read message; share; create call; create, cancel, update, delete, pause, stop, extend and get timer; create, cancel, update, delete and get alarm; repeat response; get help.
- `assistant_on_sn.fllm_intent_blocklist` (kept away from the on-glasses language model): take photo, start recording, get date, share, general help, cross talk, bookmark audiobook, dislike podcast, imagine, message recall, and the golf intents.
- `wearables_ai_phone_call.play_inactive_earcon_intents`: cancel, stop, exit, shut up, goodbye, never mind, good night, thank you, stop session, pause session, turn off, turn off microphone.
- `assistant_on_sn.ima_on_device_fulfillment = true`.

Message field layouts for every assistant event are in Meta's app (`com.facebook.stella`), under `assets/com/facebook/assistant/common/*.meta`.

## Open tests

- "What day is it" and "start Live AI" with Muse on.
- Whether the glasses stay quiet once Visor speaks "Live AI stopped." for them.
- What the glasses do with no phone connected at all.
- Photo, video, volume and battery phrases through "Hey Jarvis".
- The Live AI idle timeout: no session has been left running long enough to hit it.

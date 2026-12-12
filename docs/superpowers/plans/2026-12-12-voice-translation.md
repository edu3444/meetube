# Voice translation implementation plan

**Goal:** Deliver an experimental MeeTube APK with selectable Gemini/Grok voice translation.
**Architecture:** PCM tap -> bounded WAV chunks -> provider translation -> Android TTS.
**Tech stack:** Existing Java/Media3/OkHttp plus Android TextToSpeech.
**Spec:** ../specs/2026-12-12-voice-translation-design.md

## Constraints and review focus
No subtitles, no embedded keys, no automatic uploads before enabling.
Cover PCM endianness/resampling; stop/seek invalidation; bounded backlog; HTTP/auth errors;
unsupported output voices and audio formats. Never describe untested API playback as verified.

## Tasks
- [ ] Add independent Java PCM/WAV collector and executable tests for framing, resampling,
  float conversion, reset and silence gating; observe failure then pass with javac/java.
- [ ] Add app-private no-backup configuration, cancellable provider requests, bounded controller,
  TTS lifecycle, errors and player dialogue. Integrate PCM tap before audio effects.
- [ ] Integrate player menu, stop on lifecycle/discontinuity, and settings entry. Review diff.
- [ ] Add fork-only manual GitHub Actions workflow to compile/test and retain a debug APK,
  with distinct application ID. Ask approval for pushing this concrete branch and running it.
- [ ] Inspect build results, correct failures, download artifact and offer installation.

## Progress
Design approved. Implement inline in this chat; existing cloned checkout isolated on
feature/voice-translation. Build must use existing project Gradle pipeline, not replace
MeeTube with a standalone framework-only app. Local Buddy toolchain does not compile
this multi-module AndroidX project, so use fork Actions after approval.

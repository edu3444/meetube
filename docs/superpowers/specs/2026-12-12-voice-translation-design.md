# Voice translation

Approved in Buddy: integrated player action, Spanish default, choice of Gemini or Grok,
user-provided API keys, audio sent to selected service, translation heard while watching.

## Approach
Capture decoded PCM inside the existing Media3 audio processor chain. Send bounded
six-second mono WAV segments to Gemini for audio translation, or xAI STT followed by
Grok text translation. Speak translated text through Android TTS. This never reads captions.
Android TTS is the output voice; voice cloning is outside this version.
An initial and ongoing network delay is expected; this is voice-over, not lip-synchronised dubbing.
Direct audio-to-audio streaming was considered but introduces a second playback pipeline
and more provider-specific session management. Caption-driven dubbing does not meet the request.

## Behaviour
Player menu offers Translate voice and configuration (provider, language, keys, model names).
Enabling requires explicit disclosure of provider uploads and possible API billing.
Capture is in-app only, without microphone or system recording permissions.
Restore original sound on stop/error. Stop and discard outstanding work on pause, seek,
video change, leaving playback, or destroy. No requests while disabled.
Bound queues and audio memory; do not silently accumulate increasingly late speech.
Never log audio, keys, provider response bodies, or translated speech. Keys stay in
app-private no-backup storage. No keys committed or packaged.

## Delivery
Fork uses a distinct application ID and label so it can coexist with upstream.
Build an experimental debug APK in GitHub Actions; do not publish an upstream release.
Real API playback cannot be certified without user credentials and on-device testing.

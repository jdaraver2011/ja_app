# GeckoView to ExoPlayer handoff

## Goal

Get live TV playback to start reliably in Media3 ExoPlayer after GeckoView discovers a playable stream. Preserve working GeckoView playback until ExoPlayer renders its first frame. Keep direct ExoPlayer handoff for streams that already work and retain a bounded fallback for failures.

This brief omits provider names, hostnames, URLs, credentials and raw request identifiers. Use only media and test environments we are authorized to access.

## Current implementation

- A GeckoView WebExtension observes playback and candidate requests, then communicates with native Android code through a messaging port.
- `JaStreamHandoff` represents a candidate and its diagnostic context. `JaExoHandoffPlayback` prepares Media3 playback and gates the handoff on a rendered first frame and playback state.
- `JaGeckoWebExecutorDataSource` supplies Media3 with bytes via `GeckoWebExecutor`. This executor makes its own requests. Sharing the Gecko networking stack does not establish that it shares the active frame's cookie partition or request context.
- The data source records the final response URI for relative HLS resolution. It includes bounded recovery for selected failures, response-type checks and conditional query or observed-route handling. Inspect the actual code before changing behavior.
- `JaExoHandoffDiagnostics` observes player states, first-frame events, buffering and live-window recovery. The WebExtension also contains MSE append and response-filter instrumentation.
- The cooperative `JaSessionHlsFixture` and its extension bridge exercise a controlled, loopback-only path. This is a prototype, not a general production frame bridge.

## Findings so far

### Production behavior

- GeckoView has played video and audio while ExoPlayer failed on extensionless HLS media requests with HTTP 404. A playlist HTTP 200 alone did not prove segment availability or identical playlist bodies.
- In one diagnostic run the six-entry playlist began at media sequence 23251. A request for sequence 23254 returned 404 about 156 ms after the initial playlist. A refresh about 447 ms after the initial playlist returned the same six entries, still including 23254. This argues against that segment having rolled out of the advertised window during that run. It does not establish why the object returned 404.
- Playlist route tags matched in some runs, but matching route tags do not prove matching response bodies. No reliable production network-response-to-MSE-byte match was established. Recorded MSE appends and network completions did not consistently join.
- Some response filters attached but reported zero data callbacks and disconnected. This is an observability limitation. It does not prove the network response was empty, nor establish the media transport used by the player.
- Page-level fetch/XHR interception was tried and reverted after verification trouble and playback regressions. Do not reintroduce global monkey-patching as a default diagnostic technique.
- The first-frame gate and fallback kept Gecko playback advancing during failed Exo attempts in observed runs. Retry limits differed across paths historically. Check the current policy and attempt logs rather than assuming a universal two-attempt limit.

### Controlled fixtures

- Same-origin cookies and executor-issued cookies worked in controlled tests.
- In a cross-origin fixture, GeckoView sent cross-origin `SameSite=None; Secure` and partitioned cookies that standalone executor requests did not send, with both default and isolated session contexts. This demonstrates a context difference in the fixture. It does not prove the production 404 is cookie-related.
- A cooperative frame-bridge fixture delivered segment bytes to ExoPlayer, rendered a first frame and completed a roughly 12-second HLS test. It required a cooperating page and a restricted message bridge. It does not establish that the same mechanism is available in an arbitrary live player frame.

## Open questions

1. Does the failing segment resolve to the exact URI and byte range advertised in the same playlist snapshot, using the final response URI as the base?
2. Do the live frame and executor receive identical playlist entries within the same time window? Route equality alone cannot answer this.
3. Does the active frame have a required session context that the executor lacks, or is the segment unavailable at the edge? Both remain possible.
4. Can an authorized, supported frame-scoped request bridge be used without modifying page globals or disrupting playback? The cooperative fixture cannot answer this for a third-party frame.
5. Are remaining missing fingerprints due to filter lifecycle, unobserved transport, cache behavior or different byte boundaries? Exact digest equality is not expected after remuxing or rechunking.

## Recommended investigation

1. Reproduce with an authorized controlled HLS fixture first. Test same-origin and cross-origin playlists, cookies, redirects, extensionless segments, byte ranges and rolling live windows. Capture HTTP status and first-frame outcome for each case.
2. Compare the parsed segment sequence and URI resolution against the exact failed request in memory. Record the playlist age and a bounded refresh after a 404. Preserve the final URI as the base and treat query propagation as an explicit, testable policy.
3. Compare request context using presence flags and short-lived keyed digests where appropriate. Distinguish the page frame from the executor. Never log cookie values, authorization, full URLs, query values or persistent correlation keys.
4. If supported, evaluate a narrowly scoped, explicitly authorized session-bound bridge in the controlled fixture. Use strict origin and message validation, bounded concurrency, byte limits, timeouts and cancellation. Avoid an open proxy or accepting arbitrary URLs from page messages.
5. Keep Gecko playing until `onRenderedFirstFrame` and the existing playback gate succeed. On timeout or terminal error, release Exo resources and restore Gecko audio and playback state once. Verify no duplicate audio or premature pause.
6. Test on the Pixel with a repeatable channel selection. Record attempt count, elapsed time, HTTP status, media sequence, first-frame event and fallback outcome. Test sustained playback and seeking or live-window recovery where applicable.

## Diagnostic guidance

Use a per-handoff identifier and attempt number to join events. Record coarse request role, status, response type, redirect presence, relative timing, filter terminal state and byte counts. Prefer bounded, redacted diagnostics. Audit existing logs for raw host or URL leakage before sharing them.

Useful observations include `onRenderedFirstFrame`, playback state, `onCompleted`, `onErrorOccurred`, filter `ondata` and `onstop`, and MSE append counts. Treat missing events as missing evidence. Compare byte fingerprints only when the byte ranges are known to match.

## Acceptance criteria

- A supported test stream starts in ExoPlayer and renders video and audio for a sustained interval.
- The failing live case either reaches a first rendered frame through a verified, authorized path or returns cleanly to GeckoView within a bounded time.
- No repeated retry storms, duplicate audio, leaked credentials, or regressions on working direct streams.
- Report which conclusions are measured, which are inferred and which remain unverified.

## Request for the reviewing assistant

Review the architecture and propose the smallest next experiment that distinguishes URI resolution, playlist divergence and request-context differences. Check the actual GeckoView and Media3 APIs before recommending implementation details. Explain limitations of any frame bridge, including browser security boundaries. Suggest tests and failure handling before recommending production changes.

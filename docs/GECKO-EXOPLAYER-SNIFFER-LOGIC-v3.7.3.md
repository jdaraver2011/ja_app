# Gecko-to-ExoPlayer Sniffer Logic

**Implementation snapshot:** v3.7.3
**Scope:** source-neutral media discovery, validation, handoff, and recovery

## Purpose

JA observes playback activity in GeckoView, identifies media candidates, and can hand eligible streams to Media3 ExoPlayer. The sniffer uses observed network and page evidence to make that decision. It preserves the Gecko playback path when the evidence is incomplete or the stream cannot be represented safely by the native player.

## Discovery and candidate evidence

The WebExtension observes requests and responses from the active page and its frames. It looks for HLS and DASH manifests, progressive media, and configurations or response bodies that reveal a manifest URL. Page instrumentation also reports media-element state, MediaSource use, HLS.js `loadSource()` calls, and relevant player capabilities. This helps detect streams whose video element exposes only a `blob:` URL.

Candidate confidence comes from multiple signals: URL and MIME information, response status and headers, inspected response content, playlist references, and successful page-side requests for related child resources. Manifest or configuration references are useful discovery hints; a successful response and correlated child request provide stronger evidence. When the stream remains opaque, transformed, encrypted beyond supported handling, or dependent on unavailable request behavior, the candidate can be marked ineligible and Gecko playback remains available.

The content observer is designed to be transparent: it reports observations without changing the page's fetch results or playback controls. Where page-context instrumentation is unavailable, network observations can still contribute evidence.

## Bounded inspection

Inspection is bounded to limit memory, CPU, and playback interference. Current WebExtension limits include:

| Resource | Limit |
| --- | ---: |
| Pending tracked requests | 96 |
| Inspected response bytes | 256 KiB per response |
| Body inspections | 240 per frame |
| Concurrent body inspections | 12 per tab |
| Concurrent non-HLS body inspections | 4 per tab |
| HLS references retained per frame | 96 |
| Config-derived references retained per frame | 24 |
| Captured request headers | 40 per request |
| Captured POST body | 32 KiB |
| Request state lifetime | 120 seconds |

HLS body inspections receive priority over other body inspections. These caps are guardrails, not guarantees that every request on a busy page will be inspected; diagnostics record truncation or budget limits where available.

## Candidate discovery concurrency

Parallel discovery is configurable and disabled by default. When enabled, the discovery pool permits at most two concurrent sessions on devices reporting at least 3 GB of RAM; otherwise it uses one slot. This keeps the scan bounded on lower-memory devices. Discovery has a per-candidate time limit, and competing sessions are closed when a result is selected or the scan is cancelled. The title loading surface can remain visible while discovery and ExoPlayer startup proceed.

## Request context, redirects, and route learning

The handoff captures request context associated with the candidate, including request headers, method, response metadata, redirect information, subtitles, and a bounded POST body when applicable. Host-specific successful request profiles can be used when making related media requests. Sensitive values are kept out of ordinary diagnostic output.

Redirects are followed with a bounded count. The final response URI is retained so Media3 resolves relative playlist entries against the URL the server actually returned. Same-origin master query parameters can be propagated to child requests when configured. If a propagated child request returns 404, the data source retries once without the added master parameters; a successful unmodified retry records that the added parameters should be skipped for that route.

The sniffer can also learn a route rewrite from a successful, unambiguous page request. It accepts only same-origin mappings with the same final path component, stores a bounded number in memory, and retries a matching 404 once against the observed route. It does not infer cross-origin route rewrites.

## ExoPlayer data path and response validation

Media3 requests are served through a Gecko-backed data source so requests can use Gecko's network stack and the captured session context. The data source records response status, MIME type, content encoding, route fingerprints, body signatures, and bounded error excerpts while redacting secrets.

Non-success HTTP responses are rejected. HTML or other non-media payloads returned from media-like URLs are not passed to the media extractor as if they were valid segments. Repeated non-media failures are tracked per route so diagnostics and retry behavior can distinguish a bad route from a normal transient load error.

HLS media responses also support conservative, response-driven JPEG-to-MPEG-TS normalization. The data source only removes a prefix after confirming a JPEG signature, the JPEG end marker, and five MPEG-TS sync bytes spaced 188 bytes apart. Verification is bounded by byte and time limits. After the boundary is confirmed, the verified media bytes can stream through without buffering the entire segment. If the boundary is ambiguous, the response is left unchanged and the failed verification reason is logged; unknown bytes are never stripped speculatively.

## Playback startup and recovery

An accepted candidate is prepared by ExoPlayer with its captured media context and supported subtitles. The loading surface is dismissed only after playback is actually confirmed, including a rendered video frame, so an audio-only start or a player that is merely `READY` cannot falsely appear as a successful handoff.

Playback errors are classified and logged. Recoverable conditions can be retried or re-prepared in ExoPlayer; terminal failures can return playback to Gecko or advance discovery according to the current playback flow and settings. A setting controls whether the player may fall back to Gecko. The discovery and fallback paths retain lifecycle checks so a late candidate does not replace a player that has already started or is active.

## Diagnostics and privacy

Logs correlate a capture session, request trace, route fingerprint, candidate, and playback lifecycle. HMAC tags use a per-handoff key that is rotated and cleared when its diagnostic context ends. Logs are intended to report whether sensitive fields were present and whether values matched without printing raw cookies, authorization credentials, or token values. URL diagnostics use redacted shapes or fingerprints rather than exposing full secret-bearing query strings.

Useful events include candidate discovery and confidence, inspection-budget outcomes, redirect and query decisions, request/response status and content type, wrapper-verification outcomes, Exo load errors, retry/fallback transitions, and first-frame confirmation.

## Coverage boundaries

The handoff works best when the page exposes a standard HLS/DASH manifest or a directly playable media URL and the required request context can be reproduced. It may not be possible to hand off streams that require DRM, opaque or signed player-side transformations, unsupported methods or bodies, inaccessible worker traffic, missing partitioned session state, unsupported codecs, or segment rewriting that cannot be confirmed from safe page evidence. In those cases the system should preserve Gecko playback and report the limiting evidence rather than altering unknown payloads.

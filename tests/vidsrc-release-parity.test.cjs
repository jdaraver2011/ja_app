const assert = require('node:assert/strict');
const fs = require('node:fs');

const source = fs.readFileSync(
  'app/src/main/java/com/example/ja/JaGeckoWebExecutorDataSource.kt',
  'utf8'
);

assert.match(
  source,
  /private val vidSrcHls = providerId == "vidsrc" && candidate\.kind\.equals\("hls", true\)/,
  'VidSrc HLS normalization must be enabled by provider identity in release builds'
);
assert.match(
  source,
  /val normalizeVidSrc = vidSrcHls && hlsDataType == C\.DATA_TYPE_MEDIA/,
  'Only VidSrc HLS media requests should enter segment normalization'
);
assert.match(
  source,
  /val traceVidSrc = vidSrcHls && BuildConfig\.BUILD_TYPE == "diagnostic"/,
  'Verbose VidSrc tracing must remain diagnostic-only'
);
assert.match(
  source,
  /val verifyJpegTs = normalizeVidSrc && requestSpec\.position == 0L/,
  'Release normalization must still verify the JPEG-to-TS boundary'
);

console.log('PASS: VidSrc normalization is release-enabled and tracing remains diagnostic-only');

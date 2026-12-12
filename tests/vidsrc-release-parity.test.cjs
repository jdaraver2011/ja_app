const assert = require('node:assert/strict');
const fs = require('node:fs');

const source = fs.readFileSync(
  'app/src/main/java/com/example/ja/JaGeckoWebExecutorDataSource.kt',
  'utf8'
);

assert.match(
  source,
  /val normalizeMediaSegment = candidate\.kind\.equals\("hls", ignoreCase = true\)\s*&&\s*hlsDataType == C\.DATA_TYPE_MEDIA\s*&&\s*dataSpec\.httpMethod == DataSpec\.HTTP_METHOD_GET\s*&&\s*dataSpec\.length == C\.LENGTH_UNSET\.toLong\(\)/,
  'Verified wrapper normalization must be available to full HLS media-segment GETs from any provider'
);
assert.match(
  source,
  /val verifyJpegTs = normalizeMediaSegment && requestSpec\.position == 0L[\s\S]*?response\.statusCode == 200[\s\S]*?finalUri\.originKey\(\) == requestSpec\.uri\.originKey\(\)[\s\S]*?response\.headers\.keys\.none \{ it\.equals\("content-range", true\) \}/,
  'Wrapper handling must require a full, same-origin, non-range media response'
);
assert.match(
  source,
  /val traceVidSrc = vidSrcHls && BuildConfig\.BUILD_TYPE == "diagnostic"/,
  'Provider-specific verbose tracing must remain diagnostic-only'
);
assert.match(
  source,
  /bytes\[offset - 2\] == 0xff\.toByte\(\) && bytes\[offset - 1\] == 0xd9\.toByte\(\)[\s\S]*?\(0\.\.4\)\.all \{ bytes\[offset \+ it \* 188\] == 0x47\.toByte\(\) \}/,
  'Normalization must verify JPEG EOI and five MPEG-TS sync bytes before stripping'
);

console.log('PASS: provider-neutral verified HLS wrapper normalization preserves strict boundary checks');

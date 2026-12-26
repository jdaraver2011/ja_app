// MilkDrop 2 Web. Copyright (c) 2026 Ryan Geiss.
// Licensed under the Apache License, Version 2.0. See LICENSE.txt and NOTICE.txt.
// Multiple views can share a media element. Set its playback level only on
// first attachment so reconnecting a tap preserves the listener's adjustments.
const initialized_media = new WeakSet();

// An embed listens to the host's audio graph. Only disconnect this branch.
export function tap_audio(source, media = source.mediaElement, initial_volume = 0.5) {
  if (media && !initialized_media.has(media)) {
    media.volume = initial_volume;
    initialized_media.add(media);
  }
  const context = source.context;
  const stereo = context.createGain();
  stereo.channelCount = 2;
  stereo.channelCountMode = 'explicit';
  stereo.channelInterpretation = 'speakers';
  const splitter = context.createChannelSplitter(2);
  const taps = [context.createAnalyser(), context.createAnalyser()];
  for (const [i, tap] of taps.entries()) {
    tap.fftSize = 1024;
    splitter.connect(tap, i);
  }
  stereo.connect(splitter);
  source.connect(stereo);
  return {
    read(left, right) {
      taps[0].getFloatTimeDomainData(left);
      taps[1].getFloatTimeDomainData(right);
    },
    disconnect() {
      source.disconnect(stereo);
      stereo.disconnect();
      splitter.disconnect();
    },
  };
}


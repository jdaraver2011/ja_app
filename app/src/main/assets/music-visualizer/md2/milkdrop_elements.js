/*
 * MilkDrop 2 Web (md2web)
 * Portions of this file were adapted from the MilkDrop 2.25c Winamp plug-in.
 *
 * Original MilkDrop code:
 * Copyright 2005-2013 Nullsoft, Inc. All rights reserved.
 * Licensed under the BSD 3-Clause License. See MILKDROP-LICENSE.txt
 * for the copyright notice, conditions, and disclaimer.
 *
 * Web-port additions and modifications:
 * Copyright (c) 2026 Ryan Geiss.
 * Licensed under the Apache License, Version 2.0. See LICENSE.txt.
 *
 * See NOTICE.txt for project credits and OUTPUTS.txt for permissions
 * covering generated images and video.
 */

// Inputs shared by custom waves and shapes in MilkDrop 2.25c.
export const kInputs = [
  'time',
  'frame',
  'fps',
  'progress',
  'bass',
  'mid',
  'treb',
  'bass_att',
  'mid_att',
  'treb_att',
];
export const kQ = Array.from({ length: 32 }, (_, i) => 'q' + (i + 1));
export const kT = Array.from({ length: 8 }, (_, i) => 't' + (i + 1));

// DrawCustomShapes truncates each channel and masks it to a byte. A few
// equations rely on values wrapping above one, including Odd Star's reds.
export function rgba(r, g, b, a) {
  return (
    ((r * 255) & 255) |
    (((g * 255) & 255) << 8) |
    (((b * 255) & 255) << 16) |
    (((a * 255) & 255) << 24)
  );
}

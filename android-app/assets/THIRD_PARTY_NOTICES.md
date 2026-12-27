# Third-party notices

DroidPod itself is licensed under the MIT License. The following files are
available in Settings under "Open-source licenses" and in the `assets` folder
of the APK.

- `LGPL-3.0.txt`: the GNU Lesser General Public License v3.0
- `GPL-3.0.txt`: the GNU General Public License v3.0, which the LGPL adds to
- `CEFRIUM_NOTICE.txt`: the NOTICE file of the Cefrium release, unchanged
- `LIBTSGO_LICENSE.txt`: the Apache License 2.0 shipped with libtsgo
- `LIBTSGO_NOTICE.txt`: Microsoft's NOTICE.txt shipped with libtsgo

## libtsgo v0.2.0

DroidPod uses libtsgo to check scripts before saving or running them.
It packages Microsoft's TypeScript compiler written in Go (TypeScript-Go)
under the Apache License 2.0 (Apache-2.0). The two files above reproduce
`LICENSE` and `NOTICE.txt` unchanged from
https://github.com/HyunSeob/libtsgo/tree/v0.2.0.

## Cefrium 0.23.0

This app uses Cefrium (https://cefrium.com), licensed under the GNU Lesser
General Public License v3.0 or later (`LGPL-3.0.txt`,
https://www.gnu.org/licenses/lgpl-3.0.html). Cefrium includes CEF and
Chromium, licensed under the BSD 3-Clause license. Their third-party notices
are in the NOTICE file published with each Cefrium release
(`CEFRIUM_NOTICE.txt`). Source:
https://codeberg.org/cefrium/cef-android/src/tag/v0.23.0

- Copyright 2026 Juan Manuel Méndez Rey
- SPDX-License-Identifier: LGPL-3.0-or-later
- Where the NOTICE file is from:
  https://codeberg.org/cefrium/cef-android/releases/download/v0.23.0/cefrium-sdk-0.23.0-NOTICE.txt

DroidPod uses the unmodified SDK (`com.cefrium:cefrium-sdk-core`) and native
library (`com.cefrium:cefrium-native-codecs-<abi>`) from
https://maven.cefrium.com. The library is a file of its own in the APK
(`libcef.so`), the SDK's classes keep their names, and DroidPod's source and
build are public (https://github.com/HyunSeob/droidpod), so the app can be
built again with a modified version of the library. Nothing in DroidPod's terms
forbids reverse engineering for debugging such modifications.

The library contains third-party code under further licenses, FFmpeg
(LGPL-2.1-or-later) among them; `CEFRIUM_NOTICE.txt` has all of them.

## Chromium 158.0.8127.18 and the Chromium Embedded Framework (CEF)

Copyright 2015 The Chromium Authors

Copyright (c) 2008-2026 Marshall A. Greenblatt. Portions Copyright (c)
2006-2009 Google Inc. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

   * Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.
   * Redistributions in binary form must reproduce the above
copyright notice, this list of conditions and the following disclaimer
in the documentation and/or other materials provided with the
distribution.
   * Neither the name of Google LLC (Google Inc.) nor the name Chromium
Embedded Framework nor the names of its contributors may be used to
endorse or promote products derived from this software without specific
prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

## Libraries the SDK depends on

AndroidX, Material Components for Android, Kotlin and kotlinx.coroutines,
Guava, Lottie, JSpecify, Error Prone annotations, AutoService, J2ObjC
annotations, JSR 305 annotations and javax.inject: Apache License 2.0
(https://www.apache.org/licenses/LICENSE-2.0; its text is in
`CEFRIUM_NOTICE.txt` as well).

Protocol Buffers: BSD 3-Clause License
(https://github.com/protocolbuffers/protobuf/blob/main/LICENSE; also in
`CEFRIUM_NOTICE.txt`, under "Protocol Buffers").

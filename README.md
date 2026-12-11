# Kollatz: source

The source code of [Kollatz](https://play.google.com/store/apps/details?id=com.atomoutput.volkann),
a generative groovebox for Android that can also drive MIDI gear, as released on Google Play.

Each release is one commit here, tagged with its version (`v2.2.0` and on), holding the code
that release was built from. The app is developed elsewhere, so this repository takes no
issues or pull requests.

## Licence

Copyright (C) 2026 AtomOutput.

Kollatz is free software: you can redistribute it and/or modify it under the terms of the
GNU General Public License as published by the Free Software Foundation, either version 3 of
the License, or (at your option) any later version. It is distributed WITHOUT ANY WARRANTY;
see [`LICENSE`](LICENSE).

As GPLv3 section 7(e) allows, the licence grants no rights to the name "Kollatz" or its icon
as trademarks: a changed version should go by another name.

It includes:

| What | Where | Licence |
|---|---|---|
| [Ableton Link](https://github.com/Ableton/link), © Ableton AG | `app/src/main/cpp/third_party/link` | GPL-2.0-or-later |
| [Asio](https://github.com/chriskohlhoff/asio), © Christopher M. Kohlhoff | `app/src/main/cpp/third_party/asio` | Boost Software License 1.0 |
| [Inter](https://github.com/rsms/inter) typeface | `app/src/main/res/font` | SIL Open Font License 1.1 |
| AndroidX, Jetpack Compose, Kotlin, kotlinx.serialization | fetched by Gradle | Apache 2.0 |

The app carries the same texts in `app/src/main/assets/licenses`.

## Building

Needs JDK 17 and the Android SDK. The NDK and CMake versions are named in
`app/build.gradle.kts`, and the build downloads them if they are missing.

```sh
./gradlew assembleRelease
```

Without signing settings the result is unsigned:
`app/build/outputs/apk/release/app-release-unsigned.apk`. To sign it, set `KOLLATZ_STORE_FILE`,
`KOLLATZ_STORE_PASSWORD`, `KOLLATZ_KEY_ALIAS` and `KOLLATZ_KEY_PASSWORD`, or put the same four
in `keystore.properties` at the root as `storeFile`, `storePassword`, `keyAlias` and
`keyPassword`.

Every dependency is pinned: versions in the lockfiles, checksums in
`gradle/verification-metadata.xml`. The build refuses anything that does not match.

A build of your own is signed differently from the Play version, so Android will not install
one over the other. Save your library first (setup › app › backup), uninstall, install, and
restore it.

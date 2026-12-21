# Third-Party Licenses

OpenAutoLink is licensed under **GPL-3.0-or-later** (see [LICENSE](LICENSE)).

It incorporates and/or links against the following third-party components.
Each is used under its own license.

## Statically linked / incorporated

| Component | Origin | License |
|-----------|--------|---------|
| aasdk | https://github.com/f1xpl/aasdk (fork: https://github.com/mossyhub/aasdk, branch `openautolink`) | GPL-3.0-or-later |
| Boost (headers) | https://www.boost.org/ | Boost Software License 1.0 |
| OpenSSL | https://www.openssl.org/ | Apache-2.0 (OpenSSL 3.x) |
| Protocol Buffers (protobuf) | https://github.com/protocolbuffers/protobuf | BSD-3-Clause |
| Abseil | https://github.com/abseil/abseil-cpp | Apache-2.0 |
| xcertplay (CarPlay transport, iAP2, lockdown, IPv6 bridge and AirPlay pairing/control code under `app/src/main/java/com/leaplink/app/transport/usb/carplay/`) | https://github.com/shilapi/xcertplay (via the DiPlay fork: https://github.com/shihabal3amri/DiPlay, `shared` module only) | GPL-3.0 |
| DiPlay shared video timing (`FramePacer`, `PacingDelay` and their unit tests under `com/leaplink/app/video`) | https://github.com/shihabal3amri/DiPlay/tree/9e244d958afe6b8fd79ade49769ce25a944f397b/shared; adapted package names, original timing algorithms retained | GPL-3.0 |
| DiPlay shared Main Buffered Audio (`BufferedAudioStream`, adapted to LeapLink session ownership and playback) | https://github.com/shihabal3amri/DiPlay/blob/9e244d958afe6b8fd79ade49769ce25a944f397b/shared/src/main/java/com/shilapi/xcertplay/airplay/BufferedAudioStream.kt | GPL-3.0 |
| carlink_native (AutoKit adapter protocol and integration under `com/leaplink/app/carlinkit`, via fmuniz's AutoPlay port) | https://github.com/lvalen91/carlink_native | Unlicense |
| Apple ALAC decoder (`app/src/main/cpp/alac/`, decode-only sources, built as `libleaplink_alac` for wired CarPlay music) | https://github.com/macosforge/alac | Apache-2.0 (`app/src/main/cpp/alac/LICENSE`) |

## Android / Kotlin runtime dependencies

Standard AndroidX, Jetpack Compose, and Kotlin stdlib libraries are used under
their respective licenses (Apache-2.0 unless noted in each artifact's POM).
Bouncy Castle (`bcprov-jdk18on`) supplies the CarPlay X25519/Ed25519 primitives
and ChaCha20-Poly1305 fallback under its MIT-style license; see
[the copyright and permission notice](docs/licenses/Bouncy-Castle-LICENSE.txt).
OpenAutoLink does **not** depend on Google Play services or any other
proprietary Google runtime library. See `app/build.gradle.kts` and
`companion/build.gradle.kts` for the resolved dependency set.

## Notes

- Because aasdk is GPL-3.0 and is statically linked into the app via JNI
  (`app/src/main/cpp/`), the combined work is distributed under
  GPL-3.0-or-later. This is the reason the project as a whole uses GPLv3.
- Boost, OpenSSL, protobuf, and Abseil are all GPL-3.0 compatible.
- The xcertplay code is GPL-3.0 and is incorporated as source. Only the GPL
  `shared` module of DiPlay was used; none of its AGPL-3.0 UI layer (adapted
  from DiAuto) is included. Ported files keep a note naming the upstream file.
- Source for all GPL-licensed components is available at the URLs above and
  (for our aasdk fork) as a git submodule under `external/opencardev-aasdk/`.

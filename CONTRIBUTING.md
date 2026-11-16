# Contributing

Hardware compatibility is deliberately narrow. Open an issue with reproducible results before adding another receiver or OEM-specific workaround.

- Describe the original failure and the resulting behavior.
- Include USB VID/PID, interface class/subclass, endpoint type, and the phone/Android version.
- Keep receiver-specific control-transfer quirks restricted to verified hardware.
- Preserve proper gamepad registration, neutral/release behavior, and background-service ownership.
- Run `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug`.
- Test on hardware when changing USB or HID behavior; JVM tests do not verify driver permissions or game compatibility.
- Keep documentation, user-visible text, issue reports, and commit messages in English.
- Keep local SDK paths, phone identifiers, logs, signing material, and game files out of commits.
- Report polling and latency results as measurements with a method, rather than hardware marketing claims.

No project license has been selected yet. Please discuss substantial contributions with the maintainer first.

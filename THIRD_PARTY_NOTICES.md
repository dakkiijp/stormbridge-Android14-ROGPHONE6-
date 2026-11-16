# Third-party notices

No license has been selected for the StormBridge project itself. The following third-party components retain their own licenses and notices.

| Component | License | Source |
| --- | --- | --- |
| Shizuku API and provider | MIT, copyright 2021 RikkaW | [RikkaApps/Shizuku-API](https://github.com/RikkaApps/Shizuku-API) |
| AndroidX Core and AppCompat, including their AndroidX dependencies | Apache License 2.0 | [AndroidX](https://android.googlesource.com/platform/frameworks/support/) |
| Gradle Wrapper | Apache License 2.0 | [Gradle](https://github.com/gradle/gradle) |
| JUnit 4, used only by development tests | Eclipse Public License 1.0 | [JUnit 4](https://github.com/junit-team/junit4) |

Copies of the runtime dependency licenses are included in the APK under `assets/licenses/`:

- [Shizuku API MIT notice](app/src/main/assets/licenses/Shizuku-API-MIT.txt)
- [Apache License 2.0](app/src/main/assets/licenses/Apache-2.0.txt)

Android's `hid` command and `/dev/uhid` are supplied by the phone's operating system. StormBridge invokes that installed command; it does not redistribute the Android system binary.

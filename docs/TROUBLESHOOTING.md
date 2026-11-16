# Troubleshooting

## ADB does not list the phone

Use a data-capable USB cable, enable USB debugging, unlock the phone, and approve the computer's authorization prompt. On the tested LG G7, selecting **Photo transfer / PTP** exposed ADB; file transfer did not. If several phones are connected, select one with the launcher's `-DeviceSerial` option.

## Shizuku stops when unplugging the PC

This happened on the tested LG G7. Prepare ADB TCP mode while USB is connected, unplug the PC cable, attach the controller receiver, and then start Shizuku through the local network. `Start-StormBridge.cmd` guides that sequence.

Use the startup command displayed by the installed Shizuku app. Its package path is device-specific and can change after updates. Do not use a `start.sh` command copied from an older guide if your app shows `libshizuku.so` instead.

## The receiver is found but no packets arrive

Confirm receiver VID `E2B7`, PID `122C`, controller pairing, and XInput mode. On the tested Storm model, the manual specifies **B + HOME for 2 seconds**, with a green indicator, for XInput mode. Check your model's own instructions.

The implementation sends a capability query before reading. This produced a 20-byte response and enabled standard state reports on the tested receiver. It is a receiver-specific quirk, not a reason to send the same vendor command to arbitrary USB hardware.

Relevant logs:

```sh
adb -s YOUR_PHONE_IP:5555 logcat -d -s XInputReader StormVirtualGamepad InputInjector
```

## Buttons work but sticks do not, or a game ignores the controller

Check that Android has registered **StormBridge Virtual Gamepad**:

```sh
adb -s YOUR_PHONE_IP:5555 shell dumpsys input
```

The virtual device should expose a gamepad/joystick source and X, Y, Z, RZ, LTRIGGER, RTRIGGER, HAT_X, and HAT_Y motion ranges. Anonymous key/motion injection was insufficient for some tested games.

If the device is present and the bridge is running, check the game's controller settings. Some games choose a particular player/controller slot or require manual axis and button assignment. In the tested Cuphead build, binding gameplay actions fixed the issue even though menu navigation had already worked. Restart a game after saving progress if it only enumerates controllers at launch.

## It works in StormBridge but stops after opening a game

Keep the foreground notification visible. Earlier versions kept the reader inside the activity, and the background process could disappear during gameplay. The bridge now belongs to `BridgeService`; closing the monitor does not own or end the running connection.

```sh
adb -s YOUR_PHONE_IP:5555 shell dumpsys activity services com.example.stormbridge
```

With a running USB connection, look for `isForeground=true`. Review the phone's battery/background restrictions if the process is still being stopped. Pressing **Stop** or **Stop bridge** intentionally ends USB forwarding.

## Internet, offline use, and reboots

The controller data path is local to the phone. The desktop and local network are needed for this setup method, not for gameplay forwarding. A local network can work without internet access.

After rebooting Android 10, prepare ADB and start Shizuku again. A previously enabled TCP session is not a permanent boot-time grant. This app does not independently restart a stopped Shizuku server. Test Wi-Fi changes and your intended offline setup before relying on them; multi-day persistence has not been verified.

## What does the Hz counter prove?

It counts received XInput state packets over the monitor's recent sample window. It does not prove the receiver's selected firmware mode, USB scheduling rate, virtual-HID delivery rate, game sampling rate, or end-to-end latency. A 2000 Hz report interval would be 0.5 ms between reports, not a 0.5 ms total button-to-screen delay.

## Reporting another phone or receiver

Include the phone model, Android version, Shizuku version/start method, USB VID/PID, interface/endpoints, app version, relevant logs, and whether values change in the monitor. Remove serial numbers, private addresses, credentials, and unrelated notifications before posting diagnostics publicly. Please do not attach game APKs or save files.

# TCL Android TV adaptation workbench

Target device reported by the owner:
- TCL firmware: V8-R41KT01-LF1V343.008946
- TV software: V5.2.0 (V8-2101190-MF1V520)
- Kernel: 4.4.3+
- Security patch: 2020-11-01

## Changes in this branch
- Declares touchscreen as optional for remote-only devices.
- Declares Android Leanback TV support.
- Adds the LEANBACK_LAUNCHER entry point and forces landscape orientation.
- Enables a dedicated CI artifact for this TV branch.

## Important source boundary
The supplied GreatFireVPN APK is a compiled binary (156 MB). It contains native libraries for arm64-v8a and armeabi-v7a, including Go/JNI and HEV tunnel libraries. This repository is the owner's existing Android VPN project and is being used as a build workbench; it is **not** the GreatFireVPN source code. The current branch therefore builds MATRIX VPN TV, not a repackaged GreatFireVPN. A faithful GreatFireVPN TV port still requires the corresponding source project or a reproducible APK decode/rebuild pipeline with the original binary available to CI.

## Compatibility validation still required
- Confirm the TCL Android API level and ABI on-device.
- Test DPAD focus traversal and all remote-control actions.
- Test Android VPN consent, foreground-service behavior, reconnect, DNS and traffic routing.
- Test the built APK on the exact TCL firmware before treating it as release-ready.

# Quick action widgets

In Settings → Home & lock-screen widgets, enable either surface independently and
choose Quick call, Quick reply, Quick snap, Video call, Notes, or Open vault.
Both surfaces are disabled by default. Settings are shared by widgets on the same
surface; home and lock screens can have different selections. Save choices before
using Add home-screen widget, or add from the launcher's widget picker. The host
configuration screen also lets users choose actions when adding/reconfiguring.

Lock-screen placement requires a compatible OS/device/widget host. Declaring the
keyguard widget category does not make unsupported Android versions support it.
Use the device's lock-screen widget editor; the pin API only requests home widgets.
Disabling a surface immediately hides its shortcuts; remove the remaining disabled
widget from the system editor if desired.

Widgets expose generic shortcut labels, never messages, partner identities or media.
They disclose the presence of private features, so users must explicitly opt in.
Every shortcut launches the passphrase flow. Widget launches intentionally disable
biometrics because the existing biometric path does not initialize encrypted storage.
Only a successful real-vault unlock with an initialized session forwards the action;
decoy unlock and cancellation do not. Preferences are rechecked after unlocking.
Calls require confirmation and use the existing paired-partner calling implementation.
Quick reply opens the existing chat composer, not an unauthenticated inline send.
Quick snap opens the camera; capturing and sending remain explicit user actions.

## Device verification

- Build with JDK 17 and Android SDK 35: `./gradlew :app:assembleDebug`.
- Add both widgets on a host supporting each category; cancel configuration and
  verify that the host does not retain a configured widget.
- Enable each surface, select different actions and save; verify all instances of
  the matching surface update, including after process death/device restart.
- Disable one surface; confirm its actions disappear without affecting the other.
- Verify selecting zero actions while enabled is rejected.
- Exercise each action from locked and unlocked app states; authenticate, cancel,
  enter a wrong passphrase, and use a decoy passphrase. Only real unlock may route.
- Disable a shortcut while an unlock is pending; verify it no longer routes.
- Check call confirmation, camera permission denial, chat composition and notes.
- Resize widgets, test large font sizes, and check lock-screen content privacy.

Environment limitation: Android compilation was attempted here but cannot run:
JAVA_HOME is unset and no Java executable is installed. Device/host tests remain
required, particularly OEM lock-screen compatibility.

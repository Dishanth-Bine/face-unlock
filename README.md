# Face Unlock for old Android phones

A lock screen in the style of new iPhones, with face unlock, for Android phones that never had it.

- Glass clock, padlock, and a black pill at the top that shows the face scan
- Set up your face by moving your head in a circle
- 6-digit passcode for when your face does not work, with longer and longer waits after wrong tries
- Everything runs on the phone. The app has no internet permission
- Works on Android 6 and newer, without Google services

This is an independent project. It is not made by or connected to Apple, and it uses none of Apple's artwork, fonts or code.

## How safe is it?

**Less safe than a real iPhone.** An iPhone measures your face in 3D with special hardware. This app has only a normal camera.

- A good photo or video of you may open it. So may someone who looks a lot like you.
- You turn off the phone's own lock to use it. A person with technical skills can then get around the app, for example in safe mode or over USB debugging.
- It is not a system fingerprint or face lock, so banking apps cannot use it.

Use it for fun or for everyday privacy. Do not use it on a phone with banking apps or anything very private.

## Install

1. Download the APK from Releases. `arm64-v8a` is for most phones since about 2016. Use `armeabi-v7a` if that one does not install.
2. Open it on the phone and allow installing from this source.
3. Open **Face Unlock** and follow the five steps on the screen.
4. Turn on **Use Face Unlock**, then tap **Try it now**.

On Android 13 or newer, if the service switch is grey: phone Settings > Apps > Face Unlock > three dots > Allow restricted settings.

Some phones stop apps to save battery. If the lock does not appear, turn off battery saving for Face Unlock.

**Locked out?** With USB debugging on: `adb uninstall com.bine.faceunlock`. Or start the phone in safe mode and uninstall the app there.

## What about iPhones?

It cannot work there. Apple does not let any app replace the lock screen.

## Good to know

- After a restart, or 5 wrong faces in a row, it asks for the passcode.
- Phone calls: the lock steps aside for the call and comes back when you open anything else or hang up. For calls in other apps, such as WhatsApp, unlock first.
- Notifications are not shown on the lock screen.

## How it works

| Part | What it does |
| --- | --- |
| `LockService` | An accessibility service, the only kind of app window that can cover the status bar and Home button. It only sees which app is in front, not what is on the screen |
| `LockView` | Draws the lock screen |
| `FaceEngine` | OpenCV with the YuNet model finds the face; the SFace model turns it into 128 numbers to compare |
| `Store` | Keeps those numbers encrypted with a key held by the phone's Keystore. No photos are saved |

`tools/measure_threshold.py` checks the match limit on the public LFW photo set. At the limit used here (0.50), 0 of 115,528 pairs of different people matched, and 7.3% of single photos of the same person were turned away. LFW is mostly photos of famous adults, so results for other people, and for children or close family, can be worse.

## Build

Needs JDK 17 and the Android SDK: `./gradlew assembleRelease`

## Licences

This code: MIT. OpenCV and the SFace model: Apache 2.0. YuNet model: MIT. See `licenses/`.

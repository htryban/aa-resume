# AA Resume

Presses play once when wireless Android Auto connects and interrupts music that was already
playing in the car.

## Why

Setup: a car whose stock Bluetooth carries media audio, plus an aftermarket wireless
Android Auto box (media audio turned off on the box's Bluetooth device).

On a **warm start** (car restarted within a few minutes) the car's own Bluetooth reconnects
first. The car sends AVRCP PLAY about 5 s later, so music starts in the car. 5–8 s after that,
Android Auto connects, and starting its session pauses the music. Either Android Auto takes
audio focus or the player pauses itself. You then have to press play by hand. On a cold start
Android Auto connects 40–60 s before the car's Bluetooth, so nothing is interrupted.

No phone or Android Auto setting changes that order, so this app resumes the music afterwards.

## What it does

1. Tracks whether any media player is playing (`AudioManager.registerAudioPlaybackCallback`).
   This covers every user and profile on the phone, including cloned apps.
2. Watches Android Auto's projection state through the same provider that androidx
   `CarConnection` reads (`content://androidx.car.app.connection`). It listens for
   Android Auto's update broadcast and also polls once a second for 2 minutes after a
   Bluetooth audio device connects.
3. When Android Auto goes from not connected to connected, and media was playing then or
   within the previous 10 s, it watches for 15 s. If media stops for 1.5 s and the media
   output is one of the listed Bluetooth devices (default `RS5`), it sends `KEYCODE_MEDIA_PLAY`
   with `AudioManager.dispatchMediaKeyEvent`. That is the same route the car's own PLAY
   button takes. It sends at most 2 presses, 4 s apart.

It never resumes on the phone speaker. It does nothing when no music was playing beforehand.
It needs no root and no special permissions. Notification access is required only so the
system keeps the app running; it never reads notifications.

## Build and install

```bash
./build.sh
adb install -r aa-resume.apk
adb shell cmd notification allow_listener com.trydent.aaresume/.ResumeService
```

Or open the app and grant notification access from there. The app also shows a log of recent
events, which you can review after a drive. The same lines appear in logcat under the tag
`AAResume`.

## Testing without the car

```bash
adb shell am broadcast -a com.trydent.aaresume.SIMULATE -n com.trydent.aaresume/.DebugReceiver
```

This pretends Android Auto just connected and skips the Bluetooth-device check; add
`--ez any_device false` to keep the check. Start some music, send the broadcast, then
`adb shell cmd media_session dispatch pause` within a few seconds. The app should press play
about 1.5 s later.

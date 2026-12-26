<img src="docs/icon.png" width="128" alt="AA Resume icon">

# AA Resume

Starts Spotify when the car's Bluetooth connects, and keeps it playing while wireless Android
Auto connects, which would otherwise pause it. If you were watching or listening to something
in YouTube, Patreon or another listed app in the last 15 minutes, it resumes that instead.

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

1. **Car Bluetooth connects** (an A2DP device on the device list, default `RS5`, or on the
   box list, default `XDCPA73W`): 2.5 s later, and for 25 s in all, it makes sure Spotify is playing, and presses play on it whenever it isn't. To press play it uses
   Spotify's media session if Spotify is running. Otherwise it tries Spotify's media browser,
   then a media-button broadcast sent straight to Spotify. Either one starts Spotify even if
   it was fully stopped. Because play goes to Spotify itself, the car's own PLAY can no longer
   start whichever app you used last, such as YouTube.
   **Recent apps first:** if one of the recent apps (default `app.morphe.android.youtube`,
   `com.patreon.android`, `com.fourthwall.wla.benemil`) played within the last 15 minutes, and
   more recently than Spotify, it keeps that app playing instead. The most recent one wins. It
   only does this while the app still has a media session to resume, which is the case unless
   the app was closed or killed. If it has none, Spotify starts as usual. The app watches every
   media session's playback state to know when each app last played. It remembers this across
   restarts of AA Resume. Only copies of the apps in the main profile count: a cloned YouTube
   in a clone or work profile is never chosen to resume.
   **You choose something else:** if you start another app yourself (any app, in any profile)
   while it is getting Spotify going, it backs off once that app has played for 1 s, and
   leaves it alone for the rest of that start, Android Auto's connect included. It counts a
   play as yours if it comes before its own first press, or once Spotify has actually played,
   so the car's own PLAY (about 5 s in) isn't mistaken for you. If something is already
   playing when the car's Bluetooth connects, it keeps that instead of starting Spotify.
2. **Android Auto connects** within 2 minutes of that: it keeps watching until 15 s after
   Android Auto connected and presses play again if Spotify gets paused. That covers the warm
   start. After Spotify has played, it waits 3 s after a pause before pressing, so an app you
   just started has time to buffer. It presses at most 4 times per start, 4 s apart.
3. **Android Auto reconnects later in a drive:** if any media was playing within the
   previous 10 s and then stops, it sends one ordinary media-button PLAY to resume that app.
   This can be turned off.

**Two kinds of car.** In the Audi, music goes over the car's own Bluetooth (`RS5`). The Audi's
Android Auto box doesn't carry music, so it isn't listed. In the 4Runner, the Android Auto
box (`XDCPA73W`) carries music itself. Its Bluetooth audio connects first. Once Android Auto is
up, the phone drops that Bluetooth audio on purpose and sends music through Android Auto
instead (remote submix). Boxes on the box list count as "the car" in two cases: while their
Bluetooth audio is connected, or while Android Auto is connected and the box's call link (SCO)
is still up. When a box's Bluetooth audio drops during the start, the app keeps watching for
20 s more, because that handover pauses the player.

Android Auto's state comes from the same provider androidx `CarConnection` reads
(`content://androidx.car.app.connection`). The app listens for Android Auto's update broadcast,
and also polls once a second for 2 minutes after the car's Bluetooth connects. It tracks
playback with `AudioManager.registerAudioPlaybackCallback`, which covers every user and profile,
including cloned apps.

It never presses play unless music would reach the car, as above, so nothing starts in your
pocket. If you pause within the first 25 s (or 15 s after Android Auto connects), it will
start Spotify again; switching to another app is respected, as above. After that window it
leaves playback alone.
It needs no root. Notification access is required so the system keeps the app running and so
it can see media sessions. The only part of a notification it reads is the media session a
media notification points to; it never reads their text. The app to start, the recent apps and
their time limit, and the device names can be changed in the app.

## Install

1. Install `AAResume-<version>.apk` from the releases page.
2. Open **AA Resume**, tap **Open notification access** and allow AA Resume.
3. Set the names to match your car. **Bluetooth media devices** is the car's own Bluetooth
   name as Android shows it under connected devices (default `RS5`). **Android Auto boxes** is
   for a wireless Android Auto box that carries music itself (default `XDCPA73W`); leave it
   blank if you don't have one. Change the recent apps or the minutes if you like (blank list
   = always Spotify). Tap **Save**.

The app shows a log of recent events, which you can review after a drive. The same lines
appear in logcat under the tag `AAResume`.

Needs Android 13 or later and no root. Tested on a Motorola Razr Fold 2026 running Android 16,
with Spotify and wireless Android Auto in an Audi (car Bluetooth plus an aftermarket Android
Auto box) and a Toyota 4Runner (Android Auto box only).

## Build from source

No Gradle: JDK 17+ and the Android SDK (android-36 platform, build-tools 37.0.0).

```bash
./build.sh
adb install -r aa-resume.apk
adb shell cmd notification allow_listener com.trydent.aaresume/.ResumeService
```

## Testing without the car

```bash
adb shell am broadcast -a com.trydent.aaresume.SIMULATE -n com.trydent.aaresume/.DebugReceiver
```

This pretends Android Auto just connected; add `--es event bluetooth` to pretend the car's
Bluetooth connected instead. Either way it skips the Bluetooth-device check; add
`--ez any_device false` to keep the check. For a warm start: send `event bluetooth` (Spotify
starts), then `event aa`, then `adb shell cmd media_session dispatch pause` within a few seconds.
The app should press play again about 1.5 s later.

## Uninstall

Uninstall the app normally. It changes no system settings.

## License

Copyright (C) 2026 Henry Tryban

AA Resume is free software: you can redistribute it and/or modify it under the terms of the
[GNU General Public License, version 3](LICENSE). Anyone who shares this app or a version of it
must share its full source under the same license. Versions before this license change
(commit `c67fa99` and earlier) were released under the MIT License.

### Name and icon

The license covers the code, not the AA Resume name or its icon. Use them only to refer to this
app or in unmodified builds of it. If you publish a modified version, give it a different name,
icon and application ID so it isn't mistaken for this app.

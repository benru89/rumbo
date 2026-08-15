# Rumbo

A run tracker for the TicWatch Pro 3, written because the watch's GPS was fine and
something else was throwing the fixes away.

https://www.reddit.com/r/TicWatch/s/XZBGb0ylMW



<p align="center">
  <img src="docs/rumbo.jpeg" width="200" alt="Rumbo">
  <img src="docs/01-stats.png" width="200" alt="Warming up">
  <img src="docs/03-runs.png" width="200" alt="Route map">
  <img src="docs/04-summary.png" width="200" alt="Run summary">
</p>

## The chip was fine all along

For months I was sure the GPS in my TicWatch was dying. Leave the phone at home, go for a run,
and the stock app would sit on *Preparing* until I gave up. Google Fit did the same. Every forum
thread said reboot, clear data, factory reset. I did all three, more than once.

Before buying a new watch I wrote a small app to look at the raw satellite data. The numbers were
not what I expected: **9.4 seconds to first fix, twenty-something satellites, 40 dB-Hz, six metres
of accuracy**. That is a healthy receiver.

Then this turned up in logcat:

```
fused: blocked - too old
fused: blocked - non-monotonic
```

Google Play Services was rejecting every position the watch produced. Fitness apps ask the fused
location provider, fused says no, and the app waits forever with a perfectly good GPS running
underneath it. Read `LocationManager` directly, the old boring way, and everything works.

So I kept the watch and wrote this instead. *Rumbo* means bearing, or heading, in Spanish.

## What it does

- **Records runs** from raw `LocationManager` at 1 Hz, with heart rate, into GPX.
- **Warms up before you start.** Opening the app starts the receiver without recording. The button
  is amber while it settles and green once there are 4+ satellites and accuracy is under 15 m, so
  the first metre you record is already correct. Gives up after 10 idle minutes.
- **Drives the low-power screen.** The Pro 3's monochrome panel shows distance, pace, time, heart
  rate and climb while the OLED sleeps.
- **Barometric elevation**, not GPS altitude, which wanders enough to invent hundreds of metres of
  climb on a flat run.
- **Uploads to Strava through Garmin Connect** (see below).
- **A web companion served by the watch** — run list, map, pace per kilometre, heart rate graph and
  GPX download, from any browser on the same Wi-Fi. No phone app, no pairing.

<p align="center">
  <img src="docs/03-runs.png" width="200" alt="Run list">
  <img src="docs/05-summary-map.png" width="200" alt="Route over map tiles">
  <img src="docs/07-upload-btn.png" width="200" alt="Upload button">
</p>

## Why Garmin and not Strava

Strava's upload API answers this to anyone without a paid API tier:

```
403 - Application / Status / Inactive
```

Login works, tokens are issued, uploads are refused. Garmin Connect takes activity files for free,
and if you link Strava inside Garmin's settings it forwards new activities automatically. So the
watch signs in to Garmin, converts the run to TCX (heart rate survives that; it usually gets
dropped when Garmin imports a GPX) and uploads it there.

Upload is a button on the summary screen, not automatic. Runs finish outdoors where there is no
Wi-Fi, so an automatic attempt would fail almost every time.

Garmin's endpoint is not a documented API. It is the same one every open source Garmin tool uses,
and it could stop working one day.

## Install

Grab the APK from [Releases](../../releases) and sideload it:

```bash
adb connect <watch-ip>:5555
adb install rumbo-<version>.apk
```

The watch needs Developer options with **ADB debugging** and **Debug over Wi-Fi** enabled.

Then on the watch: **Settings → Connect to Garmin**, and make sure Strava is linked in Garmin
Connect → Settings → Connected Apps.

## Build

```bash
./setup-sdk.sh                  # first time only, installs the Android SDK
./gradlew assembleDebug
WATCH=<watch-ip>:5555 ./run.sh  # build, install, tail the log
```

Release builds are signed from `~/.config/gnss-diag/keystore.properties`. Without that file the
release build is unsigned and only debug builds work, which is fine for development.

## Helper scripts

Optional, for uploading from a PC instead of the watch:

```bash
./push-garmin-config.sh <watch-ip>:5555   # sign in on the PC, push tokens to the watch
./upload-to-strava --latest <watch-ip>:8080   # pull the newest run and upload it
```

They need `garminconnect` from PyPI; the scripts create the virtualenv themselves.

## What it does not do

- No auto-pause, no intervals, no training load. It records a run, shows it, uploads it.
- The low-power screen only works on this watch. It uses a private Mobvoi service, and anywhere
  else it simply will not connect, and the app carries on without it.
- Newer Wear OS versions fixed the fused location bug, so on a modern watch none of this is
  necessary.

## Technical

| | |
|---|---|
| Platform | Wear OS 2 and 3, minSdk 26, targetSdk 28 |
| Location | Raw `LocationManager`, GPS provider, 1 Hz |
| First fix | 9-22 s warm, around 34 s cold |
| Sensors | GNSS, optical heart rate, barometer |
| Files | GPX with heart rate extensions, TCX for upload |
| Companion | HTTP server on the watch, port 8080, no auth |
| Size | 1.7 MB, no third party libraries |

The companion server has no password. That is fine on a home network and it is why it is off by
default and shuts itself down after ten minutes idle.

## Licence

MIT. See [LICENSE](LICENSE).

Map tiles © OpenStreetMap contributors. Screenshots use a sample track.

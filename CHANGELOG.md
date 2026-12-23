# Changelog

## 0.0.3-alpha

From the second day on a real phone (Xiaomi 15T Pro). Everything builds and passes its tests, the stitching also a
check against a known scene, and a run on the emulator; on a phone it is yet to be seen.

- **120 fps video no longer stops.** A rate the camera does not list was asked for as "up to 60", so 60 arrived, the
  trial failed and the camera was restarted in the middle of the recording. The rate is now asked for exactly, as the
  phone's own camera does, it is judged within half a second, and a recording that has begun is never interrupted:
  the verdict waits until it ends.
- **Slow motion by what really arrives.** The file used to be stretched by the rate asked for (240 to 30, eight
  times) whatever came in; in dim light a phone delivers 120, 60 or fewer frames a second under the name of 240, and
  the result played at a few frames a second. The app now counts the frames, slows the file by exactly that and
  spaces them evenly, so every frame plays for a thirtieth of a second. The rate is shown while recording. Fewer than
  45 frames a second: saved at normal speed with a message. The mains' flicker filter is off in slow motion, as it
  caps the rate.
- **Sphere, Wide and Fisheye in a dark space.** The live picture sits small in the middle; every frame taken stays
  where it was shot and moves with the phone, so you see what is covered and what is not.
- **A new stitcher for Sphere, Wide and Fisheye.** The frames are kept and put together at once when the last is in:
  points are matched between all overlapping frames; all directions, the focal length and the lens' bend are solved
  together; each frame's brightness is evened out; the joins run where frames differ least; the picture is mixed in
  five bands of detail. On the test scene the error against the true picture falls to a fifth. Frames are larger
  (up to 2048×1536) and the result up to 26 MP on phones with 8 GB or more. A thing close to the camera, seen from a
  phone that moved, can still be cut by a join.
- **Zoom to 100×.** Settings → General → Zoom reach: the camera's own range, as far as the longest lens goes on its
  own, 100× (default) or 200×. Past the camera's limit the telephoto lens runs alone (50× on the Xiaomi 15T Pro); past
  that the app enlarges the picture, in the viewfinder and in the photo. Videos, RAW and HEIC files are not enlarged.
  In Photo, Pro, Moon, Street and Video.
- Device support: "Slow motion from any video" for trying out the slowing down on a camera without high speed.

## 0.0.2-alpha

Fixes from the first day on a real phone (Xiaomi 15T Pro). They build and pass their tests and a run on the
emulator; on a phone they are yet to be seen.

- **RAW follows the lens.** With RAW on, a camera of several lenses stayed on its main one whatever the zoom. The
  zoom now picks the lens for RAW too: at .6× the DNG comes from the ultra wide lens, at 5× from the telephoto. A lens
  that gives no RAW is said so once and the main lens is used.
- **Zoom keeps up with the finger.** The zoom slider and pinch lagged behind and went on moving after the finger had
  stopped: the phone was asked about its maker's extensions on every step (seconds each time), and every touch event
  sent a request of its own. Both are gone: the answers are kept, and only the newest zoom is sent.
- **60 and 120 fps video.** The frame rate chip offers 60 and 120 also where the camera does not list them, marked
  "try": the app records nothing until it has measured that the rate really arrives, keeps it if it does and says so
  if it does not. For the Xiaomi 15T Pro, 4K at 60 and 120 fps and 1080p at 60 fps are known and offered at once.
  "Highest" still means the largest picture first.
- **Night stays on the Photo tab.** In the dark Photo takes Night on without leaving its tab: the mode bar and the top
  bar stay as they are, a small moon shows it, and a tap on the moon takes Night off for that scene.
- **Search in Settings.** A search field on the first page of the settings finds a setting on any page; what is found
  can be changed right there, and the line above it leads to its page.
- **Photo Sphere, wide angle and fisheye take their frames.** They waited for the phone to be held more still than a
  hand can hold it, so no frame was ever taken. The stillness is now measured properly, the bar is set by what would
  blur the frame, and it comes down the longer the dot is held.
- **Saving a report.** "Save the report" writes straight into Download/OSS Focus and says so when the file is
  complete. Leaving the app right after no longer leaves an empty file behind; "Save the report as…" still asks for
  the place. A second report is packed in under a second.
- RAW no longer logs an error for every photo on phones whose data the system's DNG writer refuses; the app's own
  writer is used from the second time on.
- The log is written out whenever the app leaves the screen, so a report made after a crash holds its last lines.
- Device support has a "Pretend it is dark" switch for trying Night in Photo by daylight.
- The launcher icon has PNG versions for launchers that take no adaptive icon.

## 0.0.1-alpha

The first version in the F-Droid repository at droid.elevated.red. An alpha: it has been run on an emulator and on
one phone (Xiaomi 15T Pro), and much of it has not been seen on a real phone yet.

- **14 modes**: Photo, Pro, Night, Portrait, Hi-Res, Video, Slow-mo, Time-lapse, Long exposure, Street, Panorama
  (also Photo Sphere, wide angle and fisheye), Documents, Moon and Dual view. The mode bar can be rearranged.
- **Every lens the phone has** on one zoom control (slider or wheel), also cameras the phone hides from other apps
  where they answer; hold a lens button to stay on that lens.
- **Photos**: the largest size the phone hands out, HDR, Ultra HDR, HEIC or lossless PNG, RAW (DNG) with zoom crop
  and multi-frame merge, burst, timed burst and intervalometer, motion photos, looks, watermark, tilt-shift.
- **Video**: up to the phone's largest size and frame rate, HEVC, 10-bit HDR, flat profile with a viewing table,
  horizon lock, auto framing, Pro video, teleprompter. Hold the record button to film, slide to zoom.
- **Aids**: focus peaking, zebra, histogram, waveform, grid and level, tracking focus, face and eye focus.
- **The top bar and the menu are yours**: move any item between the left side, the right side and the menu.
- **Any phone**: defaults are the maximum of what the phone reports; a self-check on first start drops what does
  not work. Maker-specific features come from recipes and device profiles (`docs/PROFILES.md`).
- **Fine-tune**: an active test and a feature hunt whose report (a zip) shows what a phone can do, so support for
  it can be added.
- No internet permission, no ads, no tracking.

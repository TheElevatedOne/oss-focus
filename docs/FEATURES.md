# Features

What the camera apps of four makers offer, and where OSS Focus stands on each point.

The four columns come from the apps' own texts, read with `tools/apk-mine/`: Xiaomi camera 6.7, Oppo camera 3.303,
Samsung camera 17.5 and Google Camera 11.3. "yes" means the app mentions the feature; a dash means that build does
not mention it, not that the phone cannot do it.

OSS Focus states:

| State | Meaning |
|---|---|
| Done | In the app now |
| Partly | In the app, with the gap named in the note |
| Phase N | Planned in that phase of the roadmap |
| Left out | Not planned: it does not make the picture itself better, needs an online service, or belongs to another maker |

## Table

### Photo

| Feature | Xiaomi | Oppo | Samsung | Google | OSS Focus | Note |
|---|:-:|:-:|:-:|:-:|---|---|
| Full resolution photos (48 to 200 MP) | yes | yes | yes | yes | Done | Where the camera lists it; the feature hunt tries the makers' ways for the rest; failing that, Hi-Res builds the size from several frames |
| RAW / DNG | yes | yes | yes | yes | Done | With zoom crop |
| Lossless photos (PNG) | – | – | – | – | Done | The picture before anything is compressed, at the largest ordinary size; what the phone only gives as a finished JPEG stays one |
| Multi-frame RAW (Expert RAW, Ultra RAW) | yes | yes | yes | yes | Done | RAW frames are lined up tile by tile, coarse to fine, and stacked |
| Manual mode | yes | yes | yes | yes | Done | Pro: ISO, shutter, focus, white balance, three stored sets |
| HDR photos | yes | yes | yes | yes | Done | The phone's own HDR, or the app's bracket |
| Ultra HDR (gain map) photos | yes | – | – | yes | Done | Where the camera lists the format |
| HEIF | yes | yes | yes | – | Done |  |
| Night mode | yes | yes | yes | yes | Done | The maker's extension, or the app's own stack on every lens |
| Portrait with background blur | yes | yes | yes | yes | Done | The maker's extension, with its blur strength where the phone has one |
| Beauty / face retouch | yes | yes | yes | yes | Done | Photo → Processing → "Phone: face retouch", where the phone has that extension; strength in steps |
| Scene optimiser | yes | yes | yes | – | Done | Photo → Processing → "Phone: automatic": the maker's own scene processing, with focus spot, brightness and flash |
| Wide colour (Display P3) | – | – | – | yes | Done | Where the camera offers it and its own file is saved |
| Filters and looks | yes | yes | yes | yes | Done | With strength |
| Colour styles of a partner brand | yes | – | yes | – | Left out | Other makers' looks are not copied; the app has its own |
| Watermark | yes | yes | yes | – | Done |  |
| Burst | yes | yes | yes | yes | Done |  |
| Timed burst and interval shooting | yes | – | – | – | Done | Timed burst and an intervalometer |
| Motion photo / live photo | yes | – | yes | yes | Done | A silent clip of up to three seconds behind the JPEG, in the form Google Photos plays; "sharpest of three" picks the moment |
| Long exposure, light trails | yes | yes | yes | yes | Done |  |
| Astrophotography, starry sky | yes | yes | yes | yes | Done | Stars in Night: up to four minutes of long exposures laid on each other |
| Moon | yes | – | – | yes | Done |  |
| Macro | yes | yes | – | yes | Done | Switches to the close-focus lens; every other extra camera is under "Other cameras" |
| One photo from every lens in one press | – | – | – | – | Done | "All lenses" in the menu |
| Tilt-shift | yes | yes | – | – | Done | A band or a circle stays sharp, shown live |
| Panorama | yes | yes | yes | yes | Done | A sweep to any of four sides, placed by the rotation sensor and levelled to the ground; without a gyroscope a strip from the picture alone |
| Photo Sphere (360 degrees) | – | – | – | yes | Done | Dots to point at, the frame taken when the phone rests on one; saved with the Photo Sphere note so viewers wrap it round |
| Wide angle panorama | – | – | – | – | Done | A flat picture of about 110 by 100 degrees from a round of frames |
| Fisheye panorama | – | – | – | yes | Done | A round picture reaching past a right angle from its middle |
| Documents, text scanner | yes | yes | yes | yes | Done | Outline, cut-out, three filters |
| QR codes | yes | yes | yes | yes | Done |  |
| ID photo | yes | yes | – | – | Left out |  |
| Stickers, generated or erased content | yes | yes | yes | yes | Left out | Only what makes the picture itself better is in |

### Video

| Feature | Xiaomi | Oppo | Samsung | Google | OSS Focus | Note |
|---|:-:|:-:|:-:|:-:|---|---|
| 8K | yes | – | yes | yes | Done | Where the camera lists it |
| HDR video (HLG, HDR10, HDR10+, Dolby Vision) | yes | yes | yes | yes | Done | Each where the camera lists it and the phone has the encoder; Dolby Vision first, HLG as the way back |
| Log or flat profile | yes | – | yes | – | Done | Pro video → Picture profile → Flat (8-bit, a logarithmic curve for grading) |
| LUT preview | yes | – | yes | – | Done | A viewing table for the viewfinder: ordinary contrast for the flat profile, or a .cube file |
| Stronger stabilisation (super steady) | – | yes | yes | yes | Partly | Every mode the camera lists; makers' own modes: recipes |
| Horizon lock | yes | yes | yes | yes | Done | Up to 15 or 45 degrees or all the way round, cut from a larger stream (4K in, 1080p out) |
| Slow motion | yes | yes | yes | yes | Done | Every size and rate the camera lists |
| Slow motion at 480 / 960 fps | yes | yes | yes | – | Partly | Every rate the camera lists; higher ones through recipes, where the sensor does it |
| Time-lapse, hyperlapse | yes | yes | yes | yes | Done |  |
| Portrait video (background blur) | yes | yes | yes | yes | Partly | Through the maker's own keys where the camera lists them (Xiaomi so far); the app itself does not blur a video's background |
| Night video | – | yes | yes | yes | Partly | Low light boost where the camera has it, and a frame rate that may drop in the dark; makers' own modes: recipes |
| Two cameras at once | yes | yes | yes | – | Done | Dual view: front and back where the phone runs them together, or two lenses of one camera; video and photo, small picture or split |
| Manual video (Pro video) | yes | yes | yes | – | Done |  |
| Microphone choice, audio zoom | yes | yes | yes | yes | Done | Phone, plugged-in or wireless microphone; which way it listens; sound follows the zoom; level shown while recording |
| Teleprompter | yes | – | – | yes | Done |  |
| Auto framing | yes | – | yes | – | Done | The picture goes with the faces the camera reports, up to 2x closer |
| Hold the record button to film | – | – | yes | – | Done | A tap starts and stops as ever; held, it films until let go, and sliding off the button zooms. Volume keys and the movable shutter too |

### Tools

| Feature | Xiaomi | Oppo | Samsung | Google | OSS Focus | Note |
|---|:-:|:-:|:-:|:-:|---|---|
| Focus peaking | yes | – | yes | yes | Done |  |
| Zebra / exposure warning | yes | – | yes | – | Done |  |
| Histogram | yes | yes | yes | – | Done |  |
| Waveform | yes | – | – | – | Done | In Pro and while filming |
| Tracking focus | yes | yes | yes | yes | Done | Focus and exposure go with what was tapped |
| Face and eye focus | yes | yes | – | – | Done | Faces and eyes are marked where the camera reports them |
| Torch brightness | – | – | – | – | Done | In steps, on phones whose torch has them for other apps |
| Grid and level | yes | yes | yes | yes | Done |  |
| Timer | yes | yes | yes | yes | Done |  |
| Screen flash, fill light | yes | yes | – | – | Done |  |
| Voice, palm or smile shutter | yes | yes | yes | yes | Partly | A clap or a loud word takes the photo; no palm or smile shutter (that would need a trained model) |
| Extra movable shutter button | yes | – | yes | – | Done |  |
| Volume keys, remote shutter | yes | yes | yes | yes | Done | Volume keys as shutter, zoom or exposure; remotes that send them |
| Quick launch, pocket mode | yes | yes | yes | – | Done | Quick settings tile, launcher shortcuts to Video and Selfie, pocket mode |
| Location tags | yes | yes | yes | yes | Done |  |
| Mirrored selfies | yes | yes | yes | – | Done |  |
| Lens distortion correction | yes | yes | – | – | Done |  |
| Stay on one lens (no automatic switching) | – | – | – | – | Done | Hold a lens button down; RAW then comes from that lens |
| Shot suggestions | yes | yes | yes | yes | Left out |  |
| Online look-up (Lens, translate) | yes | yes | yes | yes | Left out | Needs an online service |
| Editable mode bar | yes | yes | yes | yes | Done |  |
| Movable top bar and menu items | yes | yes | yes | – | Done | Left side, right side or menu, per kind of mode |

## More than the camera lists

A phone's own camera app often gets sizes and frame rates that the camera does not list for other apps. OSS Focus
keeps the makers' ways to them as recipes in `app/src/main/assets/recipes/` and tries them on the phone:
**Settings → Fine-tune → Run the feature hunt**. What works is used from then on; the result goes into the report.

| Recipe | Phones | Gives | Read from |
|---|---|---|---|
| `mtk-hfps` | MediaTek | 60 fps and more above 1080p in an ordinary recording | Xiaomi camera 6.7 |
| `mtk-remosaic` | MediaTek | Full sensor photo through the remosaic hint | Xiaomi camera 6.7 |
| `xiaomi-ultrapixel` | Xiaomi | Full sensor photo in the session type of the 50 / 108 / 200 MP mode | Xiaomi camera 6.7 |
| `xiaomi-remosaic` | Xiaomi | Full sensor photo through the remosaic key in an ordinary session | Xiaomi camera 6.7 |
| `xiaomi-video-blur`, `xiaomi-video-blur-front` | Xiaomi | Background blur in video, switched on from the menu | Xiaomi camera 6.7 |
| `xiaomi-algo-video-blur`, `xiaomi-algo-video-blur-front` | Xiaomi with a MediaTek chip | The same, by the key names those phones list | A 15T Pro's fine-tune report |
| `xiaomi-beauty` | Xiaomi | Skin smoothing (**Beautify**), switched on from the menu | Xiaomi camera 6.7 |

None of them is confirmed on a phone yet. The last three are effects: they are not hunted for but offered as
controls wherever a camera lists their keys, and only a look at the picture tells whether the phone acts on them. The format is in [PROFILES.md](PROFILES.md#recipes).

## Regenerating the table

```sh
python3 tools/apk-mine/mine.py <app.apk> --aapt2 <build-tools>/aapt2 --out ref/mine/<maker>.json
python3 tools/apk-mine/matrix.py tools/apk-mine/features.json Xiaomi=ref/mine/xiaomi.json Oppo=ref/mine/oppo.json \
    Samsung=ref/mine/samsung.json Google=ref/mine/google.json
```

The apps themselves and everything unpacked from them stay in `ref/`, which is not part of the repository.

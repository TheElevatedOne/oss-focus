# Device profiles

OSS Focus has two ways of working:

- **Compatibility mode** (default). Only documented Android camera APIs, only the cameras Android lists.
  Works on every phone, but may miss lenses or sensor modes the maker hides.
- **Fine-tune mode** (compatibility mode off). Hidden camera ids are probed, and a *device profile* can add
  what the phone needs: extra lenses, the right zoom steps, a full-resolution size, vendor tags.

A profile is one JSON file. Bundled profiles live in `app/src/main/assets/profiles/`; a profile imported on the
phone (Settings → Fine-tune → Import a profile) overrides them, so a profile can be tried without rebuilding.

## Writing a profile

1. On the phone: Settings → Fine-tune → **Run the active test**, then **Share the report**.
2. Unzip the report. `probe.json` lists every camera (also hidden ids and the physical cameras behind a logical
   one) with all characteristics, stream sizes, request/result/session keys (vendor tags included) and
   extensions. `active.json` shows which stream layouts and captures really worked and how long they took,
   with a full capture result per camera.
3. Write the profile, import it, check the lens buttons and modes. Turn on *Live numbers in the viewfinder* to
   see which physical lens is active.
4. When it works, add it to `assets/profiles/<maker>_<device>.json`.

A draft can be made from the report itself:

```sh
python3 -I tools/profile-from-report/make.py report.zip -o app/src/main/assets/profiles/<maker>_<device>.json
```

It fills in the hidden cameras that streamed in the active test, where each stand-alone lens starts, slow motion,
what failed, and what the feature hunt found. What has to be checked by hand is written into `notes`, and the
draft says `"tested": false` until that is done.

## Format

```json
{
  "name": "Example Phone 12",
  "match": { "manufacturer": "example", "device": "ex12|ex12pro" },
  "notes": "Tele is hidden id 3; 108 MP needs the remosaic tag.",

  "extraCameraIds": ["3"],
  "hideCameraIds": ["4"],
  "primaryBack": "0",
  "primaryFront": "1",
  "lensBase": { "2": 0.6, "3": 5.0 },
  "highRes": { "0": "12000x9000" },
  "disable": ["zsl"],

  "sessionTags": {
    "hires": [ { "key": "com.example.remosaic.enabled", "type": "byte", "value": 1 } ]
  },
  "requestTags": {
    "all":   [ { "key": "com.example.scene.detect", "type": "int", "value": 0 } ],
    "night": [ { "key": "com.example.multiframe.count", "type": "int", "value": 8 } ]
  }
}
```

| Field | Meaning |
| --- | --- |
| `match` | Regular expressions (whole string, case-insensitive) on `manufacturer`, `brand`, `model`, `device`, `product`, `hardware` from `probe.json` → `build`. All given fields must match. An empty `match` never matches. An imported profile is used regardless of `match`. |
| `extraCameraIds` | Camera ids to use although Android does not list them. |
| `hideCameraIds` | Camera ids to ignore (depth sensors, duplicates). |
| `slowMotion` | Slow motion size and rate to try first, as `"WxH@fps"` (e.g. `"1280x720@120"`); the others stay as fallbacks. |
| `primaryBack`, `primaryFront` | The camera that is "1×" for that side. Default: the first one Android lists. |
| `lensBase` | Camera id → zoom factor at which that camera starts. Default: computed from focal length and sensor size. |
| `highRes` | Camera id → still size for the Hi-Res mode, `WIDTHxHEIGHT`. Default: the largest size the camera reports, full-sensor pixel mode included. A size the camera does not list is tried as an experiment (JPEG, then YUV), with the largest listed size as the way back. |
| `disable` | Features to switch off: `zsl`, `extensions`, `hdr` (the app's exposure bracket), `scenehdr` (the phone's HDR scene mode), `ultrahdr`, `maxres`. |
| `makerOnly` | Sentences about what only the maker's own camera app gets on this phone. Shown under **Settings → This phone**. |
| `sensor` | The real pixel count of the sensor behind a camera id, as `"0": "8192x6144"`, where the camera itself reports the binned size. Hi-Res then says "Full sensor from N frames" instead of "Twice the size from N frames". |
| `tested` | `false` for a profile written from the maker's app alone, before a phone of this model confirmed it. Default `true`. |
| `found` | What the feature hunt found on a phone of this model: camera id → list of `{ "recipe": id, "size": "WxH", "fps": N }` (`fps` only for frame rates). Used until the phone has run the hunt itself. |
| `recipes` | Recipes that belong to this model, in the format of [Recipes](#recipes). They go before the shipped ones of the same `id`. |
| `sessionTags` | Keys set as session parameters, per scope. |
| `requestTags` | Keys set on every request, per scope. The scope `<mode>.still` (e.g. `hires.still`) applies to photo requests of that mode only. |

Scopes: `all`, `photo`, `pro`, `night`, `portrait`, `hires`, `video`, `slowmo`, `timelapse`.

Tag `type`: `byte` (also for booleans), `int`, `long`, `float`, `double`, `byte[]`, `int[]`, `long[]`, `float[]`,
`string` (sent as zero-terminated ASCII bytes).
Take key names and types from `requestKeys` / `sessionKeys` in `probe.json`; a wrong type is logged
(turn on *Verbose log*) and skipped. Vendor tags need Android 10 or newer.

## Recipes

A recipe is one maker's way to something the camera does not list for other apps: the full sensor as a photo
size, or a frame rate above the listed ones. Recipes are not tied to a model. Each names the keys a camera has
to list, so it is tried on every phone of that maker or chipset.

Shipped recipes are in `app/src/main/assets/recipes/<maker>.json`; a profile can carry its own under `recipes`.

```json
{
  "format": 1,
  "maker": "MediaTek",
  "source": "Where the keys and values were read from",
  "recipes": [
    {
      "id": "mtk-hfps",
      "kind": "video-rate",
      "title": "60 fps and more above 1080p in an ordinary recording",
      "needs": {
        "session": ["com.mediatek.streamingfeature.hfpsMode"],
        "characteristics": ["com.mediatek.streamingfeature.availableHfpsMaxResolutions"]
      },
      "sessionTags": [{ "key": "com.mediatek.streamingfeature.hfpsMode", "type": "int", "value": 1 }],
      "video": { "table": "com.mediatek.streamingfeature.availableHfpsMaxResolutions" }
    }
  ]
}
```

| Field | Meaning |
|---|---|
| `id` | Unique name; it appears in logs, in `hunt.json` and on **Settings → This phone**. |
| `kind` | `still-size` (a photo size above the listed ones), `video-rate` (a frame rate above the listed ones) or `effect` (a maker's own processing that request keys switch on). |
| `title` | One line for people. |
| `needs` | Key names the camera has to list, under `request`, `session` and `characteristics`. At least one is required; a recipe without `needs` is never tried. |
| `sessionType` | The session type (operating mode) to create the session with. Default `0`, an ordinary session. |
| `sessionTags` | Tags set as session parameters. |
| `requestTags` | Tags set on every request of the session. |
| `stillTags` | Tags set on the photo request only. |
| `still.sizes` | For `still-size`: sizes to ask for. `"array"` is the reported pixel array, `"array*2"` twice that per side (quad sensors report the binned array), `"WxH"` a fixed size. Only sizes at least 30 % above the largest listed one are tried. |
| `video.table` | For `video-rate`: an `int[]` characteristic of width, height, rate triples that the camera carries itself. |
| `video.entries` | For `video-rate`: fixed targets as `"WxH@fps"`. |
| `slot` | For `effect`: the control it appears as. `"blur"` is **Background blur** in Video, `"beauty"` is **Beautify**. One effect a slot is offered for a camera. |
| `modes` | For `effect`: where it is offered: `"photo"`, `"portrait"`, `"video"`. |
| `facing` | For `effect`: `"back"` or `"front"`; left out, both. |
| `level` | For `effect`: the maker's strength key as `key`, `type`, `min`, `max`. The control's Low / Medium / High (25, 50, 85 of 100) are scaled into that range. |

Tags use the `key` / `type` / `value` form of `requestTags` above. The type `auto` is for a key whose type is not
known: byte, int, float and int[] are tried in turn, and the camera only takes its own.

### What the feature hunt does with a recipe

**Settings → Fine-tune → Run the feature hunt** opens every camera and, for each recipe whose keys it lists:

- `still-size`: takes one photo of each target size. It counts when the JPEG really has that many pixels and its
  finest detail is more than a scaled-up picture would have. The measure is in `hunt.json` as `detail`:
  below 0.20 is taken for scaled up, from 0.33 on for real, in between and in plain scenes it is `unsure`.
  An ordinary photo of the same scene is measured first, as `reference`.
- `video-rate`: runs a display stream and an encoder stream of the target size for about three seconds. It counts
  when the frames arrive at 93 % of the rate or more. `plainFps` is the rate without the recipe.

An `effect` is not hunted for: whether the phone blurs a background or smooths skin when its keys are set, only
a look at the picture tells. Where a camera lists the keys in `needs`, the control is offered in the menu behind
the top bar's arrow, and its `requestTags` and the `level` key go on every request while it is on.

What counts is stored on the phone and used at once: a photo size becomes the largest choice in Photo, Pro,
Street and Moon, a frame rate is offered for its video size. Unsure finds are only used with
**Use what could not be confirmed** switched on. A find that fails later in real use is dropped again.
The results are forgotten when the system is updated.

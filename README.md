# TeleScan

A free 3D scanner for Android that works from ordinary photos. Walk around an object, and TeleScan builds a 3D model of it on the phone. No markers, dots or reflective targets, no depth sensor, no motion sensors, no account and no internet permission.

**Download:** https://github.com/harborapps/TeleScan/releases/latest/download/TeleScan.apk (Android 8 or newer)

The first test phone is a T-Mobile REVVL 7 Pro 5G, but nothing in the app is specific to it.

## Scanning

1. Put the object on something with a pattern, such as newspaper. For exact size, lay a ruler or tape measure beside it.
2. Tap **Start scanning**. Focus, exposure and colour lock, and photos are taken for you as you move.
3. Walk one slow lap level with the object, then one from higher up looking down. 40 to 80 photos is typical.
4. Tap **Build**. You can leave the app while it works.
5. Set the size, clean up, then print it or export it.

Keep the object still and move the phone. A turntable won't work unless the background is completely plain.

## Getting the size right

Photos alone give the right shape but not the size, so TeleScan needs one known length.

| Method | How | Good for |
|---|---|---|
| Ruler or tape measure | Tap the same two marks in two photos and type the distance | Most scans |
| Calipers | Measure the object, tap the two faces on the model and type the reading | Parts that have to fit |
| Focus distance | Automatic after the phone is calibrated once | A rough size only, easily 10% off |

Caliper readings overrule ruler readings. With several readings, they are averaged and the app shows how far they disagree. Inch fractions like `2 5/8` work.

**Phone calibration** is a normal scan with a ruler in it. It works on any phone because the lens is solved from the photos themselves: focal length, distortion and optical centre. Later scans start from the learned values and keep refining them.

## Weak spots

**View > Weak spots** colours the model by how well each area was seen. Yellow was seen by few photos, and red was filled in rather than measured. Use **Options > Add photos**, take a few slow close shots of those places, and build again.

## Printing

The **Print** tab slices on the phone and saves G-code. It does walls, solid top and bottom skins, grid infill, supports, a skirt or brim, slower small layers for cooling, and a layer-by-layer preview.

| Printer | Bed | Notes |
|---|---|---|
| Artillery Sidewinder X3 Pro | 240 x 240 x 260 mm | Loads the saved bed levelling (`M420 S1`) |
| Snapmaker Original | 125 x 125 x 125 mm | Held to 250 °C nozzle and 80 °C bed |
| Other printer, 220 mm bed | 220 x 220 x 250 mm | Safe general settings |
| My printer | Anything | Set the size, limits, start and end G-code yourself |

It writes standard Marlin G-code, which Marlin and Klipper printers run. For Bambu Lab and other printers with their own file type, export 3MF and open it in their slicer.

**No G-code from TeleScan has been run on a real printer yet.** Stay with the first print, and check that the bed and nozzle heat to what you chose and the first layer goes down properly.

## Export

| File | For |
|---|---|
| 3MF | Printing. Sealed, in real millimetres, flat on the bed |
| STL | Any slicer |
| STEP | CAD (FreeCAD, Fusion). A solid whose flat sides are real, selectable faces. Curved areas are many small flat facets, not true cylinders |
| Light OBJ | Editing in Blender or Tinkercad, about 20,000 triangles |
| GLB | Viewing and sharing, full colour |
| PLY | Measuring in CloudCompare, every point |

**Make flat sides truly flat** finds flat areas, levels them, and sharpens the edges where they meet. Turn it off for organic shapes.

## How accurate is it?

Measured on a simulated scan (40 photos at 1600 x 1200 with sensor noise, lens distortion and a wrong starting focal length) of a 60 x 40 x 50 mm part whose true shape is known:

| | Normal texture | Very faint texture, more noise |
|---|---|---|
| 90% of the surface within | 0.13 mm | 0.36 mm |
| Caliper tool on 60 mm faces | 60.03 mm | 60.12 mm |
| Ruler sizing error | 0.02% | 0.12% |

Real phones will do worse: rolling shutter, focus, motion blur and lighting aren't simulated. **0.5 mm is a target, not a promise.** To check a scan, size it with one caliper reading and measure a second place.

## Limits

- Shiny, see-through and perfectly plain surfaces don't scan. A dusting of dry shampoo or foot powder helps.
- The underside isn't captured. It's closed flat where the object met the table.
- Very thin edges come out slightly rounded.

## How it works

`engine/` is portable C++17 with no Android code. It bundles Eigen (MPL2) for maths and Clipper2 (Boost licence) for polygon offsets in the slicer.

- `keypoints`, `geometry`, `sfm`: SIFT features, five-point and P3P solvers, incremental structure from motion, bundle adjustment with a self-calibrating lens
- `mvs`: coarse-to-fine PatchMatch stereo, cross-checked between photos
- `mesh`: sparse signed-distance fusion, surface nets, table removal, hole closing, export
- `part`: flat-side detection, triangle reduction, STEP and 3MF
- `slicer`: the print planner and G-code writer
- `guide`: live tracking that decides when to take the next photo
- `tools/simulate.cpp`: the accuracy test

`app/` is Kotlin, Jetpack Compose and Camera2. While scanning it turns off optical and video stabilisation, holds focus and white balance, and uses a short shutter where the phone allows it. **Phone > Share camera report** lists every camera the phone exposes, for working out what the extra lenses can do.

## Build

Open in Android Studio, or push to GitHub: every push to `main` builds and publishes a release. The engine alone:

```
cmake -S engine -B b && cmake --build b && b/simulate -d 0
```

### Signing key (TeleScan's own)

Without a key, CI signs with a throwaway one, and each new build won't install over the last. One-time setup:

```
keytool -genkeypair -v -keystore telescan.jks -alias telescan -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 telescan.jks
```

Add these repo secrets: `ANDROID_KEYSTORE_B64` (the base64 text), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` (`telescan`) and `ANDROID_KEY_PASSWORD`. Keep `telescan.jks` backed up and out of the repo.

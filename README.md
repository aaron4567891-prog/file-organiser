<img src="assets/icon.svg" width="64" height="64" alt="">

# File Organiser

An Android app that finds multi-disc PlayStation games on your phone and either:

- **converts them to a single `.pbp`** (one file holding up to 5 discs, popstation format), or
- **writes an `.m3u` playlist** so emulators can swap discs.

## What it supports

| Input                              | M3U | PBP |
| ---------------------------------- | --- | --- |
| `.cue` + `.bin` (single or split-track bins) | ✓ | ✓ |
| Raw 2352-byte `.bin` / `.img` / `.iso` without a cue | ✓ | ✓ |
| `.chd` (v5, the `chdman createcd` default codecs) | ✓ | ✓ |
| Separate per-disc `.pbp` files     | ✓ | — |
| 2048-byte "cooked" `.iso`          | ✓ | — (PS1 needs raw sectors) |

Discs are grouped by name: `Game (USA) (Disc 1)`, `[Disc 2 of 2]`, `- CD1`, `(Disc A)` and so on, including when each disc sits in its own subfolder.

PBP files made here have been booted in **DuckStation** and **RetroArch** (PCSX ReARMed) on an AYN Thor. Other emulators that read PBP should work but are untested. They have no PSP executable inside, so they won't boot on a real PSP.

## Using it

1. Tap **Choose games folder** and pick the folder that holds your PS1 games (subfolders are scanned up to 6 levels deep).
2. Multi-disc games show up already selected. Under **Options** you can turn on single-disc games too.
3. Tap **Make M3U** or **To PBP**. Conversion keeps running in the background with a notification and can be cancelled.

PBP compresses less than CHD, so a PBP made from CHDs is usually bigger (Dragon Valor: 502 MB of CHD became 659 MB). If your emulator reads CHD, an `.m3u` saves space.

Options:

- **Compression** 0–9 (default 6). 0 stores the discs uncompressed.
- **Where to save PBP files**: next to the discs, or another folder you pick.
- **Delete originals after converting to PBP**: off by default, and confirmed every time. The finished PBP is read back and compared with the source first; if anything differs, or the same disc is listed twice, the originals are kept. Playlists are not deleted.
- **Overwrite existing files**: off by default, so existing `.m3u`/`.pbp` files are skipped.

Playlists are always saved next to the discs and use relative paths, e.g. `MGS (Disc 1)/MGS (Disc 1).cue`. A PBP is first written as `Name.pbp.part` and only renamed once it is complete, so a cancelled job never leaves a broken `.pbp`.

## Building

Requirements: JDK 17+ and the Android SDK (compileSdk 36).

```sh
./gradlew assembleRelease      # app/build/outputs/apk/release/app-release.apk
./gradlew testDebugUnitTest    # JVM tests for the converter core
```

Release builds are signed with the key described in `~/.android/file-organiser-signing/signing.properties` (`storeFile`, `storePassword`, `keyAlias`). If that file is missing, they use the debug key, which is fine for sideloading your own build.

## How it works

```
app/src/main/java/com/fileorganiser/
├── core/        plain Kotlin, no Android dependencies, unit-tested
│   ├── CueSheet.kt     cue parser (INDEX 00/01, PREGAP, multi-FILE)
│   ├── ChdFile.kt      CHD v5 reader; checks every hunk's CRC
│   ├── Lzma.kt, Flac.kt  decoders for the CHD codecs
│   ├── DiscLayout.kt   flattens a cue or CHD into one run of 2352-byte sectors
│   ├── DiscSerial.kt   reads SYSTEM.CNF from ISO9660 to get the serial (SLUS00594…)
│   ├── ParamSfo.kt     PARAM.SFO (CATEGORY "ME", TITLE, DISC_ID…)
│   ├── PbpWriter.kt    PBP / PSTITLEIMG / PSISOIMG writer, parallel raw-deflate
│   └── GameScanner.kt  groups files into games, builds playlist lines
├── storage/     Storage Access Framework scanning and file I/O
├── work/        conversion queue and foreground service
└── ui/          Jetpack Compose UI
```

The tests build synthetic discs (a real ISO9660 filesystem, audio tracks, a split-file cue with a PREGAP, and incompressible blocks), convert them, then read the PBP back following the parsers in DuckStation and PCSX ReARMed and compare every sector. `tools/make_test_chd.py` builds the CHD fixture. Set `CHD_TEST_DIR` to a folder of real CHDs to decode and checksum those too.

## Licence

[MIT](LICENSE)

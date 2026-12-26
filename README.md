<img src="assets/icon.svg" width="64" height="64" alt="">

# File Organiser

An Android app that finds disc-based games on your phone and:

- **converts them** between `.pbp` (one PS1 file holding up to 5 discs), `.chd` and `.bin`/`.cue`,
- **extracts archives**, many at once: `.zip`, `.rar`, `.7z` and more,
- **makes zips**, one for each game or one for everything,
- **writes `.m3u` playlists** so emulators can swap discs, and
- **tidies up**: shows duplicate copies, and removes playlists whose discs are gone.

## What it supports

| Input                              | M3U | PBP (PS1 only) | CHD | BIN/CUE or ISO |
| ---------------------------------- | --- | --- | --- | --- |
| `.cue` + `.bin` (single or split-track bins) | ✓ | ✓ | ✓ | already |
| Raw 2352-byte `.bin` / `.img` / `.iso` without a cue (an `.img` uses its `.ccd` if there is one) | ✓ | ✓ | ✓ | already |
| `.chd` (v5; CD images with the `chdman createcd` default codecs, DVD images with deflate or LZMA) | ✓ | ✓ | already | ✓ |
| `.pbp`, one or more discs          | ✓ | merges separate discs | ✓ | ✓ |
| Dreamcast `.gdi` / `.cdi`          | ✓ | — | — | — |
| 2048-byte `.iso` (PS2, PSP, CD games) | ✓ | — | ✓ | already |

Emulators only accept PS1 games as PBP, so other consoles' discs are refused there. CD games for other consoles (Saturn, Sega CD, PC Engine CD…) can still become CHD or BIN/CUE. Not supported: cues with WAV/MP3 tracks, encrypted PBPs from the PlayStation Store, and GameCube, Wii and Xbox ISOs (their emulators can't open CHD).

PS2 and PSP ISOs become DVD CHDs, as `chdman createdvd` makes, and convert back to the identical ISO. An ISO of a CD game becomes a CD CHD, and comes back as BIN/CUE.

Discs are grouped by name: `Game (USA) (Disc 1)`, `[Disc 2 of 2]`, `- CD1`, `(Disc A)` and so on, including when each disc sits in its own subfolder. A second copy of a disc is shown as a duplicate and left alone; a full second copy in another folder is listed as a game of its own.

PBP files made here have been booted in **DuckStation** and **RetroArch** (PCSX ReARMed) on an AYN Thor. Other emulators that read PBP should work but are untested. They have no PSP executable inside, so they won't boot on a real PSP.

### Archives

| Kind | Extensions |
| --- | --- |
| Zip, 7-Zip, RAR (4 and 5) | `.zip` `.7z` `.rar` |
| Split into parts | `.part1.rar`, `.rar` + `.r00`, `.7z.001`, `.zip.001`, `.rar.001` |
| Tar | `.tar` `.tar.gz` `.tgz` `.tar.bz2` `.tar.xz` `.tar.zst` |
| One compressed file | `.gz` `.bz2` `.xz` `.zst` |

An archive holding one file or one folder is extracted next to itself; anything else gets a folder named after the archive. Files get their names only once the whole archive has been read without errors, so a damaged or incomplete archive leaves nothing behind. Not supported: archives with a password, and zips split into `.z01` parts.

The **File browser** button makes zips from any files and folders you tick. With one zip each, files with the same name share a zip, and so do a `.cue` or `.gdi` and its tracks. **Select all** leaves saved games (`.srm`, `.sav`…) out, because emulators look for them next to the game. Zips suit cartridge games; most emulators can't open disc games in a zip, so use CHD for those.

Leave the zips of arcade sets (MAME, FBNeo) alone: those emulators need them zipped.

## Using it

The menu has five sections: along the bottom in portrait, at the side in landscape.

- **Games**: your games. Search, filter, tap to select, or use the arrow to see a game's files. Once something is selected, **M3U** makes playlists and **Convert** lets you pick a format.
- **Archives**: the archives in your folder. Select some, or all of them, and tap **Extract**. **File browser** makes new ones; its originals are only deleted if you ask for it, after each zip has been read back. With **Delete archives** on, an archive is removed once everything is out of it; if the app can't be sure that it was complete, or it holds links, the archive is kept.
- **Tidy up**: broken playlists, duplicate discs, and games found in more than one folder.
- **Activity**: what's converting now and how earlier jobs went. Conversion carries on in the background with a notification and can be cancelled.
- **Settings**: folders, compression, replacing files and deleting originals.

To start, tap **Choose games folder** and pick the folder that holds your games (subfolders are scanned up to 6 levels deep). Then use **Select all** to convert or extract everything in it.

The built-in file browser shows internal storage and SD cards. Tap **Use this folder** for a whole folder, or tick single games or archives to have just those selected; the folder button in **Games** and **Archives** opens it again. It needs Android's "all files access" permission. Without that, **Use Android's picker instead** still works, for everything except making zips.

PBP compresses less than CHD, so a PBP made from CHDs is usually bigger (Dragon Valor: 502 MB of CHD became 659 MB). If your emulator reads CHD, an `.m3u` saves space.

Settings:

- **Compression** 0–9 (default 6). 0 stores the discs uncompressed. For CHD, 1–3 use deflate and 4–9 use LZMA (slower, smaller).
- **Save converted files**: next to the discs, or another folder you pick.
- **Delete originals**: off by default, and confirmed every time. The new files are read back and compared with the source first; if anything differs, the originals are kept. Playlists that only list deleted files go too.
- **Replace existing files**: off by default, so files that already exist are skipped.

Playlists are always saved next to the discs and use relative paths, e.g. `MGS (Disc 1)/MGS (Disc 1).cue`. New files are first written as `Name.part` and only renamed once complete, so a cancelled job never leaves a broken file.

If playlists are found whose every disc is gone, **Tidy up** lists them and deletes them after you confirm. Playlists that point outside the games folder are never touched.

## Building

Requirements: JDK 17+ and the Android SDK (compileSdk 36).

```sh
./gradlew assembleRelease      # app/build/outputs/apk/release/app-release.apk
./gradlew testDebugUnitTest    # JVM tests
./gradlew connectedDebugAndroidTest  # extractor tests; allow file access or pick a games folder in the app first
```

Release builds are signed with the key described in `~/.android/file-organiser-signing/signing.properties` (`storeFile`, `storePassword`, `keyAlias`). If that file is missing, they use the debug key, which is fine for sideloading your own build.

## How it works

```
app/src/main/java/com/fileorganiser/
├── core/        plain Kotlin, no Android dependencies, unit-tested
│   ├── CueSheet.kt     cue parser (INDEX 00/01, PREGAP, multi-FILE)
│   ├── ChdFile.kt      CHD v5 reader; checks every hunk's CRC
│   ├── Lzma.kt, Flac.kt  decoders for the CHD codecs
│   ├── ChdWriter.kt, FlacEncoder.kt  CHD v5 writer
│   ├── PbpFile.kt      reads the discs in a PBP
│   ├── BinWriter.kt    raw .bin with a .cue
│   ├── DiscVerifier.kt compares a new file with its source
│   ├── Playlists.kt    finds playlists that no longer work
│   ├── DiscLayout.kt   flattens a cue, CHD or PBP into one run of 2352-byte sectors
│   ├── DiscSerial.kt   reads SYSTEM.CNF from ISO9660 to get the serial (SLUS00594…)
│   ├── ParamSfo.kt     PARAM.SFO (CATEGORY "ME", TITLE, DISC_ID…)
│   ├── PbpWriter.kt    PBP / PSTITLEIMG / PSISOIMG writer, parallel raw-deflate
│   ├── ArchiveSet.kt, ArchiveEnd.kt  finds archives and their parts
│   └── GameScanner.kt  groups files into games, builds playlist lines
├── storage/     scanning and file I/O through the Storage Access Framework;
│                FilesProvider.kt serves plain files the same way, for the built-in picker
├── work/        job queue, foreground service, the extractor (libarchive) and Zipper.kt
└── ui/          Jetpack Compose UI
```

The tests build synthetic discs (a real ISO9660 filesystem, audio tracks, a split-file cue with a PREGAP, and incompressible blocks), convert them, then read the PBP back following the parsers in DuckStation and PCSX ReARMed and compare every sector. `tools/make_test_chd.py` builds the CHD fixture. The storage tests run every input type through every output, with **Delete originals** on, against real files. Set `SCREENSHOT_DIR` to save pictures of every screen. Set `CHD_TEST_DIR` to a folder of real CHDs to decode and checksum those too.

## Licence

[MIT](LICENSE). Archives are read with [libarchive](https://www.libarchive.org) (BSD) through [libarchive-android](https://github.com/zhanghai/libarchive-android); the RAR files used in the tests come from libarchive's own tests.

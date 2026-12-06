# Storage and USB OTG release report (issue #16)

Date: 2026-12-06. Branch `feature/storage-usb`, PR
https://github.com/Lord1Egypt/AndroidThothTerm/pull/20. Baseline `master` at
`4d2b9aa` (Trixie 0.5.8, Rolling 0.1.4, Security 0.1.3, Resolute 0.3.4).
Device: Samsung Galaxy A16 SM-A165F, Android 17 (`CP2A.260605.016`,
`A165FXXUBEZJ7`), kernel 6.12.69, arm64, 4 KB pages, with a 128 GB exFAT
microSD card.

Statuses: **PASS** (run and passed), **FAIL**, **BLOCKED** (could not run;
reason given), **NOT TESTED**.

## 1. Previous limitation

The four Linux editions declared no storage permission and PRoot bound only
`/dev`, `/proc`, `/sys`, `/etc/mtab` and the resolver. The guest could not see
the phone's shared storage, a microSD card or a USB drive. The only way in was
the menu's **Upload files / Upload folder** (Storage Access Framework copy into
the home directory); there was no way out.

## 2. Architecture

| Option | Verdict |
|---|---|
| Storage Access Framework, DocumentFile, ContentResolver, persistable URIs | Gives `content://` URIs; `ls`, `cp`, compilers cannot open them. A FUSE bridge to turn them into paths needs `/dev/fuse`, not available to an app without root. Kept for the existing Upload import. |
| USB host API with a userspace filesystem | Only needed for drives Android cannot mount; large new attack surface and code. Not used. |
| `MANAGE_EXTERNAL_STORAGE` ("All files access", Android 11+) + PRoot bind | Real POSIX access for the app's UID to `/storage/emulated/0` and every volume Android mounts (`/storage/<UUID>`). **Chosen.** Opt-in from the Storage screen only. Android 8–10: `READ/WRITE_EXTERNAL_STORAGE` (`maxSdkVersion 29`) and `requestLegacyExternalStorage`. |

Implementation (`com.thothterm.storage`, identical in `garden-common` and
`term-ubuntu`):

- Every window gets `--bind=/storage` (same path in the guest).
- `StorageLinks` keeps symlinks in the guest's `/mnt`: `internal`,
  `sdcard[N]`, `usb[N]`, `external[N]`. Names stay with a volume while it is
  mounted; a new volume takes the lowest free name. Only links whose target is
  under `/storage/` and whose name is managed are changed. A file, non-empty
  directory or foreign link at a managed name is left alone (the volume gets
  the next name); an empty directory is replaced; a `/mnt` that is a symlink is
  refused (it would redirect writes to a host path).
- `StorageAccess` lists volumes with `StorageManager.getStorageVolumes()`,
  classifies microSD vs USB from `/proc/self/mountinfo` (vold's
  `/mnt/media_rw/<uuid>`, major 179 = MMC; fallback Android's description),
  and reconciles on `StorageVolumeCallback` (API 30+) or media broadcasts
  (API < 30) and on activity resume. No polling, no background work.
- `StorageActivity`: drawer entry **Storage**: access state, Allow / Change in
  Android settings, Refresh, volume list with terminal path, mode and free
  space, and terminal help.
- No new dependency. No change to ThothDock.

## 3. Changed files

`garden-common` and `term-ubuntu`: `AndroidManifest.xml`, `Application.java`,
`GardenRuntime.java` / `UbuntuRuntime.java`, `jackpal/androidterm/Term.java`,
`res/menu/menu_term.xml`, new `storage/{GuestStorage,StorageLinks,StorageAccess,StorageActivity}.java`,
`res/layout/activity_storage.xml`, `res/values/strings_storage.xml`,
`res/drawable/ic_storage_white_24dp.xml`; the What's new dialog (menu item
above About, `ic_whats_new_white_24dp.xml`, per-edition `whats_new` text in
each edition's `strings.xml`); tests
`storage/{GuestStorageTest,StorageLinksTest}.java`, runtime argv tests.
Editions: `build.gradle` (versions), fastlane changelogs and descriptions.
Tools: new `tools/sign-all-apks.sh`; `tools/sign-apk.sh` (password on fd 3).
Docs: `docs/STORAGE.md`, `docs/RELEASE_SIGNING.md`, this report.

## 4. Permissions and compatibility

- Android 11+ (API 30+): `MANAGE_EXTERNAL_STORAGE`, granted on Android's
  per-app page opened from the Storage screen. Android 8–10: runtime storage
  permission; removable volumes are read-only there (marked so in the UI).
  **Only Android 17 was tested on a device.**
- F-Droid: the permission is allowed and adds no anti-feature; the recipes
  need no change (`AutoUpdateMode: Version`, unchanged `Binaries` names).
- minSdk 26, targetSdk 36 unchanged.

## 5. Supported and unsupported

Supported: read, write, create, rename, delete, directories, Unicode and space
names, large files, multiple volumes, hot-plug (also in open windows), on
every volume Android makes visible to apps: internal storage and microSD
cards, and USB drives on phones that make them visible.

**USB drives on the test phone are not visible to apps.** Android mounted
every USB drive tried (two NTFS drives, read-only, and one FAT32 drive,
read-write) only at `/mnt/media_rw/<UUID>`, owned by `root:external_storage`
with mode 770, with `mountFlags=0`, while the microSD card has
`VISIBLE_FOR_WRITE` and lives under `/storage`. The app's process is not in
that group, so no third-party app can open these drives as files, with or
without "All files access"; only Android's file picker (ExternalStorageProvider)
can. The app therefore lists such a drive on the Storage screen with that
explanation and creates no `/mnt/usb`, and **Upload files** copies from it.
A rootless `/mnt/usb` on this phone is not possible.

Not supported (Android): executing from these volumes (`noexec`); Unix owners,
permissions, symlinks and hard links on FAT/exFAT; `Android/data`,
`Android/obb`; filesystems Android does not mount (NTFS/ext4 on many phones).
Withdrawing access makes Android kill the app, closing open windows.
ThothDock: `docker run -v` bind mounts stay refused by design and `docker cp`
is not implemented by the engine (pre-existing); `docker exec -i` streaming
works.

## 6. Device results

QA packages (separate ids, production apps untouched):
`com.thothterm.{debian,arch,security,ubuntu}.qa.storage`. Trixie was tested as
a debuggable debug build and as the minified release build; the other three as
minified release builds signed with the local debug key. Commands were typed
into the real terminal window; results read back from the guest.

| Test | Trixie | Rolling | Security | Resolute |
|---|---|---|---|---|
| Storage screen, grant on Android's page | PASS | PASS | PASS | PASS |
| Internal storage suite (19 checks, 512 MiB SHA-256 both ways) | PASS | PASS | PASS | PASS |
| microSD suite (19 checks, 512 MiB SHA-256 both ways) | PASS | PASS | PASS | PASS |
| Unicode / spaces / nested dirs (in suite) | PASS | PASS | PASS | PASS |
| Regression: env, mtab, resolver, /dev, /proc, DNS, HTTPS, package manager, sudo | PASS 13/13 (+docker) | PASS 13/13 | PASS 13/13 | PASS (HTTPS after installing curl; ubuntu-base has none) |
| No access: no links, `/mnt` empty | PASS | NOT TESTED | NOT TESTED | NOT TESTED |
| Grant seen live by a window opened before the grant | PASS | NOT TESTED | NOT TESTED | NOT TESTED |
| Persistence across force-stop | PASS | NOT TESTED | NOT TESTED | NOT TESTED |
| Denial (back without allowing) | PASS | NOT TESTED | NOT TESTED | NOT TESTED |
| Revocation (Android kills app; links removed) | PASS | NOT TESTED | NOT TESTED | NOT TESTED |
| microSD unmounted during a 3 GB write, remount, cleanup | PASS | NOT TESTED | NOT TESTED | NOT TESTED |
| Upgrade 0.5.8 → 0.5.9 keeps home and grant (QA, debug key) | PASS | NOT TESTED | NOT TESTED | NOT TESTED |
| Background 108 s, job keeps running | PASS | NOT TESTED | NOT TESTED | NOT TESTED |
| ThothDock `docker run`; bind refused; `docker exec -i` 5 MB SHA-256 | PASS | n/a | n/a | n/a |
| USB drive detected on insertion (volume callback, logged `unreachable=1`) | PASS | PASS (log) | PASS (log) | PASS (log) |
| USB drive listed on the Storage screen with the "not visible to apps" explanation | PASS | NOT TESTED | NOT TESTED | PASS |
| USB drive as `/mnt/usb` (read/write suite, unplug during write, replug) | BLOCKED: Android does not make USB drives visible to apps on this phone | BLOCKED | BLOCKED | BLOCKED |
| Upload files from the USB drive into the home (20 MB, SHA-256 equal) | PASS | NOT TESTED | NOT TESTED | NOT TESTED |
| Internal + microSD + USB at once (three volumes classified correctly) | PASS | PASS (log) | PASS (log) | PASS (log) |
| Second microSD card or second USB drive | BLOCKED: no hardware | BLOCKED | BLOCKED | BLOCKED |
| What's new screen above About, edition-specific text | PASS | PASS | PASS | PASS |
| Clean install (fresh rootfs download and setup) | PASS (debug) | PASS | PASS | PASS |
| Upgrade from the published, owner-signed release | PASS: owner's 0.5.8 → signed 0.5.9 (the published file) in place; same signer, install date kept, home files and 4 Docker images kept, `docker run` works, Storage and What's new present | NOT TESTED: not installed | NOT TESTED: not installed | NOT TESTED: not installed |
| Copy and paste | NOT TESTED (code unchanged) | NOT TESTED | NOT TESTED | NOT TESTED |
| Keyboard input | PASS (all commands typed) | PASS | PASS | PASS |

USB hardware: a 15.7 GB "Generic" flash drive (NTFS label "X16", formatted
FAT32 on the phone with `sm partition disk:8,48 public` at the owner's
explicit request) and the owner's NTFS "Films" drive (only mounted, never
written). Samsung's own notification for NTFS: "this storage is read-only
because it uses NTFS format".

Details: unmounting the card made vold stop the writing `dd` (exit 130); the
app, shell and PRoot survived; the link vanished within a second and returned
on remount; the partial file was visible and removable.

## 7. Performance (Trixie unless noted)

| Measure | Result |
|---|---|
| Internal write / read-back copy, 512 MiB | 314 / 273 MiB/s (release build; reads partly page-cache) |
| microSD write / read-back copy, 512 MiB | 51 / 81 MiB/s (other editions 52–57 MiB/s write) |
| App process CPU, 60 s idle in background | 0.00 s |
| App RSS with one window | about 128 MB (whole app, not the feature) |
| Battery | no polling, no wake locks or services added; not measured separately |

## 8. Build and test

- Unit tests: 1,519 run, 0 failures, after the USB and What's new changes
  (1,559 counted earlier included stale result files of another run). New:
  GuestStorageTest 10, StorageLinksTest 6, per code line.
- Lint (`lintFdroidRelease`, four editions): 0 errors. `:term:lint` (the
  separate terminal app, unchanged) could not resolve `androidx.test:runner`
  offline: NOT TESTED.
- Release APKs: 16 KB alignment verified (`zipalign -c -P 16`).
- CI (GitHub Actions `ci`): PASS on `560e65a` (push and pull-request runs).
  On `2e8e3af` the pull-request run first failed to download the Android
  Gradle plugin before any task ran, and passed when re-run.

## 9. Versions and candidate APKs

| App | Package | Version |
|---|---|---|
| ThothTerm • ThothDock | com.thothterm.debian | 0.5.9 (509) |
| ThothTerm Rolling | com.thothterm.arch | 0.1.5 (105) |
| ThothTerm Security | com.thothterm.security | 0.1.4 (104) |
| ThothTerm Resolute | com.thothterm.ubuntu | 0.3.5 (305) |

No candidate hashes are recorded here: the APKs to sign must be built from a
clean checkout of the merged commit (without the QA suffix property), and
`tools/sign-all-apks.sh` records their SHA-256 in `SHA256SUMS` and
`RELEASE-MANIFEST.md`.

## 10. Signing

`tools/sign-all-apks.sh` (usage in `docs/RELEASE_SIGNING.md`). Tested with
throwaway keystores in a scratch copy whose pinned certificates were replaced:
three editions sharing a password signed and verified (alignment kept, 970
entries identical to the unsigned input); an edition with a different
password reported FAIL with the single-edition command, exit 1; the password
never appeared in output. With the real pinned certificates, a wrong key was
refused and the signed file removed. Real signing: **BLOCKED** (owner's
password). Expected certificates: Trixie `ca326f06…5ca6`, Rolling
`3f85da4f…f679`, Security `24dd0902…e3c6`, Resolute `56319db7…014a`.

## 11. Merge, tags, F-Droid

- PR #20 (`feature/storage-usb`, last commit `560e65a`) merged into
  `master` on 2026-12-06 as `140176c` after CI passed (both `garden` runs and
  GitGuardian).
- Signed by the owner with `tools/sign-all-apks.sh` on 2026-12-06 from a
  clean checkout of `140176c` (submodules at the recorded commits). Every
  edition: its existing key, certificate equal to F-Droid's
  `AllowedAPKSigningKeys`, v2+v3 (v1 off), alignment kept, all entries equal
  to the unsigned build.

| Tag | Signed APK | SHA-256 | Unsigned reference SHA-256 |
|---|---|---|---|
| `trixie-v0.5.9` | ThothTerm-ThothDock-v0.5.9.apk | `987cbbeb0a05ecd0626fa8e01bd3f05badf344828c7fb585abc8a84f9951e6aa` | `a7e7dfa47c1d289697d388ae0a99e6ffe4fcfef5760972963370d3201e7311f8` |
| `arch-v0.1.5` | ThothTerm-Rolling-v0.1.5-fdroid-release.apk | `4809a92a685dace0f70a859330f68f2f08cae163c13085fad99671aae4960a58` | `4c5102013f01a6325963f9ae74f6b127dee58bc829b789b1b8b8ad87a7a4634c` |
| `security-v0.1.4` | ThothTerm-Security-v0.1.4-fdroid-release.apk | `50849ba9061a10f888d0158a61031ce375a063bf13b56b7492e40bfadb19cf63` | `39551b498b0ed2b1962cad5b543106b6b9419765e55dfdd031b0171d2626197d` |
| `ubuntu-v0.3.5` | ThothTerm-Resolute-v0.3.5.apk | `f95a54810c683bf58625781567bf26c9cb431b8cebdee9488615b3954a244714` | `069efa288b2ee60f40bde365920bdc08c133781e5515c6ade0e0eac6236e46e4` |

- Annotated tags pushed at `140176c`, and GitHub releases published with the
  owner's approval on 2026-12-06 (drafts with every file uploaded and checked
  against GitHub's SHA-256 digests first, tags second, publication third).
  Each `Binaries` URL in the fdroiddata recipes answers HTTP 200.
- F-Droid: no recipe change needed (`AutoUpdateMode: Version`,
  `UpdateCheckMode: Tags`). At publication f-droid.org served 0.5.7, 0.1.3,
  0.1.2 and 0.3.3. **Not yet available on F-Droid**; reproducibility on the
  buildserver NOT TESTED.

## 12. Remaining blockers

1. `/mnt/usb` on a phone that makes USB drives visible to apps: none available.
2. F-Droid's own build and publication of these versions (outside this
   repository; to be checked on f-droid.org).
3. Android 8–10 and other vendors: NOT TESTED.

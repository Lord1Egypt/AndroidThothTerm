# Android storage, microSD cards and USB drives

Applies to every ThothTerm Linux edition: ThothTerm • ThothDock (Trixie,
`com.thothterm.debian`), ThothTerm Rolling (`com.thothterm.arch`), ThothTerm
Security (`com.thothterm.security`) and ThothTerm Resolute
(`com.thothterm.ubuntu`). Requested in issue #16.

## Using it

1. Open the drawer and choose **Storage**.
2. Tap **Allow access**. Android opens its "All files access" page for the
   app (on Android 8 to 10 it asks for the storage permission instead).
   Turn it on and come back.
3. In the terminal:

```bash
ls /mnt/internal              # the phone's shared storage (Download, DCIM, ...)
ls /mnt/sdcard                # a microSD card
ls /mnt/usb                   # a USB drive, where Android allows it (below)

cp example.txt /mnt/usb/
mkdir /mnt/usb/backups
mv example.txt /mnt/usb/backups/
```

A second card or drive is `/mnt/sdcard2` or `/mnt/usb2`, and so on. A volume
keeps its name while it stays mounted, so plugging in another drive never
renames one that is in use. A drive inserted later appears by itself, also in
windows that are already open, and disappears when Android unmounts it.
`ls -l /mnt` shows where each name points.

The Storage screen lists every mounted volume with its path in the terminal,
whether it is writable and its free space. **Change in Android settings**
opens the same Android page to withdraw access.

## How it works

These are real files, not copies and not a sync:

- With the permission, Android lets the app's own processes open files on its
  shared storage (`/storage/emulated/0`) and on every volume it has mounted
  (`/storage/<UUID>`). PRoot and every program in the guest run as the app, so
  they get exactly that access and nothing more.
- Every terminal window binds the host's `/storage` at `/storage` in the guest.
- The app keeps symbolic links in the guest's `/mnt` (`internal`, `sdcard`,
  `usb`, numbered when there are more) pointing into `/storage`. It updates
  them when Android reports a volume mounted or removed (a volume callback,
  no polling) and when the app comes back to the foreground.
- It only ever changes links it created: a file, a directory with anything in
  it or another link you put at `/mnt/usb` is left alone, and that volume gets
  the next free name. An empty directory there (say from a `mkdir -p
  /mnt/usb/backups` typed before the drive was attached, then emptied) holds
  nothing and is replaced by the link.
  If the guest's `/mnt` itself is a symbolic link, nothing is written there.
- A microSD card is told apart from a USB drive by the block device Android
  mounted it from (`/proc/self/mountinfo`, device major 179 is the MMC driver);
  if that is not visible, by Android's description of the volume, and otherwise
  the volume is called `external`.

Without the permission there are no links, and Android shows the app no more
of `/storage` than it shows any app: directory names, no other apps' files.

## Why "All files access"

On Android 11 and later this is the only permission that gives a native
program file paths on shared storage. The Storage Access Framework hands out
`content://` document URIs instead, which `ls`, `cp` or a compiler cannot
open, and a FUSE bridge that would turn them into paths needs `/dev/fuse`,
which an app without root cannot use. The upload items in the menu still use
the Storage Access Framework and need no permission: they copy chosen files
into the Linux home.

The permission is never requested at start-up, only from the Storage screen,
and the app works fully without it.

## Limits (from Android, not from ThothTerm)

- Withdrawing "All files access" makes Android stop the app at once, which
  closes every open terminal window.
- Android mounts these volumes `noexec`: programs and scripts cannot be run
  from them directly (`bash script.sh` works, `./script.sh` does not).
- FAT32 and exFAT, the usual formats of cards and drives, keep no Unix owner,
  permissions, symbolic or hard links, and FAT32 no file over 4 GiB.
  `chmod`/`chown` there have no lasting effect.
- `Android/data` and `Android/obb` stay closed to every app.
- Only volumes Android itself mounts appear: a drive it cannot read (for
  example NTFS or ext4 on many phones) or one it is not set up to use stays
  invisible.
- Unplugging a drive without ejecting it in Android's settings can lose data,
  as on any computer. Android stops programs that still have files open on a
  volume it unmounts; a copy in progress then ends with an error and leaves a
  partial file.
- On Android 8 to 10, microSD cards and USB drives are read-only for apps;
  internal shared storage is writable.

## USB drives

Android decides per volume whether apps may open it as files. It does so for
the internal storage and for microSD cards (`VISIBLE` in `dumpsys mount`,
mounted under `/storage`), but many phones mount USB drives only at
`/mnt/media_rw/<UUID>` for system apps (`mountFlags=0`), whatever the
format. ThothTerm then cannot reach the drive with or without access, creates
no `/mnt/usb`, and the Storage screen lists the drive with that explanation.
Such a drive is still reachable through Android's file picker: **Upload
files** and **Upload folder** in the menu copy from it into the Linux home.

Checked on a Samsung Galaxy A16 (Android 17): a USB drive formatted FAT32 and
two NTFS drives (which Samsung also mounts read-only) were all `mountFlags=0`;
the Storage screen showed the explanation, and a 20 MB file uploaded from the
drive arrived with the same SHA-256. On phones that do make USB drives visible
they appear as `/mnt/usb`, `/mnt/usb2` and so on; no such phone was available
for testing.

## ThothDock containers (Trixie)

The ThothDock engine runs beside the guest, not inside it, and by design
allows no host bind mounts (`thothdock serve` gets no `--allow-bind`), so
`docker run -v /mnt/usb/data:/data` is refused like any other bind path. This
feature does not change that policy, and ThothDock does not implement
`docker cp` yet either. Stream files through `docker exec` instead; the shell
redirection runs in the guest, where the storage links work (checked on a
device with a 5 MB file, SHA-256 identical both ways):

```bash
docker exec -i mycontainer sh -c 'cat > /data/dataset.csv' < /mnt/usb/dataset.csv
docker exec mycontainer cat /data/result.csv > /mnt/usb/result.csv
```

Named volumes (`-v name:/data`) are unaffected.

# SaveSync

Keeps Mindustry campaign saves, research and schematics in step across desktop and Android
through a private GitHub repository.

## Why a mod, and not Syncthing or Drive

On Android, Mindustry keeps its data in `Android/data/io.anuke.mindustry/files/`. Android 11 and
later block every third-party app from that directory, file managers and Syncthing included, even
with "All files access" granted. There is no fix without root.

A mod runs inside the game, so it reaches that directory natively. That is the whole reason this
exists.

## Nothing happens on its own

There is a **Sync** button on the main menu. It opens a dialog with three actions:

- **Check what differs** - compares this device against the repository and changes nothing.
- **Upload** - this device's version wins.
- **Download** - the repository's version wins.

The direction is always an explicit choice. Devices can sit at very different points in a
campaign, and any automatic rule would eventually guess wrong and overwrite whichever one was
further ahead.

Two guards back this up. Uploading from a device that never downloaded someone else's changes
stops and asks first. Downloading over local files that differ also asks, and copies the current
set to `savesync-backup/<timestamp>/` before replacing anything.

## What it syncs

`settings.bin` (research and campaign progress), `saves/*.msav`, `schematics/`, `maps/`.

Not synced: mods, the asset cache, map previews, logs, and `*-backup.msav` files, which the game
regenerates.

## How it works

Each sync is an ordinary git commit made through the GitHub API, so every past state stays
recoverable. Files are hashed the way git hashes blobs, which means the repository tree doubles as
the remote manifest and only changed files move. A local cache keyed on size and modification time
keeps repeat checks from re-reading megabytes of saves.

Conflicts are handled by git itself: the ref update is a non-fast-forward check, so a device that
is behind is refused rather than quietly overwriting another device's progress.

## Mods are not synced

Mindustry saves record the mods they were made with, so a save may refuse to load on a device that
lacks them. Rather than move hundreds of megabytes around, each upload records the mod list, and a
download tells you which of those mods are missing locally so you can install them yourself.

## Setup

Each person uses their own **Username** (save bank) inside a shared private repository:

1. **A private repository** to hold the saves (for example, `mindustry-saves` on a shared or burner GitHub account).
2. **A fine-grained access token**, limited to that repository, with **Contents: Read and write**.
3. In Mindustry: main menu -> **Sync** -> under *Setup*, set:
   - **Username** - your save bank name, e.g. `taps` or `saul` (or press **pick** to choose an existing user in the repository)
   - **Access token** - the token
   - **Repo owner** - the GitHub username that owns the repository
   - **Repository** - the repository name (you can also paste `owner/repo`)
   - **Device name** - anything that tells your devices apart, e.g. `phone-1`

   Then **Save setup**.

4. On whichever device is furthest ahead for that user, press **Upload**. On every other device for that user, **Download**.

### Multiple users & family sharing

Every username gets its own isolated branch (`users/<username>`) and commit history inside the same repository. Entering `taps` gives `taps` a private save bank across all of their devices, and entering `saul` gives `saul` a completely separate save bank across all of theirs.

If two people share the same device, SaveSync tracks which user last synced local files and warns before accidentally uploading one person's local saves into another person's save bank.

Anyone holding the token can read and write all users' save banks in that repository, so only share the token with people you trust.

All devices should be on the same Mindustry build; save files are version-sensitive.

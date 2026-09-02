# SaveSync

Keeps Mindustry campaign saves, research and schematics in step across desktop and Android
through a private GitHub repository.

## Why a mod, and not Syncthing or Drive

On Android, Mindustry keeps its data in `Android/data/io.anuke.mindustry/files/`. Android 11 and
later block every third-party app from that directory, file managers and Syncthing included, even
with "All files access" granted. There is no fix without root.

A mod runs inside the game, so it reaches that directory natively. That is the whole reason this
exists.

## What it syncs

`settings.bin` (research and campaign progress), `saves/*.msav`, `schematics/`, `maps/`.

Not synced: mods, the asset cache, map previews, logs, and `*-backup.msav` files, which the game
regenerates. Mods are deliberately left out - see below.

## How it works

Each sync is an ordinary git commit made through the GitHub API, so every past state stays
recoverable. Files are hashed the way git hashes blobs, which means the repository tree doubles as
the remote manifest and only changed files move.

Conflicts are handled by git itself: the ref update is a non-fast-forward check, so a device that
is behind gets refused rather than quietly overwriting another device's progress.

Before any pull overwrites local files, the current set is copied to `savesync-backup/<timestamp>/`.

## Performance

The only work done on the game thread is setting a flag when a save is written. Hashing and network
calls run on a background daemon thread, pushes are debounced, and files are re-hashed only when
their size or modification time has changed.

## Mods are not synced

Mindustry saves record the mods they were made with, so a save may refuse to load on a device that
lacks them. Rather than move hundreds of megabytes around, each push records the mod list, and a
pull tells you which of those mods are missing locally so you can install them yourself.

## Setup

1. Create a private repository to hold the saves.
2. Create a fine-grained personal access token limited to that repository, with
   **Contents: Read and write**.
3. In Mindustry: Settings -> SaveSync -> fill in the user, repository and token, then Save.
4. On the first device, press **Push now**. On the others, **Pull now**.

Install on another device with Mods -> Import -> GitHub -> `TapsAtlantia/mindustry-savesync`.

All devices should be on the same Mindustry build; save files are version-sensitive.

# Starter Songs (Optional Installer Hook)

Drop any Clone Hero song folders here before running `installer/build_installer.sh` to bundle them into `CloneHeroCommandCenter-Setup.exe`.

Each song folder should contain standard Clone Hero files (`song.ini`, `notes.chart` or `notes.mid`, and audio files such as `song.ogg` or `guitar.ogg`).

When a user runs the Windows installer, any song folders found in this directory are automatically copied into:

`%USERPROFILE%\Documents\Clone Hero\Songs\Command Center Originals\`

Leave this directory containing only `README.md` to build an installer without bundled songs.

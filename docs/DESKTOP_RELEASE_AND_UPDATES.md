# Pre-1.0 desktop releases, updates and diagnostics

**Release policy.** Successful main-branch release builds publish an immutable GitHub prerelease named dev-<12-character commit>. Stable versions are not required during development. The release workflow compiles Java 17, runs gameplay/updater/economy tests, publishes the portable package and updater payload, then downloads the published assets again to verify their exact bytes.

## Development candidates

A manual desktop workflow run builds and validates the candidate and saves its artifacts. Set the `publish_release` input to publish a verified run as a development prerelease. The automatic main-branch prerelease flow keeps its existing behavior.

`data/release-assets.json` pins the game assets required by the desktop package. The workflow checks the sources, stages the listed files, and verifies the asset bytes in both the portable and OTA archives. Published archives are checked again after download. The asset manifest lives under `assets/game` in the package to match the existing updater path contract.

**Install on Windows.** The primary review-build download is **MaleficVeil-Setup-<commit>.exe** on https://github.com/mrcalzon02/The-Malefic-Veil/releases . This is a native Windows setup program produced by JDK 17 jpackage/WiX. It installs **The Malefic Veil** for the current user, bundles its own Java runtime (no separately installed Java required), adds Windows Start Menu and desktop shortcuts, permits choosing the destination, and registers an uninstaller. The shortcut launches a dedicated, non-updated Launcher.jar, which checks for published development releases **before** starting the game. Keeping this launcher separate prevents Windows locking MaleficVeil.jar during a game update. The installer build is gated by a bundled-runtime native launch and update check, then published and SHA-256 read back from GitHub.

**Other platforms / internal payloads.** MaleficVeil-desktop-*.zip remains a portable package and can be launched with play-release.bat on Windows (Java 17+ separately required) or play-release.sh on Linux/macOS. It is NOT the intended Windows installer. MaleficVeil-<commit>.zip is the internal verified delta/full update payload, not a user installer.

**Check and update.** Launching checks the published GitHub Releases API, **including prereleases** and ignoring drafts. It selects the most recently *published* eligible dev-tagged release, compares the local version and asks permission before downloading or replacing any game files. Use play-release.bat --check to check without installing, or play-release.bat --install to approve an available upgrade without the dialog; the .sh launcher offers the same arguments. No silent stable-only /releases/latest behavior. The launcher runs the updater from a temporary copy of updater.jar so it can also replace its own installed bootstrap.

**Archive integrity and recovery.** The update checks tag/full-commit consistency, the pinned archive filename, SHA-256, asset URLs and managed-path allowlist; it also limits downloads, file counts and extracted sizes. A disk journal and backup restore the last installation after an interrupted multi-file update. The package includes MaleficVeil.jar, updater.jar, assets/game, lib/shared-psx-weather-java17-v1.jar and version.txt. Player saves and diagnostic logs are outside the managed update paths.

The launcher can use the recorded backup updater during recovery if the managed JARs were moved. A rollback interrupted after restoring one or more files resumes from the same journal. A per-installation lock serializes update checks, staging and recovery. An overlapping launcher reports `UPDATE_BUSY` in the updater log. Existing native launchers receive the bootstrap change through the new installer. The candidate package checks upgrade and rollback against the latest previously published portable archive when it is available.

**Save compatibility.** As agreed for pre-1.0 development, existing saves are preserved as files but there is no guarantee an updated build can read old-world formats. The updater does not delete, rewrite or migrate saved worlds.

**Diagnostics.** logs/updater.log tracks timestamped checks, available versions, downloads, errors and recovery. logs/updater-console.log captures launcher-side update output. logs/game-console.log captures game stdout/stderr. logs/game-events.log records disk-synced startup, menu, connection, world construction and scene-ready stages, host startup/tick exceptions, and uncaught-exception stack traces. The game-events log is rotated to game-events.previous.log when it exceeds its limit. These startup breadcrumbs survive process termination without a normal shutdown, although unlogged intermediate work still cannot be reconstructed.

**Unfinished for production:** independent code signing / publisher trust (GitHub SHA-256 is an integrity check, not independent authenticity), full internet multiplayer security review, automatic save migrations and a complete hands-on Windows installer UI session test. For native setup deliveries, require the EXE asset and its published download verification in addition to the main release pipeline passing. Successful automated checks plus a downloaded GitHub Release prove release publication, not full production readiness.

## Stable candidate packaging

A stable package must include the current updater, a two-line `version.txt` with the stable version and source commit, and the release publisher's Ed25519 public key as X.509 SubjectPublicKeyInfo DER in `stable-release.pub` beside `updater.jar`. The stable version marker or the public key file selects stable mode. Missing or invalid stable configuration stops the update check before it connects. Packaging tests can also require stable mode with `--stable`.

Use LF separators in `version.txt` and include the exact 40-character lowercase commit. For version `1.0.1`, the file starts with `stable=1.0.1` and the second line starts with `commit=`. Include the same version file in `MaleficVeil-1.0.1.zip`. Keep `stable-release.pub` outside the OTA archive.

Publish stable update assets together on the corresponding published stable tag. The updater checks that `update.properties` binds the version, tag, commit, archive name and archive digest, then verifies `update.properties.sig` using the installed public key. Encode the metadata as ASCII with LF separators and a final LF. The signature is the raw 64-byte Ed25519 signature of those exact bytes. Replace the example commit and digest below with the release values.

```properties
channel=stable
version=1.0.1
tag=v1.0.1
commit=<40 lowercase hexadecimal commit digits>
archive=MaleficVeil-1.0.1.zip
sha256=<64 lowercase hexadecimal archive SHA-256 digits>
```

Use the roadmap tag `v1.0` with `version=1.0.0`, `tag=v1.0` and the archive `MaleficVeil-1.0.0.zip` for the first stable release. The updater treats `v1.0` and `v1.0.0` as the same version and requires the signed metadata to name the tag serving the assets.

Stable update verification has passed with generated test keys. The production release still requires an approved OTA public key and corresponding signing authority, Windows Authenticode for the exact launcher and setup, independent verification of the published files, and human release approval. Rotate the OTA trust anchor through an authenticated installer.

## Update ZIP compatibility — October 29, 2026

The native/portable Windows icon `TheMaleficVeil.ico` is included in the desktop ZIP and Windows installer, **not** in `MaleficVeil-<commit>.zip` (the automatic updater payload). Existing pre-1.0 updater installations have a deliberately strict allowlist for only `MaleficVeil.jar`, `updater.jar`, `version.txt`, `assets/game/`, and `lib/shared-psx-weather-java17-v1.jar`. Including the ICO in the OTA archive made previously shipped updaters reject the entire release as `Unsafe update entry: TheMaleficVeil.ico`. Removing only that unmanaged file from the OTA archive preserves the old security boundary and allows older clients to update without requiring an impossible updater-first migration. The release workflow asserts the icon stays present in the desktop ZIP but absent from the internal update ZIP, and installs the published update as an end-to-end gate.

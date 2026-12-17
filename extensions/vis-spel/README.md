# Spel for Vis

Use a Vis build with `permissions` in extension manifests. Install Spel CLI
0.9.61 or newer, then set `SPEL_EXTENSION_TAG` to a native extension release tag and install:

```sh
vis-agent extension install "github:Blockether/spel@$SPEL_EXTENSION_TAG"
```

Put the `spel` executable on `PATH` when installing the package. Vis reviews its
path, size and SHA-256. Reinstall after changing the binary. After `/reload`,
run `spel.install()` to put Chromium and its headless shell in the extension's private
browser cache. The existing user's browser cache and Spel config are not used.
`spel.install()` never installs or upgrades the Spel CLI. The Rust package
replaces the Python and Babashka packages.

## Migrate legacy profiles

Close legacy reservations, stop the old worker, and back up your profiles first.
Run the native worker binary outside Vis before using the new package state:

```sh
vis-spel migrate-legacy /path/to/extension-state/native/SCOPE_HASH/vis-spel
```

Pass the existing state directory of this package. For example, find it under
`$VIS_HOME/extension-state/native` (default `~/.vis/extension-state/native`).
The gateway creates it when it first loads the package. Run the migration
before reserving a browser or creating a profile. It copies `sessions.sqlite3`
and `profiles` from `~/.vis/spel` into `spel/` in the package state directory.
It refuses links and an existing destination, and leaves the source intact.
Old reservations and installation pins are not valid in the new worker; it
clears them in the copy. Create new reservations for the migrated profiles.

## Develop

From this directory:

```sh
cargo test --locked -j2
cargo clippy --locked -j2 --all-targets -- -D warnings
cargo run --locked -j2 -- manifest --check
```

The worker stays jailed. Vis runs the reviewed `spel` executable in its own
jail, with a private home and temporary directory, network access, windows
and background processes, so Spel can start its daemon and browsers. It can
read the session root and write `${state}/spel/profiles`, where the named
profiles live. Spel 0.9.61 is the first release that keeps its files
under `HOME` and `TMPDIR`; vis-spel refuses older CLIs. A worker archive does
not add CLI platform support: Spel has no macOS x64 CLI release. On Windows
the worker is `bin/vis-spel.exe` in a ZIP archive, for x64 and arm64. Spel
has only an x64 Windows CLI; Windows on arm64 runs it under emulation.

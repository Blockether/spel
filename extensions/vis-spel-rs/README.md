# Spel for Vis (Rust)

Install Spel and its browsers outside Vis. Put the `spel` executable on the
same PATH used to install the package and start the gateway. Vis reviews its
path and SHA-256. After changing the binary, reinstall the package to review
it again. `spel.install` does not install or upgrade binaries from the native
worker. The Python and Babashka packages keep their old state until cutover.

## Migrate legacy profiles

Close legacy reservations, stop both workers, and back up your profiles first.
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

The worker invokes the reviewed Spel CLI without a shell. The CLI owns its
browser and needs a pathname Unix-domain socket for its daemon. Rootless Linux
jails that forbid `socket(AF_UNIX)` and `bind` cannot run browser actions. A
worker archive does not add CLI platform support: upstream Spel has no macOS
x64 CLI release. Windows native packages are not built here.

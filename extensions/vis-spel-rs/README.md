# Spel for Vis (Rust)

This worker replaces the Python and Babashka workers after native-package cutover.
Until then, keep installing the [existing extension](../vis-spel/README.md). Both
workers use the same local reservations and keep the Spel binary pinned per session.

## Develop

From this directory:

```sh
cargo test --locked -j2
cargo clippy --locked -j2 --all-targets -- -D warnings
cargo run --locked -j2 -- manifest --check
```

The worker invokes the pinned Spel CLI without a shell. The CLI owns its browser
and still needs a pathname Unix-domain socket for its daemon. Rootless Linux jails
that forbid `socket(AF_UNIX)` and `bind` cannot run browser actions. No extra grant
is requested. Building an extension archive does not add Spel CLI platform support:
upstream Spel has no macOS x64 CLI release.

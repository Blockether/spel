# Rust Spel extension dependencies

| Dependency | Use and size cost |
| --- | --- |
| vis-extension, vis-extension-macros | Vis wire protocol and manifest; includes Tokio and schema tools. |
| serde, serde_json | Shared with the SDK; typed wire results and catalog. |
| rusqlite (bundled) | Reuse the legacy DB without a system SQLite dependency; bundles SQLite. |
| ureq, url | Bounded HTTPS without an async HTTP stack; includes rustls and URL parsing data. |
| sha2 | Streaming asset SHA-256; no second TLS stack. |
| uuid | OS random reservation IDs; no PRNG or async runtime. |
| regex | Secret markers, redaction and command ID checks; includes regex automata. |
| tempfile | Private subprocess I/O and atomic binary publication; includes OS file helpers. |
| tokio | Blocking CLI, SQLite and HTTPS work off the SDK control loop; unifies with SDK Tokio. |
| vis-extension-test | Fake host on in-memory pipes; test-only. |

See the native CI package job for the stripped executable size per target.

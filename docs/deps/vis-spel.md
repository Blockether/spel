# Rust Spel extension dependencies

| Dependency | Use and size cost |
| --- | --- |
| vis-extension, vis-extension-macros | Vis wire protocol and manifest; includes Tokio and schema tools. |
| serde, serde_json | Shared with the SDK; typed wire results and catalog. |
| rusqlite (bundled) | Reuse the legacy DB without a system SQLite dependency; bundles SQLite. |
| ureq, url | Bounded GitHub release lookups and browser URL parsing; includes rustls and URL parsing data. |
| uuid | OS random reservation IDs; no PRNG or async runtime. |
| regex | Secret markers, redaction and command ID checks; includes regex automata. |
| tempfile | Atomic state migration and test fixtures; includes OS file helpers. |
| tokio | Host exec bridge and blocking SQLite and HTTPS work; unifies with SDK Tokio. |
| vis-extension-test | Fake host on in-memory pipes; test-only. |

See the native CI package job for the stripped executable size per target.

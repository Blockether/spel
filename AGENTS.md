# Spel guidance

Spel owns Clojure Playwright, SCI, and the daemon and CLI.

## Invariants

- Implement behavior once in its lowest owning layer: library (`page.clj`, `input.clj`, `locator.clj`) -> SCI (`sci_env.clj`) -> daemon/CLI (`daemon.clj`, `cli.clj`).
- SCI bindings use named `defn`s. `sci_eval` returns `pr-str`; `evaluate` returns raw values (`cli_integration_test.clj`).
- Playwright evaluation returns Java maps and lists, not Clojure maps and vectors.
- `resources/SPEL_VERSION` is the only version source (`.github/workflows/release.yml`).

## Decide

- Browser work -> load the `spel` skill. Use one unique `agent-<timestamp>` session with the same `--session` on every command; never use the default. Close it at the end.
- Click -> inspect `snapshot -i -c` and use its `@refs`. Report geometry as `[pos:X,Y W×H]` numbers, not as a picture description; use `get box <sel>` for one element.
- Prove a visual change -> `screenshot -a [--viewport] <path>` or `overview`. Add `--text` for prose. Scope a busy capture with `-s <sel>` or `-d N`; limit text with `--max-output N`.
- Change snapshot or screenshot rules -> keep `templates/agents/spel.md` and `templates/skills/spel/SKILL.md` in step.
- Lint flags an unused public var -> keep it unless there is a reason to remove the API.
- Bug report -> run its steps on the reported surface before edits. If it does not reproduce, narrow or refute the report; do not fix a different bug.
- Native bug -> rebuild and drive the binary, or run `./test-cli.sh`. A JVM result does not verify native URL protocols, reflection, or resources.
- Fix ready -> repeat the same steps on the same surface and report both results.
- Nearby regression tests exist -> add a test with `;; Regression, issue #N: <what used to happen>` above `defdescribe`, `it`, or `deftest`.
- New test -> test the owning surface: SCI/daemon in `cli_integration_test.clj`, parsing in `cli_test.clj`, native commands in `test-cli.sh`, or the matching `*_test.clj`. Assert browser and DOM state, not just no exceptions.
- Edit agent templates -> use `resources/com/blockether/spel/templates/`, never generated `.opencode` files.
- Push -> wait for green CI before you report completion.
- Release -> tag the exact green commit as `v$(cat resources/SPEL_VERSION)`, not a later changelog or next-version commit. Let CI build and upload release binaries.

## Commands

- Check before you finish -> `make lint` and `make test`.
- Regenerate agents after an upgrade -> `spel init-agents --force --no-tests`.

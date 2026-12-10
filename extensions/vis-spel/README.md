# Spel for Vis

Automate a browser from Vis. Reserve a session and use snapshots to inspect the page before you act.

## Install

Requires Vis / `vis-agent` **0.8.0+** and Git. The Python implementation also
requires Python 3.12+ and uv. Review the source before you use `--trust`.

```bash
vis-agent extension install https://github.com/Blockether/spel --subdirectory extensions/vis-spel --version 0.4.0 --trust
vis-agent extension versions Blockether/spel --subdirectory extensions/vis-spel
vis-agent extension update Blockether/spel --subdirectory extensions/vis-spel --version 0.4.0 --trust
vis-agent extension rollback Blockether/spel --subdirectory extensions/vis-spel --version 0.1.1 --trust
```

Reload Vis after you install, update, or roll back.

## Runtimes

With a Vis version that supports Babashka extensions, Vis uses the Spel
implementation for the agent runtime you select. Set the runtime
with `vis-agent set runtime python` or `vis-agent set runtime babashka`.
The Babashka implementation does not require Vis Python. It requires the
`sqlite3` command (3.38 or newer) on PATH. It does not download a SQLite pod.
Both runtimes use the same verified native Spel binary and reservation database.

The [Rust worker](../vis-spel-rs/README.md) replaces these implementations after
the native-package cutover. The install steps above still use this package.

In Babashka, use `(spel/help {:name "workflow"})` for the workflow guide.
If a tool has optional arguments, pass its options map last. For example,
`(spel/snapshot reservation-id {:frames true})` includes iframe content.

## Use in `py3`

Check whether you have a native Spel binary:

```python
await spel.installed()
```

If the result is `None`, ask the person before you run `await spel.install()`.

| Tools | Use |
| --- | --- |
| `releases`, `installed`, `install` | List, check or select native versions. |
| `prepare_profile`, `reserve`, `release` | Prepare a private profile, reserve a session or close it. |
| `reservations`, `hand_over`, `share`, `unshare` | Find a reservation, give it to another Vis session or share it with several. |
| `open`, `snapshot`, `command` | Open a page, inspect it or run an action. |
| `evaluate`, `sci` | Run JavaScript or Clojure. |
| `screenshot` | Save a PNG and optional reference legend. |
| `connect` | Connect to an authorized CDP endpoint. |
| `batch` | Run a saved list of browser actions. |
| `health`, `logs`, `cancel` | Check status or stop one command. |
| `spec`, `help` | Read the contracts and examples. |

Keep one reservation for the task. Snapshot before you act. Release the reservation when the task ends.

## From your code

Call `vis.tools.spel` from a synchronous Vis extension callback. Keep the reservation open while the person signs in:

```python
from blockether import vis


class Portal:
    """Read the balance on portal.example through a managed Spel reservation."""

    def sign_in(self) -> str:
        """Open the portal sign-in for the person. Returns the reservation id."""
        for lease in vis.tools.spel.reservations(label="portal"):
            if lease.is_owned and lease.id:
                return lease.id
        vis.tools.spel.prepare_profile("portal")
        lease = vis.tools.spel.reserve("portal", headed=True, profile="portal")
        vis.tools.spel.open(lease.id, "https://portal.example/login")
        return lease.id

    def balance(self, session: str) -> str:
        """Read the balance from the signed-in page of reservation `session`."""
        result = vis.tools.spel.evaluate(
            session, "() => document.querySelector('#balance')?.textContent ?? null"
        )
        data = result.data
        balance = data.get("result") if isinstance(data, dict) else None
        if not isinstance(balance, str) or not balance.strip():
            raise RuntimeError("No balance is visible. Finish the sign-in first.")
        return balance.strip()

    def finish(self, session: str) -> None:
        """Close the browser. The profile keeps the sign-in for later visits."""
        vis.tools.spel.release(session)


ext = vis.Extension(
    "portal",
    description="Portal balance through managed Spel sessions.",
    alias="portal",
)
ext.expose(Portal(), name="portal")
```

See the [browser guide](docs/browser-workflows.md) for native versions, private profiles, batch steps, CDP and Lightpanda.

## Development

```bash
uv sync --locked --group dev
uv run --group dev pytest
uv run --group dev ruff check . && uv run --group dev ruff format --check .
(cd babashka && bb test)
```

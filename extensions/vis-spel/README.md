# Spel for Vis

Automate a browser from Vis. Reserve a session and use snapshots to inspect the page before you act.

## Install

Requires Vis / `vis-agent` **0.8.0+**, Python 3.12+, Git and uv. Review the source before you use `--trust`.

```bash
vis-agent extension install https://github.com/Blockether/spel --subdirectory extensions/vis-spel --version 0.2.0 --trust
vis-agent extension versions Blockether/spel --subdirectory extensions/vis-spel
vis-agent extension update Blockether/spel --subdirectory extensions/vis-spel --version 0.2.0 --trust
vis-agent extension rollback Blockether/spel --subdirectory extensions/vis-spel --version 0.1.1 --trust
```

Reload Vis after you install, update, or roll back.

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
```

"""Real native/browser boundary. Enable with SPEL_INTEGRATION=1."""

import json
import os
import re
import socket
import sqlite3
import struct
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

import vis_spel
from vis_spel import Spel, SpelError, _execute
from vis_spel.install import DEFAULT_VERSION

pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(
        os.environ.get("SPEL_INTEGRATION") != "1",
        reason="Set SPEL_INTEGRATION=1 after explicit spel.install",
    ),
]


@pytest.mark.skipif(
    os.environ.get("SPEL_LIGHTPANDA") != "1",
    reason="Set SPEL_LIGHTPANDA=1 with the pinned Lightpanda on PATH",
)
def test_native_lightpanda_reservation(tmp_path):
    binary = os.environ.get("SPEL_TEST_BINARY")
    if not binary:
        installed = Spel().installed()
        assert installed is not None
        binary = installed.executable
    code, version, _ = _execute(binary, ["version"])
    assert code == 0
    client = Spel(tmp_path / "lightpanda")
    with client._db() as db:
        db.execute(
            "INSERT INTO installation VALUES (1, ?, ?, 1)",
            (version.strip().removeprefix("spel "), binary),
        )

    class Page(BaseHTTPRequestHandler):
        def do_GET(self):
            body = (
                b"<title>Lightpanda extension</title><label>Name<input id='name'></label>"
                b"<button onclick=\"document.querySelector('#result').textContent="
                b"document.querySelector('#name').value\">Save</button><p id='result'></p>"
            )
            self.send_response(200)
            self.send_header("Content-Type", "text/html")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, format, *args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Page)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    lease = None
    try:
        lease = client.reserve(browser="lightpanda")
        client.open(lease.id, f"http://127.0.0.1:{server.server_port}/")
        snapshot = client.snapshot(lease.id).data["snapshot"]
        save = re.search(r'button "Save".*?\[@(e[a-z0-9]+)\]', snapshot)
        assert save, snapshot
        client.command(lease.id, ["fill", "#name", "Ada"])
        client.command(lease.id, ["click", f"@{save.group(1)}"])
        other = Spel(client._home)
        assert (
            other.evaluate(
                lease.id, "document.querySelector('#result').textContent"
            ).data["result"]
            == "Ada"
        )
        assert other.health(lease.id).data["browser"]["engine"] == "lightpanda"
        picture = client.screenshot(
            lease.id, str(tmp_path / "text.png"), annotated=False
        )
        assert picture.data["rendering"] == "text-only"
        assert (tmp_path / "text.png").read_bytes().startswith(b"\x89PNG")
    finally:
        if lease is not None:
            client.release(lease.id)
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


# Regression, user report: a missing NODE_OPTIONS preload blocked browser startup.
@pytest.mark.parametrize("with_node_options", [False, True])
def test_native_browser_workflow(tmp_path, monkeypatch, with_node_options):
    if with_node_options:
        monkeypatch.setenv(
            "NODE_OPTIONS", f"--require={tmp_path / 'missing-preload.cjs'}"
        )
    client = Spel()
    assert client.installed() is not None
    lease = client.reserve()
    try:
        assert client.health(lease.id).data["status"] != "ok"
        client.open(
            lease.id,
            "data:text/html,<title>Spel extension</title><main><button onclick='this.textContent=42'>Count</button><input aria-label='Name'></main>",
        )
        snapshot = client.snapshot(lease.id)
        assert "Count" in str(snapshot.data)
        assert "pos:" in str(snapshot.data)
        client.command(lease.id, ["fill", "input", "O'Reilly; --session=default"])
        client.command(lease.id, ["click", "button"])
        result = client.evaluate(
            lease.id,
            "() => ({title: document.title, count: document.querySelector('button').textContent, value: document.querySelector('input').value, quoted: '--session=default', nil: null})",
        )
        assert result.data["result"] == {
            "title": "Spel extension",
            "count": "42",
            "value": "O'Reilly; --session=default",
            "quoted": "--session=default",
            "nil": None,
        }
        # The pattern reaches the page as JSON, so its escape is the regex one only.
        found = client.evaluate(
            lease.id,
            "(p, flags) => new RegExp(p, flags).test(document.title + ' draw(')",
            args=["extension draw\\($", "i"],
        )
        assert found.data["result"] is True
        assert client.sci(lease.id, "(+ 20 22)").data["result"] in (42, "42")
        # Native annotation is full-page; unannotated captures can be viewport-only.
        client.command(lease.id, ["set", "viewport", "800", "600"])
        client.evaluate(lease.id, "document.body.style.minHeight = '1800px'")
        image = tmp_path / "browser.png"
        picture = client.screenshot(lease.id, str(image))
        assert image.read_bytes().startswith(b"\x89PNG")
        assert struct.unpack(">II", image.read_bytes()[16:24])[1] >= 1800
        viewport = tmp_path / "viewport.png"
        client.screenshot(lease.id, str(viewport), annotated=False)
        assert struct.unpack(">II", viewport.read_bytes()[16:24]) == (800, 600)
        assert picture.data["annotated"]["count"] == 2
        entries = picture.data["annotated"]["entries"]
        assert {entry["name"] for entry in entries} == {"42", "Name"}
        assert all(
            entry["ref"] and entry["mark"] and entry["bbox"] for entry in entries
        )
        assert isinstance(client.logs(lease.id).data["lines"], list)
        assert client.health(lease.id).data["status"] == "ok"
        assert (
            Spel().evaluate(lease.id, "document.title").data["result"]
            == "Spel extension"
        )
    finally:
        client.release(lease.id)
    assert not Path(str(lease.name) + ".png").exists()


def test_native_batch_replays_until_a_step_and_names_a_failed_step():
    client = Spel()
    assert client.installed() is not None
    lease = client.reserve()
    page = (
        "data:text/html,<label>Name <input id=name></label>"
        "<button onclick=\"document.title='saved:'+document.getElementById('name').value\">Save</button>"
    )
    steps = [
        {"id": "open", "command": ["open", page]},
        {"id": "name", "command": ["find", "label", "Name", "fill", "Ada"]},
        {
            "id": "save",
            "command": ["find", "role", "button", "click", "--name", "Save"],
        },
        {"id": "title", "command": ["get", "title"]},
    ]
    try:
        first = client.batch(lease.id, steps, until="name")
        assert [row["id"] for row in first.data["results"]] == ["open", "name"]
        assert client.evaluate(lease.id, "document.title").data["result"] == ""
        rest = client.batch(lease.id, steps, start="save")
        assert [row["id"] for row in rest.data["results"]] == ["save", "title"]
        assert rest.data["results"][-1]["data"] == {"title": "saved:Ada"}
        with pytest.raises(SpelError, match=r"step 'missing' \(1 of 2\) failed"):
            client.batch(
                lease.id,
                [
                    {
                        "id": "missing",
                        "command": ["click", "#missing", "--timeout", "500"],
                    },
                    {"id": "after", "command": ["reload"]},
                ],
            )
    finally:
        client.release(lease.id)


def test_native_managed_profile_persists_auth_storage_across_sessions(tmp_path):
    installed = Spel().installed()
    assert installed is not None
    binary = os.environ.get("SPEL_TEST_BINARY", installed.executable)
    code, version, _ = _execute(binary, ["version"])
    assert code == 0 and version.strip().startswith("spel ")
    client = Spel(tmp_path / "managed")
    with client._db() as db:
        db.execute(
            "INSERT INTO installation VALUES (1, ?, ?, 1)",
            (version.strip().removeprefix("spel "), binary),
        )
    profile = client.prepare_profile("login")

    class Page(BaseHTTPRequestHandler):
        def do_GET(self):
            body = b"<title>Profile storage test</title><main>Signed-in state fixture</main>"
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, format, *args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Page)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    url = f"http://127.0.0.1:{server.server_port}/"
    try:
        first = client.reserve("initial", profile="login")
        try:
            client.open(first.id, url)
            assert client.evaluate(
                first.id,
                "() => {localStorage.setItem('profile-test', 'saved'); document.cookie = 'profile-test=saved; Max-Age=3600; SameSite=Lax'; return {storage: localStorage.getItem('profile-test'), cookie: document.cookie}}",
            ).data["result"] == {"storage": "saved", "cookie": "profile-test=saved"}
        finally:
            client.release(first.id)
        assert Path(profile.path).is_dir()
        with sqlite3.connect(Path(profile.path) / "Default" / "Cookies") as cookies:
            assert ("127.0.0.1", "profile-test") in cookies.execute(
                "SELECT host_key, name FROM cookies"
            ).fetchall()
        reused = Spel(client._home).reserve("again", profile="login")
        try:
            client.open(reused.id, url)
            assert client.evaluate(
                reused.id,
                "() => ({storage: localStorage.getItem('profile-test'), cookie: document.cookie})",
            ).data["result"] == {"storage": "saved", "cookie": "profile-test=saved"}
        finally:
            client.release(reused.id)
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


# Regression, issue #207: open failed after 10 s on a slow first page load,
# such as a cold dev server, and had no timeout of its own.
def test_native_open_waits_its_timeout_for_a_slow_page(tmp_path):
    installed = Spel().installed()
    assert installed is not None
    binary = os.environ.get("SPEL_TEST_BINARY", installed.executable)
    code, version, _ = _execute(binary, ["version"])
    version = version.strip().removeprefix("spel ")
    if code or tuple(map(int, version.split("."))) < (0, 9, 58):
        pytest.skip("open --load-timeout needs native Spel 0.9.58 or newer")
    client = Spel(tmp_path / "slow")
    with client._db() as db:
        db.execute("INSERT INTO installation VALUES (1, ?, ?, 1)", (version, binary))

    class Page(BaseHTTPRequestHandler):
        def do_GET(self):
            time.sleep(12)
            body = b"<title>Slow page</title><main>Loaded</main>"
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, format, *args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Page)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    url = f"http://127.0.0.1:{server.server_port}/"
    try:
        lease = client.reserve("slow-page")
        try:
            assert client.open(lease.id, url, timeout=30).data["title"] == "Slow page"
            started = time.monotonic()
            with pytest.raises(SpelError, match="timeout|Timeout"):
                client.open(lease.id, url, timeout=2)
            assert time.monotonic() - started < 8
        finally:
            client.release(lease.id)
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


def test_native_shared_reservation_drives_one_browser(tmp_path, monkeypatch):
    installed = Spel().installed()
    assert installed is not None
    binary = os.environ.get("SPEL_TEST_BINARY", installed.executable)
    code, version, _ = _execute(binary, ["version"])
    assert code == 0 and version.strip().startswith("spel ")
    client = Spel(tmp_path / "shared")
    with client._db() as db:
        db.execute(
            "INSERT INTO installation VALUES (1, ?, ?, 1)",
            (version.strip().removeprefix("spel "), binary),
        )
    client.prepare_profile("login")
    owner, guest, outsider = (str(uuid.uuid4()) for _ in range(3))
    current = threading.local()
    monkeypatch.setattr(vis_spel, "_caller", lambda: getattr(current, "id", owner))

    class Page(BaseHTTPRequestHandler):
        def do_GET(self):
            body = b"<title>Shared reservation</title><input id='name'>"
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, format, *args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Page)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    lease = client.reserve("shared", profile="login")
    try:
        client.open(lease.id, f"http://127.0.0.1:{server.server_port}/")
        client.share(lease.id, guest)
        current.id = guest
        (seen,) = Spel(client._home).reservations(label="shared")
        assert seen.id is not None and seen.id == lease.id and not seen.is_owned
        client.evaluate(
            seen.id,
            "() => { document.querySelector('#name').value = 'from guest'; window.hits = 0 }",
        )
        with pytest.raises(SpelError, match="shared with this session"):
            client.reserve("again", profile="login")

        def hit(session):
            current.id = session
            for _ in range(5):
                Spel(client._home).evaluate(lease.id, "() => { window.hits += 1 }")

        workers = [threading.Thread(target=hit, args=(who,)) for who in (owner, guest)]
        for worker in workers:
            worker.start()
        for worker in workers:
            worker.join(timeout=120)
        current.id = outsider
        assert client.reservations(label="shared")[0].id is None
        current.id = owner
        assert client.evaluate(
            lease.id,
            "() => ({name: document.querySelector('#name').value, hits: window.hits})",
        ).data["result"] == {"name": "from guest", "hits": 10}
        client.unshare(lease.id, guest)
        current.id = guest
        assert client.reservations(label="shared")[0].id is None
    finally:
        current.id = owner
        client.release(lease.id)
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)
    assert client.reservations() == ()
    with client._db() as db:
        assert db.execute("SELECT COUNT(*) FROM shares").fetchone()[0] == 0


# Regression, issue #138: full_page=False returned an annotated full-page PNG
# and mapped controls outside the phone viewport to marks that were not visible.
def test_native_annotated_viewport_preserves_marks_and_cleanup(tmp_path):
    installation = Spel().installed()
    assert installation is not None
    binary = Path(os.environ.get("SPEL_TEST_BINARY", installation.executable)).resolve()
    code, output, error = _execute(str(binary), ["version"])
    assert code == 0, error
    version = output.strip().removeprefix("spel ")
    assert tuple(map(int, version.split("."))) >= (0, 9, 38), version
    client = Spel(tmp_path / "home")
    with client._db() as db:
        db.execute(
            "INSERT INTO installation VALUES (1, ?, ?, 1)", (version, str(binary))
        )
    lease = client.reserve()
    try:
        client.open(
            lease.id,
            "data:text/html,<title>Phone viewport</title><button>Visible</button>"
            "<button style='position:absolute;top:1400px'>Below</button>"
            "<div style='height:1800px'></div>",
        )
        client.command(lease.id, ["set", "viewport", "361", "800"])
        full = tmp_path / "full.png"
        full_result = client.screenshot(lease.id, str(full))
        assert struct.unpack(">II", full.read_bytes()[16:24])[1] > 1800
        assert {e["name"] for e in full_result.data["annotated"]["entries"]} == {
            "Visible",
            "Below",
        }
        viewport = tmp_path / "viewport.png"
        viewport_result = client.screenshot(lease.id, str(viewport), full_page=False)
        assert struct.unpack(">II", viewport.read_bytes()[16:24]) == (361, 800)
        assert [e["name"] for e in viewport_result.data["annotated"]["entries"]] == [
            "Visible"
        ]
        assert viewport_result.data["annotated"]["count"] == 1
        assert (
            client.evaluate(
                lease.id, "document.querySelectorAll('[data-spel-annotate]').length"
            ).data["result"]
            == 0
        )
        plain = tmp_path / "plain.png"
        client.screenshot(lease.id, str(plain), annotated=False)
        assert struct.unpack(">II", plain.read_bytes()[16:24]) == (361, 800)
    finally:
        client.release(lease.id)


def test_cdp_release_preserves_external_browser():
    client = Spel()
    installation = client.installed()
    assert installation is not None
    binary = installation.executable
    external = f"agent-{int(time.time())}-{uuid.uuid4().hex[:12]}-cdp-host"
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    lease = client.reserve()
    released = False
    try:
        status, _, error = _execute(
            binary,
            [
                "--session",
                external,
                "--json",
                "--no-stealth",
                "--args",
                f"--remote-debugging-port={port}",
                "open",
                "data:text/html,<title>External fixture</title>",
            ],
        )
        assert status == 0, error
        client.connect(lease.id, f"http://127.0.0.1:{port}")
        assert client.evaluate(lease.id, "document.title").data["result"] == ""
        client.evaluate(lease.id, "document.title = 'Owned automation tab'")
        client.release(lease.id)
        released = True
        status, output, error = _execute(
            binary, ["--session", external, "--json", "eval-js", "document.title"]
        )
        assert status == 0, error
        assert json.loads(output)["result"] == "External fixture"
    finally:
        if not released:
            client.release(lease.id)
        _execute(binary, ["--session", external, "--json", "close"])


def test_native_upgrade_and_rollback_preserve_live_sessions(tmp_path):
    client = Spel(tmp_path)
    leases = []
    try:
        original = client.install("0.9.33", browsers=False)
        # 0.9.33 runs an older Playwright, so it needs its own browser revision.
        code, _, error = _execute(original.executable, ["install"], timeout=600)
        assert code == 0, error
        old = client.reserve()
        leases.append(old)
        client.open(old.id, "data:text/html,<title>Original version</title>")
        upgraded = client.install(DEFAULT_VERSION, browsers=False)
        assert upgraded.version == DEFAULT_VERSION
        assert upgraded.executable != original.executable
        new = client.reserve()
        leases.append(new)
        client.open(new.id, "data:text/html,<title>Upgraded version</title>")
        assert client.install("0.9.33", browsers=False) == original
        assert (
            client.evaluate(old.id, "document.title").data["result"]
            == "Original version"
        )
        assert (
            client.evaluate(new.id, "document.title").data["result"]
            == "Upgraded version"
        )
        assert Spel(tmp_path).installed() == original
    finally:
        for lease in reversed(leases):
            client.release(lease.id)


def test_reservation_survives_idle_shutdown_and_reports_current_browser(tmp_path):
    binary = os.environ.get("SPEL_TEST_BINARY")
    if not binary:
        installed = Spel().installed()
        assert installed is not None
        binary = installed.executable
    code, version, _ = _execute(binary, ["version"])
    assert code == 0
    client = Spel(tmp_path)
    with client._db() as db:
        db.execute(
            "INSERT INTO installation VALUES (1, ?, ?, 1)",
            (version.strip().removeprefix("spel "), binary),
        )
    lease = client.reserve()
    try:
        assert client.reservations()[0].status == "reserved"
        client.open(lease.id, "about:blank")
        assert client.reservations()[0].status == "running"
        client.sci(lease.id, "(spel/set-session-idle-timeout! 500)")
        deadline = time.monotonic() + 15
        row = client.reservations()[0]
        while row.stop_reason != "idle_timeout" and time.monotonic() < deadline:
            time.sleep(0.25)
            row = client.reservations()[0]
        assert (row.status, row.stop_reason) == ("stopped", "idle_timeout")
        client.open(lease.id, "about:blank")
        assert client.reservations()[0].status == "running"
    finally:
        client.release(lease.id)
    assert client.reservations() == ()

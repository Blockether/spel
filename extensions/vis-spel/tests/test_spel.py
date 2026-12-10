import json
import sys
from concurrent.futures import ThreadPoolExecutor
from dataclasses import FrozenInstanceError

import pytest
from blockether import vis

import vis_spel
from vis_spel import Spel, SpelError
from vis_spel.install import DEFAULT_VERSION


@pytest.fixture
def client(tmp_path, monkeypatch):
    spel = Spel(tmp_path)
    binary = tmp_path / "spel"
    binary.write_text("test executable")
    with spel._db() as db:
        db.execute(
            "INSERT INTO installation VALUES (1, ?, ?, 1)", ("0.9.40", str(binary))
        )
    calls = []

    def execute(binary, arguments, **kwargs):
        calls.append((binary, arguments, kwargs))
        return 0, json.dumps({"result": {"ok": True}}), ""

    monkeypatch.setattr(vis_spel, "_execute", execute)
    monkeypatch.setattr(vis_spel, "_chromium_installed", lambda binary: True)
    return spel, calls


def test_reservations_survive_workers_and_reload(client):
    spel, calls = client
    lease = spel.reserve("checkout")
    assert lease.name.startswith("agent-")
    with pytest.raises(FrozenInstanceError):
        lease.id = "changed"
    other = Spel(spel._home)
    with pytest.raises(SpelError, match="already reserved"):
        other.reserve("checkout")
    other.open(lease.id, "about:blank")
    assert calls[-1][1][1] == lease.name
    other.release(lease.id)
    with pytest.raises(SpelError, match="released"):
        spel.health(lease.id)
    assert spel.reserve("checkout").id != lease.id


SESSION_A = "11111111-1111-4111-8111-111111111111"
SESSION_B = "22222222-2222-4222-8222-222222222222"


@pytest.fixture
def caller(monkeypatch):
    """Set the calling Vis session; None is a call outside Vis."""
    current = {"id": SESSION_A}
    monkeypatch.setattr(vis_spel, "_caller", lambda: current["id"])
    return current


# Regression, vis#425: a second session that knew only the profile name got
# "That label or profile is already reserved" with no holder and no way on,
# so it prepared a second profile and signed in again.
def test_conflicts_name_the_holder_and_the_handover(client, caller):
    spel, _ = client
    spel.prepare_profile("work")
    owner = spel.reserve("sign-in", profile="work", headed=True)
    caller["id"] = SESSION_B
    with pytest.raises(SpelError) as profile_error:
        spel.reserve("receiver", profile="work")
    message = str(profile_error.value)
    assert message.startswith("Profile 'work' is already reserved as 'sign-in'")
    assert f"Vis session {SESSION_A}" in message
    assert f"spel.hand_over(id, '{SESSION_B}')" in message
    assert owner.id not in message
    with pytest.raises(SpelError, match="^Label 'sign-in' is already reserved"):
        spel.reserve("sign-in")
    caller["id"] = SESSION_A
    with pytest.raises(SpelError, match=f"by this session as 'sign-in', id {owner.id}"):
        Spel(spel._home).reserve("again", profile="work")


def test_only_the_owner_sees_the_id_after_reload(client):
    spel, _ = client
    with vis.testing.LocalBackend() as backend:
        with backend.bind(session_id=SESSION_A):
            spel.prepare_profile("work")
            owner = spel.reserve("sign-in", profile="work")
            (mine,) = Spel(spel._home).reservations(profile="work")
            assert (mine.label, mine.profile, mine.owner) == (
                "sign-in",
                "work",
                SESSION_A,
            )
            assert mine.is_owned and mine.id == owner.id and mine.created
        with backend.bind(session_id=SESSION_B):
            (theirs,) = spel.reservations(label="sign-in")
            assert (theirs.owner, theirs.is_owned, theirs.id) == (
                SESSION_A,
                False,
                None,
            )
            assert spel.reservations(label="other") == ()


def test_handover_moves_ownership_and_keeps_the_browser(client, caller):
    spel, calls = client
    spel.prepare_profile("work")
    lease = spel.reserve("sign-in", profile="work", headed=True)
    spel.open(lease.id, "about:blank")
    started = len(calls)
    assert spel.hand_over(lease.id, f"vis_session_id#{SESSION_B}") == lease
    assert len(calls) == started
    assert spel.reservations()[0].id is None
    caller["id"] = SESSION_B
    (received,) = spel.reservations(profile="work")
    assert (received.id, received.owner, received.started) == (
        lease.id,
        SESSION_B,
        True,
    )
    spel.release(received.id)
    assert spel.reservations() == ()


SESSION_C = "33333333-3333-4333-8333-333333333333"


def test_share_lets_another_session_use_the_same_browser(client, caller):
    spel, calls = client
    spel.prepare_profile("work")
    lease = spel.reserve("sign-in", profile="work", headed=True)
    spel.open(lease.id, "about:blank")
    started = len(calls)
    assert spel.share(lease.id, f"vis_session_id#{SESSION_B}") == lease
    assert spel.share(lease.id, SESSION_B) == lease
    assert spel.share(lease.id, SESSION_A) == lease
    assert len(calls) == started
    (mine,) = spel.reservations()
    assert (mine.owner, mine.is_owned, mine.shared) == (SESSION_A, True, (SESSION_B,))
    caller["id"] = SESSION_B
    (shared,) = spel.reservations(label="sign-in")
    assert (shared.id, shared.owner, shared.is_owned) == (lease.id, SESSION_A, False)
    with pytest.raises(SpelError, match=f"shared with this session, id {lease.id}"):
        spel.reserve("again", profile="work")
    spel.open(shared.id, "about:blank")
    assert calls[-1][1][1] == lease.name
    caller["id"] = SESSION_C
    (outside,) = spel.reservations()
    assert outside.id is None
    message = str(pytest.raises(SpelError, spel.reserve, "sign-in").value)
    assert f"spel.share(id, '{SESSION_C}')" in message
    assert lease.id not in message


def test_unshare_hides_the_id_and_keeps_the_browser(client, caller):
    spel, calls = client
    lease = spel.reserve("sign-in")
    spel.share(lease.id, SESSION_B)
    spel.share(lease.id, SESSION_C)
    started = len(calls)
    assert spel.unshare(lease.id, SESSION_B) == lease
    assert spel.unshare(lease.id, SESSION_B) == lease
    assert len(calls) == started
    assert spel.reservations()[0].shared == (SESSION_C,)
    caller["id"] = SESSION_B
    assert spel.reservations()[0].id is None


def test_handover_and_release_clear_the_shares(client, caller):
    spel, _ = client
    lease = spel.reserve("sign-in")
    spel.share(lease.id, SESSION_B)
    spel.share(lease.id, SESSION_C)
    spel.hand_over(lease.id, SESSION_B)
    (row,) = spel.reservations()
    assert (row.owner, row.shared, row.id) == (SESSION_B, (SESSION_C,), None)
    caller["id"] = SESSION_B
    spel.release(lease.id)
    renewed = spel.reserve("sign-in")
    assert spel.reservations()[0].shared == ()
    caller["id"] = SESSION_C
    assert spel.reservations()[0].id is None
    assert renewed.id != lease.id


def test_a_release_by_an_older_vis_spel_leaves_no_share(client, caller):
    spel, _ = client
    lease = spel.reserve("sign-in")
    spel.share(lease.id, SESSION_B)
    with spel._db() as db:  # what vis-spel 0.1.35 does on release
        db.execute("DELETE FROM reservations WHERE id=?", (lease.id,))
    with spel._db() as db:
        assert db.execute("SELECT COUNT(*) FROM shares").fetchone()[0] == 0


@pytest.mark.parametrize("target", ["", "default", SESSION_B[:-1]])
def test_share_needs_a_session_id(client, caller, target):
    spel, _ = client
    lease = spel.reserve("sign-in")
    for method in (spel.share, spel.unshare):
        with pytest.raises(ValueError, match="Vis session id"):
            method(lease.id, target)
    assert spel.reservations()[0].shared == ()


@pytest.mark.parametrize("target", ["", "default", SESSION_B[:-1], "x" + SESSION_B])
def test_handover_needs_a_session_id(client, caller, target):
    spel, _ = client
    lease = spel.reserve("sign-in")
    with pytest.raises(ValueError, match="Vis session id"):
        spel.hand_over(lease.id, target)
    assert spel.reservations()[0].owner == SESSION_A


def test_failed_release_keeps_the_reservation_and_its_owner(
    client, caller, monkeypatch
):
    spel, _ = client
    lease = spel.reserve("sign-in")
    monkeypatch.setattr(
        vis_spel, "_execute", lambda *a, **k: (1, json.dumps({"error": "busy"}), "")
    )
    with pytest.raises(SpelError, match="close failed"):
        spel.release(lease.id)
    (kept,) = spel.reservations()
    assert (kept.id, kept.owner) == (lease.id, SESSION_A)


def test_reservations_outside_vis_have_no_owner(client, caller):
    spel, _ = client
    caller["id"] = None
    lease = spel.reserve("cli")
    (row,) = spel.reservations()
    assert (row.owner, row.is_owned, row.id) == (None, False, None)
    with pytest.raises(SpelError, match="outside Vis or before vis-spel 0.1.22"):
        spel.reserve("cli")
    spel.release(lease.id)


# Regression: a reservation without an owner kept its label and profile for good.
# No Vis session could read its id, and the conflict said to ask a holder that
# did not exist.
def test_a_vis_session_takes_a_reservation_without_owner(client, caller):
    spel, calls = client
    spel.prepare_profile("work")
    caller["id"] = None
    orphan = spel.reserve("sign-in", profile="work")
    assert spel.reservations()[0].id is None
    caller["id"] = SESSION_B
    with pytest.raises(SpelError) as conflict:
        spel.reserve("mine", profile="work")
    message = str(conflict.value)
    assert "Profile 'work' is already reserved as 'sign-in'" in message
    assert "spel.reservations(label='sign-in')" in message
    assert f"spel.hand_over(id, '{SESSION_B}')" in message
    assert "Ask the holder" not in message and orphan.id not in message
    (row,) = spel.reservations(label="sign-in")
    assert (row.owner, row.is_owned, row.id) == (None, False, orphan.id)
    spel.hand_over(row.id, SESSION_B)
    (taken,) = spel.reservations()
    assert (taken.owner, taken.is_owned, taken.id) == (SESSION_B, True, orphan.id)
    caller["id"] = SESSION_A
    assert spel.reservations()[0].id is None
    assert calls == []


def test_concurrent_reservation_is_atomic(client):
    spel, _ = client

    def attempt(_):
        try:
            return Spel(spel._home).reserve("shared")
        except SpelError:
            return None

    with ThreadPoolExecutor(max_workers=6) as pool:
        leases = list(pool.map(attempt, range(12)))
    assert sum(lease is not None for lease in leases) == 1


def test_prepared_profile_survives_release_and_new_reservation(client):
    spel, calls = client
    prepared = spel.prepare_profile("x-com")
    assert prepared.name == "x-com"
    assert prepared.path == str(spel._home / "profiles" / "x-com")
    assert (spel._home / "profiles" / "x-com").is_dir()
    lease = spel.reserve("initial-login", profile="x-com", headed=True)
    spel.open(lease.id, "https://x.com/")
    assert calls[-1][1][-2:] == ["open", "https://x.com/"]
    assert calls[-1][1][calls[-1][1].index("--profile") + 1] == prepared.path
    assert "--headed" in calls[-1][1]
    spel.release(lease.id)
    assert spel.prepare_profile("x-com") == prepared
    reused = Spel(spel._home).reserve("next-visit", profile="x-com")
    Spel(spel._home).open(reused.id, "https://x.com/")
    assert calls[-1][1][calls[-1][1].index("--profile") + 1] == prepared.path
    Spel(spel._home).release(reused.id)
    assert prepared.path == str(spel._home / "profiles" / "x-com")


def test_lightpanda_reservation_uses_engine_and_survives_reload(client):
    spel, calls = client
    with pytest.raises(SpelError, match="0.9.41 or newer"):
        spel.reserve(browser="lightpanda")
    with spel._db() as db:
        db.execute("UPDATE installation SET version='0.9.41'")
    lease = spel.reserve("text-browser", browser="lightpanda")
    Spel(spel._home).open(lease.id, "https://example.com/")
    flags = calls[-1][1]
    assert flags[flags.index("--engine") + 1] == "lightpanda"
    assert "--browser" not in flags
    assert "--headed" not in flags
    Spel(spel._home).release(lease.id)
    assert calls[-1][1][-1] == "close"


def test_lightpanda_rejects_headed_profiles_and_external_cdp(client):
    spel, calls = client
    with spel._db() as db:
        db.execute("UPDATE installation SET version='0.9.41'")
    with pytest.raises(ValueError, match="headless"):
        spel.reserve(browser="lightpanda", headed=True)
    with pytest.raises(ValueError, match="Chromium"):
        spel.reserve(browser="lightpanda", profile="login")
    lease = spel.reserve(browser="lightpanda")
    with pytest.raises(ValueError, match="Chromium"):
        spel.connect(lease.id, "http://127.0.0.1:9222")
    assert not calls
    spel.release(lease.id)


def test_undetected_reservation_passes_the_patchright_flag(client):
    spel, calls = client
    with pytest.raises(ValueError, match="Chromium"):
        spel.reserve(browser="firefox", undetected=True)
    with spel._db() as db:
        db.execute("UPDATE installation SET version='0.9.46'")
    with pytest.raises(SpelError, match="Spel 0.9.47 or newer"):
        spel.reserve(undetected=True)
    assert not calls
    with spel._db() as db:
        db.execute("UPDATE installation SET version='0.9.47'")
    lease = spel.reserve("stealthy", undetected=True)
    plain = spel.reserve("plain")
    Spel(spel._home).open(lease.id, "https://example.com/")
    assert "--undetected" in calls[-1][1]
    Spel(spel._home).open(plain.id, "https://example.com/")
    assert "--undetected" not in calls[-1][1]
    rows = {row["label"]: row for row in spel.health().data["reservations"]}
    assert rows["stealthy"]["undetected"] is True
    assert rows["plain"]["undetected"] is False
    spel.release(lease.id)
    spel.release(plain.id)


def test_channel_reservation_launches_the_selected_browser_build(client):
    spel, calls = client
    with pytest.raises(ValueError, match="Chromium"):
        spel.reserve(browser="firefox", channel="chrome")
    with pytest.raises(ValueError, match="channel"):
        spel.reserve(channel="safari")
    assert not calls
    with spel._db() as db:
        db.execute("UPDATE installation SET version='0.9.47'")
    lease = spel.reserve("branded", headed=True, undetected=True, channel="chrome")
    plain = spel.reserve("plain")
    Spel(spel._home).open(lease.id, "https://example.com/")
    argv = calls[-1][1]
    assert argv[argv.index("--channel") + 1] == "chrome"
    assert "--undetected" in argv and "--headed" in argv
    Spel(spel._home).open(plain.id, "https://example.com/")
    assert "--channel" not in calls[-1][1]
    rows = {row["label"]: row for row in spel.health().data["reservations"]}
    assert rows["branded"]["channel"] == "chrome"
    assert rows["plain"]["channel"] is None
    spel.release(lease.id)
    spel.release(plain.id)


def test_managed_profiles_are_private_and_keep_existing_data(client):
    spel, calls = client
    prepared = spel.prepare_profile("work")
    path = spel._home / "profiles" / "work"
    (path / "session-marker").write_text("kept")
    assert spel.prepare_profile("work") == prepared
    assert (path / "session-marker").read_text() == "kept"
    assert path.stat().st_mode & 0o077 == 0
    assert path.parent.stat().st_mode & 0o077 == 0
    with pytest.raises(ValueError, match="prepare_profile"):
        spel.reserve(profile="unprepared")
    with pytest.raises(ValueError, match="Chromium"):
        spel.reserve(profile="work", browser="webkit")
    with spel._db() as db:
        db.execute("UPDATE installation SET version='0.9.39'")
    with pytest.raises(SpelError, match="Spel 0.9.40 or newer"):
        spel.reserve(profile="work")
    with spel._db() as db:
        db.execute("UPDATE installation SET version='0.9.40'")
    lease = spel.reserve(profile="work")
    with pytest.raises(ValueError, match="CDP cannot use"):
        spel.connect(lease.id, "http://127.0.0.1:9222")
    assert not calls
    spel.release(lease.id)


@pytest.mark.parametrize("name", ["", "../other", "x y", "x" * 81, None])
def test_invalid_profile_names_do_not_create_directories(client, name):
    spel, calls = client
    with pytest.raises(ValueError, match="profile name"):
        spel.prepare_profile(name)
    assert not (spel._home / "profiles").exists()
    assert not calls


def test_profile_symlinks_and_public_directories_are_refused(client, tmp_path):
    spel, calls = client
    root = spel._home / "profiles"
    root.mkdir(mode=0o700)
    (root / "linked").symlink_to(tmp_path, target_is_directory=True)
    with pytest.raises(SpelError, match="not links"):
        spel.prepare_profile("linked")
    root.chmod(0o755)
    with pytest.raises(SpelError, match="private"):
        spel.prepare_profile("new")
    assert not calls


def test_profile_is_exclusive_across_workers_and_released_on_close(client):
    spel, _ = client
    spel.prepare_profile("shared")

    def attempt(index):
        try:
            return Spel(spel._home).reserve(f"task-{index}", profile="shared")
        except SpelError:
            return None

    with ThreadPoolExecutor(max_workers=6) as pool:
        leases = list(pool.map(attempt, range(12)))
    assert sum(lease is not None for lease in leases) == 1
    lease = next(lease for lease in leases if lease is not None)
    with pytest.raises(SpelError, match="already reserved"):
        spel.reserve("different-label", profile="shared")
    spel.release(lease.id)
    assert spel.reserve("reused", profile="shared").id != lease.id


def test_read_and_reserve_never_start_browser(client):
    spel, calls = client
    assert spel.installed().version == "0.9.40"
    spel.reserve()
    assert not calls


def test_missing_install_does_not_install_implicitly(tmp_path):
    spel = Spel(tmp_path)
    assert spel.installed() is None
    with pytest.raises(SpelError, match="install explicitly"):
        spel.reserve()


@pytest.mark.parametrize("label", ["default", "", "../other", "x y", "x" * 81])
def test_invalid_labels(client, label):
    with pytest.raises(ValueError):
        client[0].reserve(label)


@pytest.mark.parametrize("identifier", ["default", "agent-other", "--all", "a" * 32])
def test_unknown_sessions_never_run(client, identifier):
    spel, calls = client
    with pytest.raises((ValueError, SpelError)):
        spel.release(identifier)
    assert not calls


def test_argv_and_stdin_preserve_javascript(client):
    spel, calls = client
    lease = spel.reserve()
    script = (
        "() => ({text: `quote ' \" --session=default`, items: [1, 2], value: null})"
    )
    result = spel.evaluate(lease.id, script, timeout=45)
    _, arguments, kwargs = calls[-1]
    assert arguments[-2:] == ["eval-js", "--stdin"]
    assert "--session" in arguments and arguments[1] == lease.name
    assert "--no-stealth" in arguments
    assert kwargs == {"stdin": script, "timeout": 45}
    assert result.data == {"result": {"ok": True}}
    spel.sci(lease.id, '(str "--session=default")')
    assert calls[-1][1][-2:] == ["eval-sci", "--stdin"]


# A pattern pasted into a /regex/ literal was escaped twice and did not parse.
# With args, data reaches the function as JSON and needs no JavaScript escaping.
def test_evaluate_passes_args_as_json(client):
    spel, calls = client
    lease = spel.reserve()
    pattern = "draw\\(|ż"
    spel.evaluate(lease.id, "(p, n) => n // count", args=[pattern, {"n": 1}])
    assert calls[-1][1][-2:] == ["eval-js", "--stdin"]
    assert (
        calls[-1][2]["stdin"] == '((p, n) => n // count\n)(...["draw\\\\(|ż",{"n":1}])'
    )
    spel.evaluate(lease.id, "document.title")
    assert calls[-1][2]["stdin"] == "document.title"
    count = len(calls)
    for bad in ("draw", [object()], [float("nan")]):
        with pytest.raises(TypeError, match="args must be"):
            spel.evaluate(lease.id, "(p) => p", args=bad)
    assert len(calls) == count


@pytest.mark.parametrize(
    "arguments",
    [
        ["close"],
        ["batch"],
        ["session", "list"],
        ["bridge"],
        ["bridge", "use"],
        ["bridge", "--eject-extension"],
        ["click", "--session=default"],
        ["fill", "#input", "--cdp"],
        ["click", "--all-sessions"],
        ["get", "url", "--json"],
        ["tab", "list", "--provider=ios"],
        ["click", "#go", "--channel", "msedge"],
        ["click", "#go", "--no-undetected"],
        ["click", "#go", "--command-budget", "900000"],
        ["click", "#go", "--command-budget=900000"],
    ],
)
def test_command_cannot_escape_reservation(client, arguments):
    spel, calls = client
    with pytest.raises(ValueError):
        spel.command(spel.reserve().id, arguments)
    assert not calls


# Regression, issue #137: blocked help flags hid the supported discovery path.
def test_command_help_failures_recommend_help(client):
    spel, calls = client
    lease = spel.reserve()
    for arguments in (["viewport", "--help"], ["set", "--help"]):
        with pytest.raises(ValueError, match=r"spel.help.*spel.command"):
            spel.command(lease.id, arguments)
    assert not calls


# Regression, issue #197: refusals did not name the dedicated tool.
@pytest.mark.parametrize(
    ("actions", "tool"),
    [
        ("open goto navigate", "spel.open(session, url)"),
        ("eval eval-js evaluate js", "spel.evaluate(session, code)"),
        ("eval-sci sci", "spel.sci(session, code)"),
        ("snapshot", "spel.snapshot(session)"),
        ("screenshot", "spel.screenshot(session, path)"),
        ("close quit", "spel.release(session)"),
        ("health", "spel.health(session)"),
        ("cancel", "spel.cancel(session, command_id)"),
    ],
)
def test_command_names_the_dedicated_tool(client, actions, tool):
    spel, calls = client
    lease = spel.reserve()
    for action in actions.split():
        with pytest.raises(ValueError) as error:
            spel.command(lease.id, [action])
        assert tool in str(error.value)
    assert not calls


# Regression, issue #197: typos and malformed lists got the same generic refusal.
def test_command_suggests_actions_and_explains_argument_shape(client):
    spel, calls = client
    lease = spel.reserve()
    with pytest.raises(ValueError, match=r"'clik'.*Closest actions: click"):
        spel.command(lease.id, ["clik"])
    with pytest.raises(ValueError, match=r"screenshot \(spel\.screenshot"):
        spel.command(lease.id, ["screnshot"])
    for arguments in ("click", ("click",), [], [[]], ["click", 1]):
        with pytest.raises(ValueError, match="list of strings"):
            spel.command(lease.id, arguments)
    assert not calls


def _batch_report(rows):
    """Fake native batch: echo each stdin step with the given (success, error)."""

    def execute(binary, arguments, *, stdin: str, **kwargs):
        steps = json.loads(stdin)
        results = [
            {"cmd": step, "success": ok, "data": {"echo": step}, "error": error}
            for step, (ok, error) in zip(steps, rows, strict=False)
        ]
        ok = all(row["success"] for row in results)
        report = {"count": len(results), "success": ok, "results": results}
        return (0 if ok else 1), json.dumps(report), ""

    return execute


def test_batch_runs_steps_until_an_id(client, monkeypatch):
    spel, calls = client
    sent = []

    def execute(binary, arguments, **kwargs):
        sent.append((arguments, json.loads(kwargs["stdin"])))
        return _batch_report([(True, None)] * 3)(binary, arguments, **kwargs)

    monkeypatch.setattr(vis_spel, "_execute", execute)
    steps = [
        {"id": "open", "command": ["open", "https://example.com"]},
        ["find", "label", "Email", "fill", "ada@example.com"],
        {
            "id": "submit",
            "command": ["find", "role", "button", "click", "--name", "Go"],
        },
        {"id": "ready", "command": ["wait", "--text", "Dashboard"]},
    ]
    result = spel.batch(spel.reserve().id, steps, until="submit")
    arguments, stdin = sent[-1]
    assert arguments[-2:] == ["batch", "--bail"]
    assert stdin == [
        step["command"] if isinstance(step, dict) else step for step in steps[:3]
    ]
    assert [row["id"] for row in result.data["results"]] == ["open", None, "submit"]


def test_batch_failure_names_the_step(client, monkeypatch):
    spel, _ = client
    monkeypatch.setattr(
        vis_spel, "_execute", _batch_report([(True, None), (False, "no element")])
    )
    steps = [["open", "about:blank"], {"id": "save", "command": ["click", "#save"]}]
    with pytest.raises(SpelError, match=r"step 'save' \(2 of 2\) failed: no element"):
        spel.batch(spel.reserve().id, steps)


def test_batch_runs_from_a_start_id_to_an_until_id(client, monkeypatch):
    spel, _ = client
    sent = []
    report = _batch_report([(True, None)] * 2)

    def execute(binary, arguments, **kwargs):
        sent.append(json.loads(kwargs["stdin"]))
        return report(binary, arguments, **kwargs)

    monkeypatch.setattr(vis_spel, "_execute", execute)
    steps = [
        {"id": name, "command": ["click", f"#{name}"]} for name in ("a", "b", "c", "d")
    ]
    result = spel.batch(spel.reserve().id, steps, start="b", until="c")
    assert sent == [[["click", "#b"], ["click", "#c"]]]
    assert [row["id"] for row in result.data["results"]] == ["b", "c"]


def test_batch_output_keeps_logs_and_eval_results_around_a_pause(client, monkeypatch):
    spel, _ = client
    events = []

    def execute(binary, arguments, *, stdin: str, **kwargs):
        steps = json.loads(stdin)
        events.append(("browser", steps))
        results = [
            {"cmd": step, "success": True, "data": {"result": {"n": index}}}
            for index, step in enumerate(steps)
        ]
        report = {"count": len(results), "success": True, "results": results}
        return 0, json.dumps(report), ""

    def ask(title, *nodes, **options):
        events.append(("pause", nodes[0]["text"], options["timeout_ms"]))
        return True

    monkeypatch.setattr(vis_spel, "_execute", execute)
    monkeypatch.setattr(vis_spel.vis.hitl, "ask", ask)
    steps = [
        ["open", "https://example.com/login"],
        {"id": "note", "command": ["log", "Opened the sign-in page"]},
        {"id": "count", "command": ["eval-js", "({n: 0})"]},
        {
            "id": "sign-in",
            "command": ["pause", "Sign in, then Continue", "--timeout", "60"],
        },
        {"id": "user", "command": ["eval-js", "({n: 0})"]},
    ]
    result = spel.batch(spel.reserve().id, steps)
    assert events == [
        ("browser", [["open", "https://example.com/login"], ["eval-js", "({n: 0})"]]),
        ("pause", "Sign in, then Continue", 60000),
        ("browser", [["eval-js", "({n: 0})"]]),
    ]
    assert result.data["output"] == [
        {"id": "note", "log": "Opened the sign-in page"},
        {"id": "count", "value": {"n": 1}},
        {"id": "user", "value": {"n": 0}},
    ]
    assert [row["id"] for row in result.data["results"]] == [
        None,
        "note",
        "count",
        "sign-in",
        "user",
    ]


def test_batch_stop_at_a_pause_skips_later_steps(client, monkeypatch):
    spel, calls = client

    class Stopped:
        reason = "cancelled"

        def __bool__(self):
            return False

    monkeypatch.setattr(vis_spel.vis.hitl, "ask", lambda *args, **kwargs: Stopped())
    steps = [{"id": "sign-in", "command": ["pause", "Sign in"]}, ["click", "#next"]]
    with pytest.raises(
        SpelError, match=r"step 'sign-in' got no Continue \(cancelled\)"
    ):
        spel.batch(spel.reserve().id, steps)
    assert not calls


def test_batch_secret_reaches_the_page_but_not_the_result(client, monkeypatch):
    spel, _ = client
    secret = "hunter2-secret"
    sent = []

    class Answer:
        def __bool__(self):
            return True

        def __getitem__(self, name):
            return f"vis-secret:{name}"

        def reveal(self, name):
            return secret

    forgotten = []
    monkeypatch.setattr(vis_spel.vis.hitl, "ask", lambda *args, **kwargs: Answer())
    monkeypatch.setattr(vis_spel.vis.secrets, "forget", forgotten.append)
    report = _batch_report([(True, None)])

    def execute(binary, arguments, **kwargs):
        sent.append(json.loads(kwargs["stdin"]))
        return report(binary, arguments, **kwargs)

    monkeypatch.setattr(vis_spel, "_execute", execute)
    step = ["find", "label", "Password", "fill", "${PASSWORD}"]
    result = spel.batch(spel.reserve().id, [step], secrets={"PASSWORD": "Password"})
    assert sent == [[step[:-1] + [secret]]]
    assert secret not in json.dumps(result.data)
    assert result.data["results"][0]["cmd"] == step
    assert forgotten == ["vis-secret:PASSWORD"]


@pytest.mark.parametrize(
    ("steps", "options"),
    [
        ([], {}),
        ([["click", "#go", "--session", "other"]], {}),
        ([["close"]], {}),
        ([["open", "javascript:alert(1)"]], {}),
        ([["auth", "save", "site"]], {}),
        ([["eval-js", "--stdin"]], {}),
        ([{"id": "a", "command": ["reload"]}, {"id": "a", "command": ["reload"]}], {}),
        ([["reload"]], {"until": "missing"}),
        (
            [{"id": "a", "command": ["reload"]}, {"id": "b", "command": ["reload"]}],
            {"start": "b", "until": "a"},
        ),
        ([["log"]], {}),
        ([["pause", "Sign in", "--timeout", "0"]], {}),
        ([["fill", "#password", "${PASSWORD}"]], {}),
    ],
)
def test_batch_refuses_unsafe_steps_before_running(client, steps, options):
    spel, calls = client
    lease = spel.reserve()
    with pytest.raises(ValueError):
        spel.batch(lease.id, steps, **options)
    assert not calls


def test_command_preserves_arguments_without_shell(client):
    spel, calls = client
    text = "text; $(not-a-command) ' quoted"
    spel.command(spel.reserve().id, ["fill", "@ref", text])
    assert calls[-1][1][-3:] == ["fill", "@ref", text]


# Regression, vis#382 follow-up: spel.command refused `mouse`, so agents had no
# real coordinate input and fell back to a separate Node Playwright script.
@pytest.mark.parametrize(
    "arguments",
    [
        ["mouse", "move", "86", "211"],
        ["mouse", "down"],
        ["mouse", "up", "left"],
        ["mouse", "wheel", "120", "0"],
    ],
)
def test_command_passes_mouse_input(client, arguments):
    spel, calls = client
    spel.command(spel.reserve().id, arguments)
    assert calls[-1][1][-len(arguments) :] == arguments


def test_cdp_requires_unused_chromium_reservation(client):
    spel, calls = client
    lease = spel.reserve()
    spel.connect(lease.id, "http://127.0.0.1:9222")
    assert calls[-1][1][-2:] == ["open", "about:blank"]
    assert "http://127.0.0.1:9222" in calls[-1][1]
    with pytest.raises(SpelError, match="already used"):
        spel.connect(lease.id, "http://127.0.0.1:9223")
    with pytest.raises(ValueError, match="Chromium"):
        spel.connect(spel.reserve(browser="firefox").id, "http://127.0.0.1:9222")


@pytest.mark.parametrize(
    "endpoint",
    [
        "9222",
        "ftp://127.0.0.1",
        "http://user:password@127.0.0.1",
        "ws://127.0.0.1?token=private",
        "http://127.0.0.1/#fragment",
    ],
)
def test_invalid_cdp_never_runs(client, endpoint):
    spel, calls = client
    with pytest.raises(ValueError):
        spel.connect(spel.reserve().id, endpoint)
    assert not calls


def test_no_retry_and_failed_release_retains_lease(client, monkeypatch):
    spel, _ = client
    lease = spel.reserve("retry")
    calls = []

    def fail(*args, **kwargs):
        calls.append(args)
        return 1, '{"error":"Ref missing. Take a fresh snapshot."}', "warning"

    monkeypatch.setattr(vis_spel, "_execute", fail)
    with pytest.raises(SpelError, match="fresh snapshot"):
        spel.release(lease.id)
    assert len(calls) == 1
    assert spel._reservation(lease.id)["label"] == "retry"


def test_health_returns_unhealthy_state_and_does_not_mark_started(client, monkeypatch):
    spel, _ = client
    lease = spel.reserve()
    monkeypatch.setattr(
        vis_spel, "_execute", lambda *a, **k: (1, '{"status":"stopped"}', "")
    )
    assert spel.health(lease.id).data["status"] == "stopped"
    assert not spel._reservation(lease.id)["started"]


def test_health_without_session_reports_spel_and_reservations_without_ids(
    client, monkeypatch
):
    spel, _ = client
    spel.prepare_profile("work")
    checkout = spel.reserve("checkout")
    signin = spel.reserve("sign-in", profile="work", headed=True)
    spel.open(checkout.id, "about:blank")
    monkeypatch.setattr(
        vis_spel,
        "_execute",
        lambda *a, **k: (
            1,
            json.dumps({"status": "down", "last_exit": "session idle timeout (15m)"}),
            "",
        ),
    )
    result = spel.health()
    assert (result.session, result.action) == ("", "health")
    assert result.data["status"] == "ok"
    assert result.data["version"] == "0.9.40"
    assert result.data["browsers_installed"] is True
    assert result.data["reservations"] == [
        {
            "label": "checkout",
            "browser": "chromium",
            "headed": False,
            "cdp": False,
            "profile": None,
            "channel": None,
            "undetected": False,
            "started": True,
            "status": "stopped",
            "stop_reason": "idle_timeout",
        },
        {
            "label": "sign-in",
            "browser": "chromium",
            "headed": True,
            "cdp": False,
            "profile": "work",
            "channel": None,
            "undetected": False,
            "started": False,
            "status": "reserved",
            "stop_reason": None,
        },
    ]
    text = json.dumps(result.data)
    assert checkout.id not in text and signin.id not in text
    assert str(spel._home) not in text
    assert not spel.spec("spel.health").parameters[0].required


def test_health_without_session_reports_missing_installation(tmp_path, monkeypatch):
    monkeypatch.setattr(
        vis_spel, "_execute", lambda *a, **k: pytest.fail("health() ran Spel")
    )
    assert Spel(tmp_path).health().data == {
        "status": "not_installed",
        "version": None,
        "browsers_installed": None,
        "reservations": [],
    }


# Regression, vis#382 follow-up: snapshots could not reach iframes, and --all was refused.
def test_snapshot_frames_includes_iframes(client):
    spel, calls = client
    lease = spel.reserve()
    spel.snapshot(lease.id, frames=True)
    assert calls[-1][1][-4:] == ["snapshot", "-c", "-i", "--all"]
    with pytest.raises(ValueError, match="scope and frames"):
        spel.snapshot(lease.id, scope="#main", frames=True)
    with pytest.raises(TypeError, match="frames must be a bool"):
        spel.snapshot(lease.id, frames="yes")  # pyright: ignore[reportArgumentType]


def test_snapshot_scope_and_screenshot_are_explicit(client, tmp_path):
    spel, calls = client
    lease = spel.reserve()
    spel.snapshot(lease.id, scope="#main", depth=5)
    assert calls[-1][1][-7:] == ["snapshot", "-c", "-i", "-s", "#main", "-d", "5"]
    target = tmp_path / "capture.png"
    spel.screenshot(lease.id, str(target))
    assert calls[-1][1][-3:] == ["screenshot", str(target), "-a"]


# Regression, issue #201: all invalid screenshot paths got the same message.
def test_screenshot_names_the_path_and_rule(client, tmp_path):
    spel, calls = client
    lease = spel.reserve()
    existing = tmp_path / "exists.png"
    existing.touch()
    symlink = tmp_path / "broken.png"
    symlink.symlink_to(tmp_path / "no-target.png")
    for target, reason in [
        ("relative.png", "not absolute"),
        (str(existing), "already exists"),
        (str(symlink), "already exists"),
        (str(tmp_path / "missing" / "capture.png"), "no parent directory"),
    ]:
        with pytest.raises(ValueError, match=reason) as error:
            spel.screenshot(lease.id, target)
        assert target in str(error.value)
    assert not calls


# Regression, Blockether/spel#147: an agent called snapshot(selector=...) and failed,
# because only scope was accepted.
def test_snapshot_selector_is_an_alias_of_scope(client):
    spel, calls = client
    lease = spel.reserve()
    spel.snapshot(lease.id, scope="#main")
    by_scope = calls[-1][1]
    spel.snapshot(lease.id, selector="#main")
    assert calls[-1][1] == by_scope
    spel.snapshot(lease.id, scope="#main", selector="#main")
    assert calls[-1][1] == by_scope
    count = len(calls)
    with pytest.raises(ValueError, match="scope and selector"):
        spel.snapshot(lease.id, scope="#main", selector="#nav")
    with pytest.raises(ValueError, match="scope and frames"):
        spel.snapshot(lease.id, selector="#main", frames=True)
    assert len(calls) == count


# Regression, issue #138: explicit full_page=False silently produced full-page annotated PNGs.
@pytest.mark.parametrize(
    ("annotated", "full_page", "flags"),
    [
        (True, None, ["-a"]),
        (True, False, ["-a", "--viewport"]),
        (True, True, ["-a", "-f"]),
        (False, None, []),
        (False, False, []),
        (False, True, ["-f"]),
    ],
)
def test_screenshot_capture_modes(
    client, tmp_path, annotated, full_page, flags, monkeypatch
):
    spel, calls = client
    lease = spel.reserve()
    original_execute = vis_spel._execute

    def current_execute(binary, arguments, **kwargs):
        if arguments == ["version"]:
            calls.append((binary, arguments, kwargs))
            return 0, "spel 0.9.38\n", ""
        return original_execute(binary, arguments, **kwargs)

    monkeypatch.setattr(vis_spel, "_execute", current_execute)
    target = str(tmp_path / "mode.png")
    kwargs = {"annotated": annotated}
    if full_page is not None:
        kwargs["full_page"] = full_page
    spel.screenshot(lease.id, target, **kwargs)
    assert calls[-1][1][-2 - len(flags) :] == ["screenshot", target, *flags]
    if annotated and full_page is False:
        assert calls[-2][1] == ["version"]
        assert calls[-2][0] == calls[-1][0]


# Regression, issue #138: older native binaries ignore --viewport, yielding a
# successful full-page PNG instead of the requested annotated phone viewport.
def test_viewport_annotation_requires_a_capable_pinned_binary(
    client, tmp_path, monkeypatch
):
    spel, calls = client
    lease = spel.reserve()

    def old_execute(binary, arguments, **kwargs):
        calls.append((binary, arguments, kwargs))
        if arguments == ["version"]:
            return 0, "spel 0.9.37\n", ""
        return 0, json.dumps({"result": {"ok": True}}), ""

    monkeypatch.setattr(vis_spel, "_execute", old_execute)
    with pytest.raises(SpelError, match="Spel 0.9.38 or newer"):
        spel.screenshot(lease.id, str(tmp_path / "old.png"), full_page=False)
    assert not any("screenshot" in arguments for _, arguments, _ in calls)


def test_cancel_requires_one_id(client):
    spel, calls = client
    lease = spel.reserve()
    with pytest.raises(ValueError):
        spel.cancel(lease.id, "all")
    spel.cancel(lease.id, "command-123")
    assert calls[-1][1][-2:] == ["cancel", "command-123"]


def test_output_errors_are_not_silently_accepted(client, monkeypatch):
    spel, _ = client
    monkeypatch.setattr(
        vis_spel, "_execute", lambda *a, **k: (0, "bad output", "diagnostic")
    )
    with pytest.raises(SpelError, match="non-JSON"):
        spel.open(spel.reserve().id, "about:blank")


# Regression, issue #200: the extension dropped the CLI error code and hint.
def test_command_error_preserves_native_code_and_hint(client, monkeypatch):
    spel, _ = client
    data = {
        "error": "Ref is stale.",
        "error_code": "invalid_ref",
        "hint": "Take a snapshot.",
    }
    monkeypatch.setattr(vis_spel, "_execute", lambda *a, **k: (1, json.dumps(data), ""))
    with pytest.raises(SpelError) as error:
        spel.command(spel.reserve().id, ["click", "@ref"])
    assert error.value.code == "invalid_ref"
    assert error.value.hint == "Take a snapshot."
    assert (
        str(error.value)
        == "click failed (exit 1) [invalid_ref]: Ref is stale. Take a snapshot."
    )


# Regression, issue #200: failures without JSON did not show the stderr tail.
@pytest.mark.parametrize("output", ["", "unexpected output"])
def test_command_error_without_json_reports_exit_and_stderr_tail(
    client, monkeypatch, output
):
    spel, _ = client
    stderr = "first warning\n" + "x" * 2100 + "\nlast warning\n"
    monkeypatch.setattr(vis_spel, "_execute", lambda *a, **k: (17, output, stderr))
    with pytest.raises(SpelError) as error:
        spel.command(spel.reserve().id, ["click", "@ref"])
    message = str(error.value)
    assert "exit 17" in message
    assert "last warning" in message
    assert "first warning" not in message
    assert error.value.code == "spel-error" and error.value.hint is None


def test_install_runs_verified_binary_before_recording(client, monkeypatch):
    spel, calls = client
    binary = spel._home / "downloaded"
    binary.touch()
    monkeypatch.setattr(vis_spel, "download", lambda *a: binary)

    def run(binary, args, **kwargs):
        calls.append(args)
        return 0, f"spel {DEFAULT_VERSION}" if args == ["version"] else "Installed", ""

    monkeypatch.setattr(vis_spel, "_execute", run)
    installed = spel.install()
    assert installed.browsers_installed
    assert installed.version == DEFAULT_VERSION == "0.9.59"
    assert calls == [["version"], ["install"]]
    assert spel.installed() == installed


@pytest.fixture
def versions(client, monkeypatch):
    spel, calls = client
    binaries = {}
    for version in ("0.9.33", "0.9.34", "0.9.55", "0.9.56", "0.9.58", "0.9.59"):
        binary = spel._home / version / "spel"
        binary.parent.mkdir()
        binary.touch()
        binaries[version] = binary
    monkeypatch.setattr(vis_spel, "download", lambda home, version: binaries[version])

    def execute(binary, arguments, **kwargs):
        calls.append((binary, arguments, kwargs))
        version = next(key for key, value in binaries.items() if str(value) == binary)
        return (
            0,
            f"spel {version}" if arguments == ["version"] else '{"result": "ok"}',
            "",
        )

    monkeypatch.setattr(vis_spel, "_execute", execute)
    return spel, calls, binaries


def test_install_switches_versions_without_changing_existing_reservations(versions):
    spel, calls, binaries = versions
    original = spel.install("0.9.33", browsers=False)
    old_lease = spel.reserve()
    upgraded = spel.install("0.9.34", browsers=False)
    new_lease = spel.reserve()
    assert Spel(spel._home).installed() == upgraded
    assert spel.install("0.9.33", browsers=False) == original
    rollback_lease = spel.reserve()
    for lease, version in (
        (old_lease, "0.9.33"),
        (new_lease, "0.9.34"),
        (rollback_lease, "0.9.33"),
    ):
        spel.open(lease.id, "about:blank")
        assert calls[-1][0] == str(binaries[version])
        spel.release(lease.id)
    assert not any(args == ["install"] for _, args, _ in calls)


# Regression, issue #199: a long tool timeout did not raise the daemon's budget.
def test_command_budget_uses_the_version_pinned_to_the_reservation(versions):
    spel, calls, _ = versions
    spel.install("0.9.55", browsers=False)
    old = spel.reserve()
    spel.install("0.9.56", browsers=False)
    new = spel.reserve()
    spel.install("0.9.55", browsers=False)
    reloaded = Spel(spel._home)
    calls.clear()
    for lease, timeout, budget in [
        (old, 60, None),
        (new, 25, None),
        (new, 40, "40000"),
        (new, 60.5, "60500"),
    ]:
        reloaded.command(lease.id, ["click", "@ref"], timeout=timeout)
        _, argv, kwargs = calls[-1]
        # The process outlives the CLI, which outlives the daemon budget.
        assert kwargs["timeout"] == (timeout if budget is None else timeout + 10)
        if budget is None:
            assert "--command-budget" not in argv
        else:
            i = argv.index("--command-budget")
            assert argv[i : i + 2] == ["--command-budget", budget]
    assert len(calls) == 4


# Regression, issue #207: open waited 10 s for a page and had no timeout.
def test_open_load_timeout_uses_the_version_pinned_to_the_reservation(versions):
    spel, calls, _ = versions
    spel.install("0.9.56", browsers=False)
    old = spel.reserve()
    spel.install("0.9.58", browsers=False)
    new = spel.reserve()
    calls.clear()
    spel.open(old.id, "http://127.0.0.1:6006/")
    assert calls[-1][1][-2:] == ["open", "http://127.0.0.1:6006/"]
    spel.open(new.id, "http://127.0.0.1:6006/", timeout=90)
    assert calls[-1][1][-4:] == [
        "open",
        "http://127.0.0.1:6006/",
        "--load-timeout",
        "90000",
    ]
    assert calls[-1][2]["timeout"] == 105
    with pytest.raises(ValueError):
        spel.open(new.id, "http://127.0.0.1:6006/", timeout=900)


@pytest.mark.parametrize("failure", ["download", "version", "browsers"])
def test_failed_switch_retains_installation_and_reservations(
    versions, monkeypatch, failure
):
    spel, calls, binaries = versions
    previous = spel.install("0.9.33", browsers=False)
    lease = spel.reserve()
    if failure == "download":

        def fail(*args):
            raise RuntimeError("Download failed")

        monkeypatch.setattr(vis_spel, "download", fail)
    else:
        monkeypatch.setattr(
            vis_spel,
            "_execute",
            lambda binary, args, **kwargs: (
                (0, "spel 0.9.34", "")
                if args == ["version"] and failure == "browsers"
                else (1, "", "failed")
            ),
        )
    with pytest.raises(RuntimeError):
        spel.install("0.9.34")
    assert Spel(spel._home).installed() == previous
    assert spel._reservation(lease.id)["executable"] == str(binaries["0.9.33"])


def test_a_spel_daemon_stops_after_15_idle_minutes(monkeypatch):
    monkeypatch.setenv("SPEL_SESSION_IDLE_TIMEOUT", "0")
    code, output, _ = vis_spel._execute(
        sys.executable,
        ["-c", "import os; print(os.environ['SPEL_SESSION_IDLE_TIMEOUT'])"],
    )
    assert (code, output.strip()) == (0, "900000")


def test_missing_pinned_chromium(tmp_path, monkeypatch):
    expected = tmp_path / "chromium_headless_shell-1248"
    newer = tmp_path / "chromium_headless_shell-1255"

    def install_shell(root):
        shell = root / "chrome-headless-shell-mac-arm64" / "chrome-headless-shell"
        shell.parent.mkdir(parents=True)
        shell.touch(mode=0o755)

    install_shell(newer)

    def dry_run(binary, args):
        assert args == ["install", "--dry-run", "--only-shell", "chromium"]
        return 0, f"  Install location:   {expected}\n", ""

    monkeypatch.setattr(vis_spel, "_execute", dry_run)
    assert not vis_spel._chromium_installed("spel")
    install_shell(expected)
    assert vis_spel._chromium_installed("spel")


def test_missing_browser_leaves_reservation_releasable(client, monkeypatch):
    spel, calls = client
    monkeypatch.setattr(vis_spel, "_chromium_installed", lambda binary: False)
    assert not spel.installed().browsers_installed
    lease = spel.reserve()
    with pytest.raises(SpelError) as error:
        spel.open(lease.id, "about:blank")
    assert error.value.code == "browser-not-installed"
    assert not spel.reservations()[0].started
    assert not spel.health().data["browsers_installed"]
    spel.release(lease.id)
    assert not spel.reservations()

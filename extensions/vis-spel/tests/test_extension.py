import importlib.util
from collections.abc import Callable
from pathlib import Path

import blockether.vis.extension as vis
import pytest

from vis_spel import BrowserProfile, BrowserResult, Installation, Reservation, Spel
from vis_spel.install import Release, ReleasePage


def _activity(method: object) -> vis.Activity:
    """Read the Activity that vis.extension.method set on one tool function."""
    activity = getattr(method, "__vis_symbol_activity__", None)
    assert isinstance(activity, vis.Activity)
    return activity


def _renderer(method: object) -> Callable[..., vis.ActivityPresentation]:
    """Render the Activity of one tool function; each call must give a presentation."""
    render = _activity(method).render
    assert render is not None

    def present(**kwargs: object) -> vis.ActivityPresentation:
        presentation = render(**kwargs)
        assert isinstance(presentation, vis.ActivityPresentation)
        return presentation

    return present


@pytest.fixture
def extension(monkeypatch):
    # Registration regression: the entrypoint called removed vis.register.
    monkeypatch.setattr(vis, "_registration", {"spec": None})
    registered = []
    register_extension = vis.extension.register

    def register(declaration):
        register_extension(declaration)
        registered.append(declaration)

    monkeypatch.setattr(vis.extension, "register", register)
    spec = importlib.util.spec_from_file_location(
        "spel_entry", Path(__file__).parents[1] / "extension.py"
    )
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    assert len(registered) == 1
    registration = vis._registration["spec"]
    assert registration is not None
    assert registration["name"] == "vis-spel"
    return registered[0], module


def test_registration_and_all_activity_states(extension):
    declaration, _ = extension
    assert declaration.name == "vis-spel"
    assert declaration.alias == "spel"
    contract = declaration.symbols[0].contract
    assert contract["name"] == "spel"
    assert len(contract["members"]) == 23
    for member in contract["members"]:
        method = getattr(Spel, member["name"].split(".")[-1])
        activity = method.__vis_symbol_activity__
        assert isinstance(activity, vis.Activity)
        assert activity.label and activity.render is not None
        assert activity.label[0].isupper()
        assert not activity.label.isupper()
        for phase in ["start", "failure"]:
            result = activity.render(
                phase=phase, error=RuntimeError("specific failure")
            )
            assert isinstance(result, vis.ActivityPresentation)
            if phase == "failure":
                assert "specific failure" in str(result.content)
        assert isinstance(
            activity.render(
                phase="success", result=BrowserResult("agent-test", "open", {})
            ),
            vis.ActivityPresentation,
        )
    assert _activity(Spel.installed).show_start is False
    assert _activity(Spel.help).show_start is False
    assert _activity(Spel.prepare_profile).show_start is False
    assert _activity(Spel.reserve).show_start is False
    assert _activity(Spel.health).show_start is False
    assert _activity(Spel.install).show_start is True
    assert _activity(Spel.releases).show_start is True
    assert getattr(Spel.evaluate, "__vis_symbol_tag__", None) == "mutation"


# Regression, issue #137: command syntax was absent from the help Activity.
def test_help_activity_shows_command_syntax(extension):
    render = _renderer(Spel.help)
    spel = Spel()
    document = spel.help("spel.command")
    presentation = render(
        phase="success", args=(spel, "spel.command"), kwargs={}, result=document
    )
    assert presentation.summary == "spel.command"
    assert "set viewport <width> <height>" in str(presentation.content)


def test_activity_preserves_failure_empty_and_bounded_data(extension):
    render = _renderer(Spel.snapshot)
    assert "No managed" in render(phase="success", result=None).summary
    assert (
        "0.9.33"
        in render(
            phase="success", result=Installation("0.9.33", "/binary", True)
        ).summary
    )
    assert (
        "Reserved example"
        in render(
            phase="success", result=Reservation("a", "agent-test", "example")
        ).summary
    )
    profile = render(
        phase="success", result=BrowserProfile("work", "/private/profiles/work")
    )
    assert profile.summary == "Profile work ready"
    assert "/private/profiles/work" in str(profile.content)
    health = render(
        phase="success",
        result=BrowserResult("agent-test", "health", {"status": "stopped"}),
    )
    assert "stopped" in health.summary
    readiness = render(
        phase="success",
        result=BrowserResult("", "health", {"status": "not_installed"}),
    )
    assert readiness.summary == "Spel: not_installed"
    output = render(
        phase="success",
        result=BrowserResult(
            "agent-test", "snapshot", {"snapshot": "ą" * 40000}, "warning"
        ),
    )
    assert "excerpt" in str(output.content)
    assert "warning" in str(output.content)
    assert len(str(output.to_wire()).encode()) < 32768
    failure = render(phase="failure", error=RuntimeError("ą" * 40000))
    assert len(str(failure.to_wire()).encode()) < 32768
    assert "excerpt" in str(failure.content)


def test_release_activity_shows_versions_count_and_pagination(extension):
    render = _renderer(Spel.releases)
    result = ReleasePage(
        (
            Release(
                "0.9.34",
                "https://github.com/Blockether/spel/releases/tag/v0.9.34",
                None,
            ),
        ),
        1,
        2,
    )
    presentation = render(phase="success", result=result)
    assert presentation.summary == "1 release; next page 2"
    assert "0.9.34" in str(presentation.content)
    assert result.releases[0].url in str(presentation.content)
    empty = render(phase="success", result=ReleasePage((), 2, None))
    assert empty.summary == "0 releases"
    assert empty.content == ()
    assert (
        "next page 3" in render(phase="success", result=ReleasePage((), 2, 3)).summary
    )

import asyncio
import json
from collections.abc import Callable
from pathlib import Path
from runpy import run_path
from typing import Any, cast

import pytest
from blockether import vis
from blockether.vis import _extension_bindings

from vis_spel import (
    BrowserProfile,
    BrowserResult,
    Installation,
    Reservation,
    Spel,
    _declare,
)
from vis_spel.install import Release, ReleasePage


def _activity(extension: vis.Extension, method: object) -> vis.activity.Activity:
    """Read the renderer for one method declared on the extension."""
    activity = extension._methods[id(method)][3]
    assert isinstance(activity, vis.activity.Activity)
    return activity


def _renderer(
    extension: vis.Extension, method: object
) -> Callable[..., vis.activity.ActivityPresentation]:
    """Render the Activity of one tool function; each call must give a presentation."""
    render = _activity(extension, method).render
    assert render is not None

    def present(**kwargs: object) -> vis.activity.ActivityPresentation:
        presentation = render(**kwargs)
        assert isinstance(presentation, vis.activity.ActivityPresentation)
        return presentation

    return present


@pytest.fixture
def extension():
    return _declare(Spel())


def test_package_binds_every_tool_and_maps_the_snapshot_alias(monkeypatch):
    root = Path(__file__).parents[1]
    declaration = json.loads((root / "vis-extension.json").read_text())
    binding = _extension_bindings.PackageBindings(declaration)
    token = _extension_bindings.current.set(binding)
    try:
        entry = run_path(str(root / "extension.py"))
        assert entry["ext"].to_declaration() == declaration
        (namespace,) = binding.tool_specs()
        assert namespace["name"] == "spel"
        assert len(namespace["methods"]) == 23
    finally:
        _extension_bindings.current.reset(token)
    assert asyncio.run(binding.callbacks["tool:spel.spec"]("spel.snapshot")).name == "spel.snapshot"
    seen = []

    def snapshot(self, session, *, scope, **_):
        seen.append((session, scope))
        return BrowserResult(session, "snapshot", {})

    monkeypatch.setattr(Spel, "snapshot", snapshot)
    call = binding.callbacks["tool:spel.snapshot"]
    assert asyncio.run(call("reserved", selector="@e1")).action == "snapshot"
    assert seen == [("reserved", "@e1")]
    with pytest.raises(TypeError, match="alias"):
        asyncio.run(call("reserved", scope="@e1", selector="@e2"))


def test_registration_and_all_activity_states(extension):
    assert extension.name == "vis-spel"
    assert extension.alias == "spel"
    (namespace,) = cast(list[dict[str, Any]], extension._compile()._spec()["symbols"])
    assert namespace["name"] == "spel"
    assert len(namespace["methods"]) == 23
    for member in namespace["methods"]:
        method = getattr(Spel, member["name"])
        activity = _activity(extension, method)
        assert member["activity"]["label"] == activity.label
        assert member["activity"]["show_start"] == activity.show_start
        assert isinstance(activity, vis.activity.Activity)
        assert activity.label and activity.render is not None
        assert activity.label[0].isupper()
        assert not activity.label.isupper()
        for phase in ["start", "failure"]:
            result = activity.render(
                phase=phase, error=RuntimeError("specific failure")
            )
            assert isinstance(result, vis.activity.ActivityPresentation)
            if phase == "failure":
                assert "specific failure" in str(result.content)
        assert isinstance(
            activity.render(
                phase="success", result=BrowserResult("agent-test", "open", {})
            ),
            vis.activity.ActivityPresentation,
        )
    assert _activity(extension, Spel.installed).show_start is False
    assert _activity(extension, Spel.help).show_start is False
    assert _activity(extension, Spel.prepare_profile).show_start is False
    assert _activity(extension, Spel.reserve).show_start is False
    assert _activity(extension, Spel.health).show_start is False
    assert _activity(extension, Spel.install).show_start is True
    assert _activity(extension, Spel.releases).show_start is True
    assert (
        next(
            member["tag"]
            for member in namespace["methods"]
            if member["name"] == "evaluate"
        )
        == "mutation"
    )


# Regression, issue #137: command syntax was absent from the help Activity.
def test_help_activity_shows_command_syntax(extension):
    render = _renderer(extension, Spel.help)
    spel = Spel()
    document = spel.help("spel.command")
    presentation = render(
        phase="success", args=(spel, "spel.command"), kwargs={}, result=document
    )
    assert presentation.summary == "spel.command"
    assert "set viewport <width> <height>" in str(presentation.content)


def test_activity_preserves_failure_empty_and_bounded_data(extension):
    render = _renderer(extension, Spel.snapshot)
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
    render = _renderer(extension, Spel.releases)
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

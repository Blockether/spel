"""Vis #203: discovery uses the SDK, before installation and without browser IO."""

import subprocess
from dataclasses import FrozenInstanceError
from typing import Any, cast

import blockether.vis.extension as vis
import pytest

from vis_spel import Spel


def _tool(spel: Spel, name: str) -> vis.ToolSpec:
    """Return one tool contract; Spel.spec(name) can also return a namespace."""
    spec = spel.spec(name)
    assert isinstance(spec, vis.ToolSpec)
    return spec


def test_catalog_is_available_without_registration_or_configuration(
    tmp_path, monkeypatch
):
    def forbidden(*args, **kwargs):
        pytest.fail("Discovery attempted IO")

    home = tmp_path / "not-created"
    spel = Spel(home)
    monkeypatch.setattr(spel, "_db", forbidden)
    monkeypatch.setattr(subprocess, "Popen", forbidden)
    namespaces = spel.spec()
    assert isinstance(namespaces, tuple)
    (namespace,) = namespaces
    assert isinstance(namespace, vis.NamespaceSpec)
    assert namespace.name == "spel"
    assert len(namespace.members) == 23
    assert not hasattr(spel, "native_help")
    assert _tool(spel, "spel.prepare_profile").returns.name == "BrowserProfile"
    assert _tool(spel, "spel.prepare_profile").tag == "mutation"
    assert _tool(spel, "spel.reserve").tag == "mutation"
    assert _tool(spel, "spel.spec").tag == "observation"
    assert _tool(spel, "spel.releases").tag == "observation"
    # Regression, issue #137: viewport help required a separate native tool.
    command_help = spel.help("spel.command")
    assert '["set", "viewport", "361", "800"]' in command_help
    assert "native_help" not in command_help
    assert _tool(spel, "spel.releases").returns.name == "ReleasePage"
    assert "next_page" in spel.help("spel.releases")
    snapshot = _tool(spel, "spel.snapshot")
    assert snapshot.parameters[1].kind == "keyword_only"
    assert "session" in [parameter.name for parameter in snapshot.parameters]
    assert snapshot.returns.name == "BrowserResult"
    # Regression, vis#382 follow-up: help returned a HelpDocument, so slicing it failed.
    document = spel.help("spel.snapshot")
    assert isinstance(document, str)
    assert "spel.snapshot(" in document
    assert "frames" in document
    with pytest.raises(FrozenInstanceError):
        snapshot.name = "changed"  # pyright: ignore[reportAttributeAccessIssue]
    assert not home.exists()


def test_workflow_help_is_available_before_installing_or_reserving(
    tmp_path, monkeypatch
):
    def forbidden(*args, **kwargs):
        pytest.fail("Workflow help attempted IO")

    home = tmp_path / "not-created"
    spel = Spel(home)
    monkeypatch.setattr(spel, "_db", forbidden)
    monkeypatch.setattr(subprocess, "Popen", forbidden)
    assert "spel.help('workflow')" in spel.help()
    guide = spel.help("workflow")
    assert "spel.prepare_profile(name)" in guide
    assert "spel.snapshot(lease.id, frames=True)" in guide
    assert not home.exists()


def test_catalog_help_and_registry_share_public_names_and_tags():
    symbol = vis.Symbol(Spel(), name="spel")
    public = [
        item
        for item in cast(dict[str, Any], symbol._spec())["methods"]
        if not item["hidden"]
    ]
    vis.testing.assert_catalog(
        vis.Catalog([symbol]),
        names=[item["contract"]["name"] for item in public],
        mutations=[
            "spel.install",
            "spel.prepare_profile",
            "spel.reserve",
            "spel.hand_over",
            "spel.share",
            "spel.unshare",
            "spel.connect",
            "spel.open",
            "spel.command",
            "spel.batch",
            "spel.evaluate",
            "spel.sci",
            "spel.screenshot",
            "spel.cancel",
            "spel.release",
        ],
    )
    spel = symbol.fn
    assert isinstance(spel, Spel)
    for item in public:
        assert item["doc"] in spel.help(item["contract"]["name"])
        assert getattr(Spel, item["name"]).__vis_symbol_activity__ is not None
    for name in ("unknown", "snapshot", "spel._db"):
        with pytest.raises(ValueError):
            spel.spec(name)
        with pytest.raises(ValueError, match=r"spel.help.*spel.command"):
            spel.help(name)
    # Regression, issue #137: a guessed viewport tool gave no usable help route.
    with pytest.raises(ValueError, match=r"spel.help.*spel.command"):
        spel.help("spel.viewport")
    with pytest.raises(TypeError):
        spel.spec(42)  # pyright: ignore[reportArgumentType]
    with pytest.raises(TypeError):
        spel.help(42)  # pyright: ignore[reportArgumentType]


# Regression, user report 2026-11: spel.help() without a name raised TypeError,
# so agents that guessed the doc() form got no tool list and no help route.
def test_help_without_name_lists_each_tool_on_its_own_line():
    spel = Spel()
    listing = spel.help()
    namespaces = spel.spec()
    assert isinstance(namespaces, tuple)
    (namespace,) = namespaces
    assert isinstance(namespace, vis.NamespaceSpec)
    lines = listing.splitlines()
    for member in namespace.members:
        summary = member.description.splitlines()[0]
        assert any(member.name in line and summary in line for line in lines)
    assert "spel.help('spel.command')" in listing
    assert len(listing) < len(spel.help("spel")) / 4

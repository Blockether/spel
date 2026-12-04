"""Verify the shared contract and compare both runtimes against the same fixture."""

import json
import os
import shutil
import subprocess
from dataclasses import asdict, is_dataclass
from pathlib import Path

import pytest
from generate_contract import generate
from jsonschema import Draft202012Validator
from referencing import Registry, Resource
from referencing.jsonschema import DRAFT202012

import vis_spel
from vis_spel import Spel

ROOT = Path(__file__).resolve().parents[1]
CONTRACT = json.loads((ROOT / "vis-extension.json").read_text())


def package_result(result):
    """Give the result validator the package definitions."""
    return {**result, "$defs": CONTRACT["$defs"]}


def expand_package_refs(schema):
    """Compare only the result shape, not where a shared record is defined."""
    if isinstance(schema, list):
        return [expand_package_refs(value) for value in schema]
    if isinstance(schema, dict):
        reference = schema.get("$ref", "")
        name = reference.removeprefix("#/$defs/")
        if reference.startswith("#/$defs/") and name in CONTRACT["$defs"]:
            return expand_package_refs(CONTRACT["$defs"][name])
        return {key: expand_package_refs(value) for key, value in schema.items()}
    return schema


def test_contract_and_catalog_match_registration(tmp_path):
    paths = [
        "babashka/resources/vis_spel/catalog.json",
        "babashka/resources/vis_spel/workflow.md",
    ]
    for path in paths:
        (tmp_path / path).parent.mkdir(parents=True, exist_ok=True)
    expected = generate(tmp_path)
    assert CONTRACT["contract_version"] == 2
    assert CONTRACT["implementations"] == {
        "babashka": "babashka/extension.bb#vis-spel.extension",
        "python": "extension.py",
    }
    (group,) = CONTRACT["groups"]
    methods = group["methods"]
    tools = {tool["id"]: tool for tool in methods}
    expected_spec = next(
        tool["result"]
        for tool in expected["groups"][0]["methods"]
        if tool["id"] == "spec"
    )
    spec_defs = expected_spec.pop("$defs")
    assert {name: CONTRACT["$defs"][name] for name in spec_defs} == spec_defs
    assert tools["spec"]["result"] == expected_spec
    assert {
        **{k: CONTRACT[k] for k in expected},
        "groups": [
            {
                **group,
                "methods": [
                    tool
                    if tool["id"] == "spec"
                    else {**tool, "result": expand_package_refs(tool["result"])}
                    for tool in methods
                ],
            }
        ],
    } == expected
    for path in paths:
        assert (tmp_path / path).read_bytes() == (ROOT / path).read_bytes()
    for tool in methods:
        Draft202012Validator.check_schema(package_result(tool["result"]))


def test_contract_against_vis_schema():
    folder = os.environ.get("VIS_CONTRACT_SCHEMA_DIR")
    if not folder:
        pytest.skip("Set VIS_CONTRACT_SCHEMA_DIR to the Vis schema directory")
    folder = Path(folder)
    documents = [json.loads(path.read_text()) for path in folder.glob("*.json")]
    registry = Registry().with_resources(
        (value["$id"], Resource.from_contents(value, default_specification=DRAFT202012))
        for value in documents
        if "$id" in value
    )
    Draft202012Validator(
        json.loads((folder / "extension.json").read_text()), registry=registry
    ).validate(CONTRACT)


def test_same_json_results_in_python_and_babashka(tmp_path, monkeypatch):
    bb = shutil.which("bb")
    if not bb or not shutil.which("sqlite3"):
        pytest.skip("Babashka and sqlite3 are required for runtime parity")
    path = ROOT / "tests/fixtures/runtime-parity.json"
    fixture = json.loads(path.read_text())
    native = fixture["native_response"]
    warnings = fixture["warnings"]
    owner = fixture["caller"]
    version = fixture["version"]
    label = fixture["label"]
    profile = fixture["profile"]
    target = fixture["target"]
    spel = Spel(tmp_path)
    results = []
    schemas = {tool["id"]: tool["result"] for tool in CONTRACT["groups"][0]["methods"]}

    def cli(_, args, **opts):
        if args == ["version"]:
            return 0, f"spel {version}\n", ""
        if "batch" in args:
            data = {
                "results": [
                    {"cmd": cmd, "success": True, "data": native, "error": None}
                    for cmd in json.loads(opts["stdin"])
                ]
            }
        else:
            data = native
        return 0, json.dumps(data), warnings

    def add(tool, raw, *, normalize=lambda row: row):
        def to_record(value):
            if is_dataclass(value) and not isinstance(value, type):
                return asdict(value)
            return value

        raw = tuple(map(to_record, raw)) if isinstance(raw, tuple) else to_record(raw)
        value = json.loads(json.dumps(raw))
        Draft202012Validator(package_result(schemas[tool])).validate(value)
        results.append(normalize(value))

    def run(method, *args, **kwargs):
        add(
            method,
            getattr(spel, method)(*args, **kwargs),
            normalize=lambda row: {**row, "session": "SESSION"},
        )

    def reservations(**kwargs):
        def normalize(rows):
            for row in rows:
                if row["id"]:
                    row["id"] = "ID"
                if row["created"]:
                    row["created"] = 1
            return rows

        add("reservations", spel.reservations(**kwargs), normalize=normalize)

    monkeypatch.setattr(vis_spel, "_execute", cli)
    monkeypatch.setattr(vis_spel, "_caller", lambda: owner)
    add("installed", spel.installed())
    add("health", spel.health())
    binary = tmp_path / "fixture-spel"
    binary.write_text("test executable")
    with spel._db() as db:
        db.execute("INSERT INTO installation VALUES (1,?,?,1)", (version, str(binary)))
    add("installed", spel.installed())
    add("prepare_profile", spel.prepare_profile(profile))
    lease = spel.reserve(label, profile=profile)
    cdp = spel.reserve("other")
    add("health", spel.health())
    reservations(label=label)
    spel.share(lease.id, target)
    owner = target
    reservations(profile=profile)
    spel.unshare(lease.id, target)
    reservations(label=label)
    spel.hand_over(lease.id, target)
    reservations(label=label)
    run("connect", cdp.id, fixture["endpoint"])
    run("open", lease.id, fixture["url"])
    run("snapshot", lease.id, selector="#main", depth=2)
    run("command", lease.id, ["get", "title"])
    run("evaluate", lease.id, fixture["script"])
    run("sci", lease.id, "(+ 20 22)")
    run("batch", lease.id, fixture["steps"])
    run("screenshot", lease.id, str(tmp_path / "screen.png"), full_page=False)
    run("health", lease.id)
    run("cancel", lease.id, "known-1")
    run("logs", lease.id)
    run("release", lease.id)
    run("release", cdp.id)
    reservations()
    add("spec", spel.spec("spel.snapshot"))
    add("help", spel.help("spel.snapshot"))

    # Let Babashka read and migrate the DB created by Python. The fixture resets
    # only the installation row so both implementations see it first as absent.
    with spel._db() as db:
        db.execute("DELETE FROM installation")
    proc = subprocess.run(
        [
            bb,
            "-cp",
            os.pathsep.join(["src", "resources", "test", "test-resources"]),
            "-m",
            "vis-spel.parity",
            str(tmp_path),
            str(path),
        ],
        cwd=ROOT / "babashka",
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert proc.returncode == 0, proc.stderr
    assert json.loads(proc.stdout) == results
    installed = spel.installed()
    assert installed is not None and installed.version == version
    assert spel.reservations() == ()

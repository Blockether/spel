"""Export the contract and the offline SDK metadata from the Python declaration.

Run with PYTHONPATH=src uv run --locked python tests/generate_contract.py.
"""

import json
import re
import runpy
import tomllib
from dataclasses import asdict
from inspect import signature
from pathlib import Path

from vis_spel import _WORKFLOW_HELP, Spel

ROOT = Path(__file__).resolve().parents[1]
SCALARS = {"bool": "boolean", "float": "number", "int": "integer", "str": "string"}


def record(properties):
    return {
        "type": "object",
        "properties": properties,
        "required": list(properties),
        "additionalProperties": False,
    }


def schema(spec):
    if spec.kind == "null":
        return {"type": "null"}
    if spec.kind == "scalar":
        return {"type": SCALARS[spec.name]}
    if spec.kind == "literal":
        return {"enum": list(spec.values)}
    if spec.kind == "union":
        return {"anyOf": [schema(item) for item in spec.arguments]}
    if spec.kind == "record":
        return record({field.name: schema(field.type) for field in spec.fields})
    if spec.kind == "generic" and spec.name == "tuple":
        return {"type": "array", "items": schema(spec.arguments[0])}
    if spec.kind == "any":
        # BrowserResult.data is the native command's unmodified JSON payload.
        return {}
    raise ValueError(f"Unsupported result: {spec}")


def param_type(spec):
    if spec.kind == "union":
        return [param_type(item) for item in spec.arguments]
    if spec.kind == "literal":
        assert all(isinstance(item, str) for item in spec.values)
        return "string"
    return {"list": "array", "dict": "object", "None": "null", **SCALARS}[spec.name]


def spec_schema():
    local = lambda name: {"$ref": f"#/$defs/{name}"}  # noqa: E731
    string = {"type": "string"}
    boolean = {"type": "boolean"}
    array = lambda items: {"type": "array", "items": items}  # noqa: E731
    field = {
        "name": string,
        "type": local("type"),
        "required": boolean,
        "has_default": boolean,
        "default_is_none": boolean,
    }
    tool = record(
        {
            "version": {"const": 1},
            "name": string,
            "tag": {"enum": ["observation", "mutation", "verification", "external"]},
            "description": string,
            "signature": string,
            "parameters": array(local("parameter")),
            "returns": local("type"),
        }
    )
    return {
        "anyOf": [local("tool"), local("namespace"), array(local("namespace"))],
        "$defs": {
            "namespace": record({"name": string, "members": array(local("tool"))}),
            "tool": tool,
            "parameter": record(
                {
                    **field,
                    "kind": {
                        "enum": [
                            "positional_only",
                            "positional_or_keyword",
                            "var_positional",
                            "keyword_only",
                            "var_keyword",
                        ]
                    },
                    "default_source": {"type": ["string", "null"]},
                }
            ),
            "field": record(field),
            "type": record(
                {
                    "kind": {
                        "enum": [
                            "any",
                            "null",
                            "scalar",
                            "opaque",
                            "unresolved",
                            "union",
                            "literal",
                            "generic",
                            "record",
                            "reference",
                        ]
                    },
                    "name": string,
                    "description": string,
                    "arguments": array(local("type")),
                    "fields": array(local("field")),
                    "values": array({"type": ["string", "integer", "boolean", "null"]}),
                    "variadic": boolean,
                    "sequence_field": {"type": ["string", "null"]},
                }
            ),
        },
    }


def babashka_workflow():
    examples = {
        '`apropos(r"^spel\\.")`': "`(spel/help {})`",
        "`doc(name)`": "`(spel/help {:name name})`",
        "`spel.help()`": "`(spel/help {})`",
        "`spel.installed()`": "`(spel/installed)`",
        "`spel.reserve(...)`": "`(spel/reserve {})`",
        "`spel.reservations()`": "`(spel/reservations {})`",
        "`spel.prepare_profile(name)`": "`(spel/prepare-profile name)`",
        "`spel.reserve(label, headed=True, profile=name)`": "`(spel/reserve {:label label :headed true :profile name})`",
        "`spel.share(id, your_session_id)`": "`(spel/share id your-session-id)`",
        "`spel.hand_over(id, your_session_id)`": "`(spel/hand-over id your-session-id)`",
        "`undetected=True`": "`:undetected true`",
        '`headed=True, channel="chrome"`': '`:headed true` and `:channel "chrome"`',
        '`spel.help("spel.command")`': '`(spel/help {:name "spel.command"})`',
        "`spel.snapshot(lease.id, frames=True)`": "`(spel/snapshot (:id lease) {:frames true})`",
        '`spel.screenshot(lease.id, "/tmp/phone.png", full_page=False)`': '`(spel/screenshot (:id lease) "/tmp/phone.png" {:full-page false})`',
        "`full_page`": "`:full-page`",
        '`spel.help("spel.screenshot")`': '`(spel/help {:name "spel.screenshot"})`',
        '`browser="lightpanda"`': '`:browser "lightpanda"`',
        "`spel.screenshot(lease.id, path, annotated=False)`": "`(spel/screenshot (:id lease) path {:annotated false})`",
        "`vis.tools.spel.*`": "the `spel` tools",
        "with Vis `attach`": "in Vis",
    }
    guide = _WORKFLOW_HELP.replace(
        'Find tools with `apropos(r"^spel\\.")`. Use `doc(name)` for a tool contract and\n`spel.help()` for the tool list.',
        "Use `(spel/help {})` for the tool list and\n`(spel/help {:name name})` for a tool contract.",
    )
    for python, babashka in examples.items():
        guide = guide.replace(python, babashka)
    return re.sub(
        r"`spel\.([a-z_]+)`",
        lambda match: "`spel/" + match[1].replace("_", "-") + "`",
        guide,
    )


def generate(root):
    declaration = runpy.run_path(str(ROOT / "extension.py"))
    project = tomllib.loads((ROOT / "pyproject.toml").read_text())
    spel = Spel()
    prompt = declaration["PROMPT"]
    contract = {
        "contract_version": 1,
        "name": project["project"]["name"],
        "version": project["project"]["version"],
        "description": declaration["ext"].description,
        "category": project["tool"]["vis"]["category"],
        "alias": "spel",
        "prompts": {
            "python": prompt,
            "babashka": prompt.replace(
                'spel.help("workflow")', '(spel/help {:name "workflow"})'
            ).replace("one spel.reserve;", "one (spel/reserve {});"),
        },
        "tools": [],
        "implementations": {
            "python": {"entry": "extension.py"},
            "babashka": {"entry": "babashka/bb.edn", "ns": "vis-spel.core"},
        },
    }
    # Store only supplementary SDK metadata, not copies of contract descriptions.
    types = []
    type_ids = {}

    def intern(value):
        if value not in type_ids:
            data = asdict(value)
            data["arguments"] = [intern(item) for item in value.arguments]
            for field, info in zip(value.fields, data["fields"], strict=True):
                info["type"] = intern(field.type)
            type_ids[value] = len(types)
            types.append(data)
        return type_ids[value]

    catalog = {"tools": {}, "types": types}
    for tool in spel.spec("spel").members:
        tool_id = tool.name.removeprefix("spel.")
        params = signature(getattr(spel, tool_id)).parameters
        parameters = []
        for param in tool.parameters:
            item = {
                "name": param.name,
                "type": param_type(param.type),
                "required": param.required,
            }
            if param.has_default:
                item["default"] = params[param.name].default
            # Both spellings can be supplied to Python; it checks that both agree.
            if tool_id == "snapshot" and param.name == "scope":
                item["aliases"] = ["selector"]
            elif tool_id == "snapshot" and param.name == "selector":
                continue
            parameters.append(item)
        contract["tools"].append(
            {
                "id": tool_id,
                "doc": tool.description,
                "tag": tool.tag,
                "parameters": parameters,
                "result": spec_schema() if tool_id == "spec" else schema(tool.returns),
            }
        )
        entry = asdict(tool)
        del entry["description"], entry["tag"], entry["name"]
        entry["returns"] = intern(tool.returns)
        for param, info in zip(tool.parameters, entry["parameters"], strict=True):
            info["type"] = intern(param.type)
        prefix = f"{tool.name}{tool.signature}\n\n{tool.description}"
        entry["help_suffix"] = spel.help(tool.name).removeprefix(prefix)
        assert not entry["help_suffix"].startswith(tool.name)
        catalog["tools"][tool_id] = entry
    paths = {
        "vis-extension.json": json.dumps(contract, indent=2, ensure_ascii=False) + "\n",
        "babashka/resources/vis_spel/catalog.json": json.dumps(
            catalog, separators=(",", ":"), ensure_ascii=False
        )
        + "\n",
        "babashka/resources/vis_spel/workflow.md": babashka_workflow(),
    }
    for path, text in paths.items():
        (root / path).write_text(text, encoding="utf-8")


if __name__ == "__main__":
    generate(ROOT)

use crate::{Fault, Result, declaration_rows};
use serde_json::{Value, json};
use std::{collections::BTreeMap, sync::LazyLock};

struct Entry {
    spec: Value,
    help: String,
}

static CATALOG: LazyLock<BTreeMap<String, Entry>> = LazyLock::new(|| {
    let raw: Value = serde_json::from_str(include_str!("catalog.json")).expect("generated catalog");
    declaration_rows()
        .iter()
        .map(|row| {
            let id = row["id"].as_str().expect("tool id");
            let name = format!("spel.{id}");
            let mut entry = raw["tools"][id].clone();
            let suffix = entry
                .as_object_mut()
                .expect("catalog entry")
                .remove("help_suffix")
                .unwrap_or_default();
            let doc = row["doc"].as_str().expect("tool docs");
            let help = format!(
                "{name}{}\n\n{doc}{}",
                entry["signature"].as_str().expect("signature"),
                suffix.as_str().unwrap_or_default()
            );
            entry["returns"] = type_spec(&raw["types"], &entry["returns"]);
            for param in entry["parameters"].as_array_mut().expect("params") {
                param["type"] = type_spec(&raw["types"], &param["type"]);
            }
            entry["name"] = json!(name);
            entry["description"] = json!(doc);
            entry["tag"] = row["tag"].clone();
            (name, Entry { spec: entry, help })
        })
        .collect()
});

fn type_spec(types: &Value, id: &Value) -> Value {
    let mut result = types[id.as_u64().expect("catalog type index") as usize].clone();
    for argument in result["arguments"].as_array_mut().expect("type arguments") {
        *argument = type_spec(types, argument);
    }
    for field in result["fields"].as_array_mut().expect("type fields") {
        field["type"] = type_spec(types, &field["type"]);
    }
    result
}

fn namespace() -> Value {
    json!({"name":"spel","members":CATALOG.values().map(|entry|&entry.spec).collect::<Vec<_>>()})
}

pub fn spec(name: Option<&str>) -> Result<Value> {
    match name {
        None => Ok(json!([namespace()])),
        Some("spel") => Ok(namespace()),
        Some(name) => CATALOG
            .get(name)
            .map(|entry| entry.spec.clone())
            .ok_or_else(|| Fault::argument(format!("Unknown catalog name: '{name}'"))),
    }
}

pub fn help(name: Option<&str>) -> Result<Value> {
    let text = match name {
        None => {
            let mut list = String::from("Spel browser tools. Read one with spel.help('spel.<tool>');\nspel.help('spel.command') gives action syntax, including set viewport.\nspel.help('workflow') gives the browser guide.\n");
            for (name,entry) in CATALOG.iter() {
                let summary = entry.spec["description"].as_str().and_then(|doc|doc.lines().next()).unwrap_or_default();
                list.push_str(&format!("\n{name} — {summary}"));
            }
            list
        }
        Some("workflow") => include_str!("workflow.md").into(),
        Some("spel") => format!("spel\n\n{}",CATALOG.values().map(|entry|entry.help.as_str()).collect::<Vec<_>>().join("\n\n")),
        Some(name) => CATALOG.get(name).ok_or_else(|| Fault::argument(format!("Unknown catalog name: '{name}'. Use spel.help() to list tools or spel.help('spel.command') for browser action syntax, including set viewport.")))?.help.clone(),
    };
    Ok(Value::String(text))
}

#[derive(serde::Deserialize, vis_extension_macros::ExtensionArgs)]
struct Name {
    name: Option<String>,
}

#[vis_extension_macros::tool(namespace = "spel", id = "help", label = "Read browser reference")]
pub async fn help_tool(_: &vis_extension::CallContext, args: Name) -> vis_extension::Result<Value> {
    Ok(help(args.name.as_deref())?)
}

#[vis_extension_macros::tool(
    namespace = "spel",
    id = "spec",
    label = "Inspect browser tool contracts"
)]
pub async fn spec_tool(_: &vis_extension::CallContext, args: Name) -> vis_extension::Result<Value> {
    Ok(spec(args.name.as_deref())?)
}

use serde_json::{Value, json};
use vis_extension::{CallContext, Error, services::Activity};

fn prefix(text: &str, bytes: usize) -> &str {
    &text[..text.floor_char_boundary(bytes.min(text.len()))]
}

fn excerpt(text: &str, limit: usize, note: &str) -> String {
    if text.len() <= limit {
        text.into()
    } else {
        format!("{}\n{note}", prefix(text, limit))
    }
}

fn text(value: impl AsRef<str>) -> Value {
    json!({"type":"text","text":value.as_ref()})
}

pub async fn start(cx: &CallContext, row: &Value) {
    if row["activity"]["show_start"] == true {
        publish(cx, row, "Waiting for Spel", &[]).await;
    }
}

pub async fn finish(
    cx: &CallContext,
    row: &Value,
    help_name: Option<&str>,
    result: &vis_extension::Result<Value>,
) {
    let method = row["id"].as_str().unwrap_or_default();
    let (summary, content) = match result {
        Ok(result) => success(method, help_name, result),
        Err(Error::Handler(error) | Error::Remote(error)) => (
            "Spel operation failed".into(),
            vec![text(excerpt(
                &error.message,
                16000,
                "Error excerpt; full error returned to the caller.",
            ))],
        ),
        Err(error) => (
            "Spel operation failed".into(),
            vec![text(error.to_string())],
        ),
    };
    publish(cx, row, &summary, &content).await;
}

async fn publish(cx: &CallContext, row: &Value, summary: &str, content: &[Value]) {
    let headline = row["activity"]["label"].as_str().unwrap_or_default();
    // Visibility is optional; a service failure must not replay a browser action.
    let _ = cx
        .activity_publish(Activity {
            headline,
            summary: prefix(summary, 16000),
            content,
            ..Activity::default()
        })
        .await;
}

fn member_names(spec: &Value, names: &mut Vec<String>) {
    if let Some(rows) = spec.as_array().or_else(|| spec["members"].as_array()) {
        for row in rows {
            member_names(row, names);
        }
    } else if let Some(name) = spec["name"].as_str() {
        names.push(name.into());
    }
}

fn list(noun: &str, rows: &[Value], lines: impl Fn(&Value) -> String) -> (String, Vec<Value>) {
    let count = rows.len();
    let plural = if count == 1 { "" } else { "s" };
    (
        format!("{count} {noun}{plural}"),
        if rows.is_empty() {
            vec![]
        } else {
            vec![text(rows.iter().map(lines).collect::<Vec<_>>().join("\n"))]
        },
    )
}

fn success(method: &str, name: Option<&str>, result: &Value) -> (String, Vec<Value>) {
    let field = |key| result[key].as_str().unwrap_or_default();
    match method {
        "help" => {
            let document = excerpt(
                result.as_str().unwrap_or_default(),
                16000,
                "Reference excerpt; the complete document is returned to the caller.",
            );
            (
                name.unwrap_or("spel").into(),
                vec![json!({"type":"markdown","markdown":document})],
            )
        }
        "spec" => {
            let mut names = Vec::new();
            member_names(result, &mut names);
            (
                format!("{} tools", names.len()),
                vec![text(names.join("\n"))],
            )
        }
        "releases" => {
            let rows = result["releases"].as_array().map_or(&[][..], Vec::as_slice);
            let (mut summary, content) = list("release", rows, |row| {
                format!(
                    "{}  {}",
                    row["version"].as_str().unwrap_or_default(),
                    row["url"].as_str().unwrap_or_default()
                )
            });
            if let Some(page) = result["next_page"].as_u64() {
                summary.push_str(&format!("; next page {page}"));
            }
            (summary, content)
        }
        "reservations" => list(
            "reservation",
            result.as_array().map_or(&[][..], Vec::as_slice),
            |row| {
                let owner = if row["is_owned"] == true {
                    "this session"
                } else {
                    row["owner"].as_str().unwrap_or("no owner")
                };
                let shared = row["shared"].as_array().map_or(0, Vec::len);
                let shared = if shared == 0 {
                    String::new()
                } else {
                    format!("  shared with {shared}")
                };
                format!(
                    "{}  profile {}  {}  {owner}{shared}",
                    row["label"].as_str().unwrap_or_default(),
                    row["profile"].as_str().unwrap_or("-"),
                    row["status"].as_str().unwrap_or("unknown")
                )
            },
        ),
        "install" | "installed" => {
            let summary = if result.is_null() {
                "No managed Spel installation".into()
            } else {
                format!(
                    "Spel {}; browsers {}",
                    field("version"),
                    if result["browsers_installed"] == true {
                        "installed"
                    } else {
                        "not installed"
                    }
                )
            };
            (summary, vec![])
        }
        "prepare_profile" => (
            format!("Profile {} ready", field("name")),
            vec![text(field("path"))],
        ),
        "reserve" | "hand_over" | "share" | "unshare" => (
            format!(
                "{} {}",
                if method == "hand_over" {
                    "Handed over"
                } else {
                    "Reserved"
                },
                field("label")
            ),
            vec![text(field("name"))],
        ),
        _ => browser(result),
    }
}

fn browser(result: &Value) -> (String, Vec<Value>) {
    let session = result["session"].as_str().unwrap_or_default();
    let data = &result["data"];
    let summary = match result["action"].as_str() {
        Some("health") if data.is_object() => format!(
            "{}: {}",
            if session.is_empty() { "Spel" } else { session },
            data["status"].as_str().unwrap_or("unknown")
        ),
        Some("close") => format!("Released {session}"),
        _ if data.is_null()
            || data.as_object().is_some_and(|obj| obj.is_empty())
            || data.as_array().is_some_and(Vec::is_empty) =>
        {
            format!("{session}: no result data")
        }
        _ => session.into(),
    };
    let mut content = Vec::new();
    if !data.is_null() {
        let output = serde_json::to_string_pretty(data).unwrap_or_default();
        if output.len() > 20000 {
            content.push(text(
                "Browser output excerpt; the complete result is returned to the caller.",
            ));
        }
        content.push(json!({"type":"code","text":prefix(&output,20000),"language":"json"}));
    }
    if let Some(warnings) = result["warnings"].as_str().filter(|w| !w.is_empty()) {
        content.push(text(prefix(warnings, 4000)));
    }
    (summary, content)
}

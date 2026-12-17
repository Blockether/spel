use std::{
    collections::{BTreeMap, BTreeSet},
    sync::LazyLock,
};

use regex::{Captures, Regex};
use serde_json::{Value, json};
use vis_extension::{
    CallContext,
    services::{Form, SecretText},
};

use crate::{
    Fault, Result, blocking,
    browser::{self, BrowserResult},
    cli::words,
    state::State,
};

static SECRET: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"\$\{([A-Z][A-Z0-9_]*)\}").expect("secret marker pattern"));

struct Step {
    id: Value,
    args: Vec<String>,
}

impl Step {
    fn action(&self) -> &str {
        &self.args[0]
    }
    fn row(&self, success: bool, data: Value, error: Value) -> Value {
        json!({"id":self.id,"cmd":self.args,"success":success,"data":data,"error":error})
    }
}

fn parse_steps(value: &Value) -> Result<Vec<Step>> {
    let input = value
        .as_array()
        .filter(|steps| !steps.is_empty())
        .ok_or_else(|| {
            Fault::argument("Pass a non-empty list of steps, such as [['snapshot']].")
        })?;
    let mut ids = BTreeSet::new();
    input
        .iter()
        .map(|step| {
            let (id, args) = if let Some(fields) = step.as_object() {
                if fields.keys().any(|key| key != "id" && key != "command")
                    || fields.get("command").is_none()
                {
                    return Err(Fault::argument(
                        "A step object has \"command\" and an optional \"id\"",
                    ));
                }
                let id = &step["id"];
                if !id.is_null() {
                    let id = id
                        .as_str()
                        .filter(|id| !id.is_empty())
                        .ok_or_else(|| Fault::argument("A step id is a non-empty string"))?;
                    if !ids.insert(id) {
                        return Err(Fault::argument(format!(
                            "Step id '{id}' is not unique. Give each step a different id."
                        )));
                    }
                }
                (id.clone(), &step["command"])
            } else {
                (Value::Null, step)
            };
            let args = browser::parse_words(args)?;
            validate_step(&args)?;
            Ok(Step { id, args })
        })
        .collect()
}

fn validate_step(args: &[String]) -> Result<()> {
    let action = args[0].as_str();
    if matches!(action, "log" | "pause") {
        let text_ok = args
            .get(1)
            .is_some_and(|text| !text.trim().is_empty() && text.chars().count() <= 2000);
        let timeout_ok = args.len() == 2
            || (action == "pause"
                && args.len() == 4
                && args[2] == "--timeout"
                && !args[3].starts_with('0')
                && args[3].bytes().all(|c| c.is_ascii_digit())
                && args[3]
                    .parse::<u64>()
                    .is_ok_and(|seconds| (1..=86400).contains(&seconds)));
        if !text_ok || !timeout_ok {
            return Err(Fault::argument(
                "Use [\"log\", <text>] or [\"pause\", <text>], optionally with \"--timeout\", \"<seconds 1-86400>\"; text has at most 2000 characters",
            ));
        }
        return Ok(());
    }
    if !browser::COMMANDS.contains(&action)
        && !matches!(action, "open" | "snapshot" | "eval-js" | "auth")
    {
        return Err(Fault::argument(
            "A step is a list that starts with a spel.command action, open, snapshot, eval-js, auth, log or pause",
        ));
    }
    browser::validate(args)?;
    if args.iter().any(|arg| arg == "--stdin") {
        return Err(Fault::argument(
            "A step cannot read stdin; pass JavaScript as one argument",
        ));
    }
    if action == "open" && (args.len() != 2 || !browser::valid_url(&args[1])) {
        return Err(browser::invalid_url());
    }
    if action == "auth" && !matches!(args.get(1).map(String::as_str), Some("login" | "list")) {
        return Err(Fault::argument(
            "A step can use auth login <name> or auth list; save a login with native spel auth save --password-stdin",
        ));
    }
    Ok(())
}

fn find_step(steps: &[Step], id: &str) -> Result<usize> {
    steps
        .iter()
        .position(|step| step.id.as_str() == Some(id))
        .ok_or_else(|| {
            Fault::argument(format!(
                "No step has the id '{id}'. Use an id from the batch."
            ))
        })
}

async fn ask_secrets(
    cx: &CallContext,
    steps: &[Step],
    labels: &Value,
) -> vis_extension::Result<BTreeMap<String, SecretText>> {
    let names: BTreeSet<_> = steps
        .iter()
        .filter(|step| !matches!(step.action(), "pause" | "log"))
        .flat_map(|step| &step.args)
        .flat_map(|arg| {
            SECRET
                .captures_iter(arg)
                .map(|capture| capture.get(1).expect("name capture").as_str())
        })
        .collect();
    if names.is_empty() {
        return Ok(BTreeMap::new());
    }
    let missing: Vec<_> = names
        .iter()
        .filter(|name| !labels[**name].is_string())
        .copied()
        .collect();
    if !missing.is_empty() {
        return Err(Fault::argument(format!(
            "Give secrets a label for {}; the person types the value",
            missing.join(", ")
        ))
        .into());
    }
    let nodes: Vec<_> = names
        .iter()
        .map(|name| {
            json!({"name":name,"type":"password","label":labels[*name]})
                .as_object()
                .expect("field object")
                .clone()
        })
        .collect();
    let answer = cx
        .ask_form(Form {
            title: "Browser step secrets",
            nodes: &nodes,
            description: Some(
                "Spel types these values into the page. The model sees only their names.",
            ),
            ..Form::default()
        })
        .await?;
    if !answer.is_submitted {
        return Err(Fault::spel(format!(
            "No secrets were given ({}); no step ran. Provide them to start the batch.",
            answer.reason
        ))
        .into());
    }
    let mut values = BTreeMap::new();
    let mut missing = None;
    for name in names {
        if let Some(handle) = answer.secret(name)? {
            let result = cx.secret_reveal(&handle).await;
            cx.secret_forget(handle).await?;
            if let Some(value) = result?
                && !value.expose_secret().is_empty()
            {
                values.insert(name.into(), value);
                continue;
            }
        }
        missing.get_or_insert(name);
    }
    if let Some(name) = missing {
        return Err(Fault::spel(format!(
            "Secret {name} is empty; no step ran. Enter a value for it to start the batch."
        ))
        .into());
    }
    Ok(values)
}

struct Redactor<'a> {
    names: BTreeMap<&'a str, &'a str>,
    pattern: Option<Regex>,
}

impl<'a> Redactor<'a> {
    fn new(secrets: &'a BTreeMap<String, SecretText>) -> Result<Self> {
        let names: BTreeMap<_, _> = secrets
            .iter()
            .map(|(name, secret)| (secret.expose_secret(), name.as_str()))
            .collect();
        let mut literals: Vec<_> = names.keys().copied().collect();
        literals.sort_by_key(|secret| std::cmp::Reverse(secret.len()));
        let pattern = if names.is_empty() {
            None
        } else {
            let escaped = literals
                .into_iter()
                .map(regex::escape)
                .collect::<Vec<_>>()
                .join("|");
            // A regex error can contain the pattern and therefore secret text.
            Some(Regex::new(&escaped).map_err(|_| {
                Fault::spel("Batch secrets exceed the redaction limit; no step ran.")
            })?)
        };
        Ok(Self { names, pattern })
    }
    fn text(&self, text: &str) -> String {
        self.pattern.as_ref().map_or_else(
            || text.to_owned(),
            |pattern| {
                pattern
                    .replace_all(text, |capture: &Captures<'_>| {
                        format!("${{{}}}", self.names[&capture[0]])
                    })
                    .into_owned()
            },
        )
    }
    fn value(&self, value: &mut Value) {
        match value {
            Value::String(text) => *text = self.text(text),
            Value::Array(values) => values.iter_mut().for_each(|v| self.value(v)),
            Value::Object(object) => {
                *object = std::mem::take(object)
                    .into_iter()
                    .map(|(name, mut value)| {
                        self.value(&mut value);
                        (self.text(&name), value)
                    })
                    .collect();
            }
            _ => (),
        }
    }
    fn fault(&self, error: Fault) -> Fault {
        Fault {
            code: self.text(&error.code),
            message: self.text(&error.message),
            hint: error.hint.map(|hint| self.text(&hint)),
        }
    }
}

async fn pause(cx: &CallContext, step: &Step) -> vis_extension::Result<Value> {
    let id = step.id.as_str();
    let title: String = id
        .map_or_else(|| "Browser step".into(), |id| format!("Browser step {id}"))
        .chars()
        .take(120)
        .collect();
    let seconds = step
        .args
        .get(3)
        .and_then(|seconds| seconds.parse::<u64>().ok())
        .unwrap_or(900);
    let node = json!({"type":"paragraph","text":step.args[1]});
    let answer = cx
        .ask_form(Form {
            title: &title,
            nodes: &[node.as_object().expect("paragraph object").clone()],
            submit_label: Some("Continue"),
            cancel_label: Some("Stop"),
            timeout_ms: Some(seconds * 1000),
            ..Form::default()
        })
        .await?;
    if !answer.is_submitted {
        return Err(Fault::spel(format!("batch step '{}' got no Continue ({}); Earlier steps ran and later steps did not. Check the page before resuming.",id.unwrap_or("pause"),answer.reason)).into());
    }
    Ok(step.row(true, json!({"continued":true}), Value::Null))
}

#[derive(Clone, Copy)]
struct Options {
    timeout: f64,
    bail: bool,
}

async fn native_segment(
    cx: &CallContext,
    state: State,
    id: String,
    steps: &[Step],
    secrets: &BTreeMap<String, SecretText>,
    redactor: &Redactor<'_>,
    options: Options,
) -> vis_extension::Result<(Vec<Value>, String)> {
    let args: Vec<Vec<String>> = steps
        .iter()
        .filter(|step| step.action() != "log")
        .map(|step| {
            step.args
                .iter()
                .map(|arg| {
                    SECRET
                        .replace_all(arg, |capture: &Captures<'_>| {
                            secrets[&capture[1]].expose_secret().to_owned()
                        })
                        .into_owned()
                })
                .collect()
        })
        .collect();
    if args.is_empty() {
        return Ok((vec![], String::new()));
    }
    for argv in &args {
        validate_step(argv).map_err(|error| redactor.fault(error))?;
    }
    let input = serde_json::to_string(&args).map_err(|_| vis_extension::Error::BadArguments)?;
    let mut flags = words(&["batch"]);
    if options.bail {
        flags.push("--bail".into());
    }
    let outcome = blocking(cx, move || {
        Ok(browser::run(
            &state,
            &id,
            flags,
            Some(&input),
            options.timeout,
            false,
        ))
    })
    .await?;
    let mut result = outcome.map_err(|error| redactor.fault(error))?;
    let rows = result.data["results"].as_array_mut().ok_or_else(|| Fault::spel("Spel batch returned no step results. Check spel.logs(reservation_id) and the page before retrying."))?;
    // Extract the structural fields before redaction so a secret like "success"
    // cannot change the meaning of the CLI report.
    let rows = rows
        .iter_mut()
        .map(|row| {
            let success = row["success"]
                .as_bool()
                .ok_or_else(|| Fault::spel("Spel returned an invalid batch step result"))?;
            let mut data = row["data"].take();
            let mut error = row["error"].take();
            redactor.value(&mut data);
            redactor.value(&mut error);
            Ok(json!({"success":success,"data":data,"error":error}))
        })
        .collect::<Result<Vec<_>>>()?;
    Ok((rows, redactor.text(&result.warnings)))
}

pub async fn call(
    cx: &CallContext,
    state: State,
    args: Value,
) -> vis_extension::Result<BrowserResult> {
    let steps = parse_steps(&args["steps"])?;
    let start = args["start"]
        .as_str()
        .map(|id| find_step(&steps, id))
        .transpose()?
        .unwrap_or(0);
    let end = args["until"]
        .as_str()
        .map(|id| find_step(&steps, id))
        .transpose()?
        .unwrap_or(steps.len() - 1);
    if end < start {
        return Err(Fault::argument(format!(
            "Step {} comes before step {}. Choose an end at or after the start.",
            args["until"], args["start"]
        ))
        .into());
    }
    let bail = args["bail"].as_bool().unwrap_or(true);
    let timeout = args["timeout"].as_f64().unwrap_or(300.0);
    let id = args["reservation_id"]
        .as_str()
        .unwrap_or_default()
        .to_owned();
    let lookup = (state.clone(), id.clone());
    let name = blocking(cx, move || Ok(lookup.0.reservation(&lookup.1)?.name)).await?;
    let steps = &steps[start..=end];
    let secrets = ask_secrets(cx, steps, &args["secrets"]).await?;
    let redactor = Redactor::new(&secrets)?;
    let mut rows = Vec::new();
    let mut warnings = Vec::new();
    let mut index = 0;
    while index < steps.len() {
        if steps[index].action() == "pause" {
            rows.push(pause(cx, &steps[index]).await?);
            index += 1;
            continue;
        }
        let end = index
            + steps[index..]
                .iter()
                .take_while(|step| step.action() != "pause")
                .count();
        let (native, warning) = native_segment(
            cx,
            state.clone(),
            id.clone(),
            &steps[index..end],
            &secrets,
            &redactor,
            Options { timeout, bail },
        )
        .await?;
        if !warning.is_empty() {
            warnings.push(warning);
        }
        let mut native = native.into_iter();
        for step in &steps[index..end] {
            if step.action() == "log" {
                rows.push(step.row(true, json!({"log":step.args[1]}), Value::Null));
            } else if let Some(mut row) = native.next() {
                let success = row["success"].as_bool().unwrap_or(false);
                rows.push(step.row(success, row["data"].take(), row["error"].take()));
                if bail && !success {
                    break;
                }
            } else {
                return Err(Fault::spel("Spel batch returned too few step results. Check spel.logs(reservation_id) and the page before retrying.").into());
            }
        }
        if rows.len() < end {
            break;
        }
        index = end;
    }
    let mut failed = rows
        .iter()
        .enumerate()
        .filter(|(_, row)| row["success"] == false);
    if let Some((index, row)) = failed.next() {
        let name = steps[index]
            .id
            .as_str()
            .map(str::to_owned)
            .unwrap_or_else(|| {
                steps[index]
                    .args
                    .iter()
                    .take(2)
                    .cloned()
                    .collect::<Vec<_>>()
                    .join(" ")
            });
        let error = row["error"]
            .as_str()
            .unwrap_or("no error text")
            .trim_end_matches('.');
        return Err(Fault::spel(format!("batch step '{name}' ({} of {}) failed: {error}. {} step(s) failed; Earlier steps ran and nothing was retried. Check the page before resuming.",index+1,steps.len(),failed.count()+1)).into());
    }
    let output: Vec<_> = rows
        .iter()
        .filter_map(|row| match row["cmd"][0].as_str()? {
            "log" => Some(json!({"id":row["id"],"log":row["data"]["log"]})),
            "eval-js" => Some(json!({"id":row["id"],"value":row["data"]["result"]})),
            _ => None,
        })
        .collect();
    Ok(BrowserResult {
        session: name,
        action: "batch".into(),
        data: json!({"count":rows.len(),"success":true,"output":output,"results":rows}),
        warnings: warnings.join("\n"),
    })
}

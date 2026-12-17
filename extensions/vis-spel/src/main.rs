mod activity;
mod batch;
mod browser;
mod catalog;
mod cli;
mod install;
mod migrate;
mod state;

use std::{
    cell::RefCell,
    path::{Path, PathBuf},
    rc::Rc,
    sync::{
        Arc, LazyLock,
        atomic::{AtomicBool, Ordering},
    },
};

use serde_json::{Value, json};
use tokio::sync::{OnceCell, mpsc};
use vis_extension::{CallContext, Error, Extension, HandlerFuture, Tool, manifest};

use state::State;

type Result<T> = std::result::Result<T, Fault>;

#[derive(Debug)]
struct Fault {
    code: String,
    message: String,
    hint: Option<String>,
}

impl Fault {
    fn new(code: &str, message: impl Into<String>) -> Self {
        Self {
            code: code.into(),
            message: message.into(),
            hint: None,
        }
    }
    fn spel(message: impl Into<String>) -> Self {
        Self::new("spel-error", message)
    }
    fn argument(message: impl Into<String>) -> Self {
        Self::new("invalid-arguments", message)
    }
    fn external(error: impl std::fmt::Display) -> Self {
        Self::spel(error.to_string())
    }
}

impl From<std::io::Error> for Fault {
    fn from(error: std::io::Error) -> Self {
        Self::external(error)
    }
}

impl From<rusqlite::Error> for Fault {
    fn from(error: rusqlite::Error) -> Self {
        Self::external(error)
    }
}

impl From<Fault> for Error {
    fn from(error: Fault) -> Self {
        Error::fault(
            error.code,
            error.message,
            error.hint.map(|hint| json!({"hint":hint})),
        )
    }
}

thread_local! {
    static CANCELLED: RefCell<Option<Arc<AtomicBool>>> = const { RefCell::new(None) };
}

fn check_cancelled() -> Result<()> {
    if CANCELLED.with(|cell| {
        cell.borrow()
            .as_ref()
            .is_some_and(|flag| flag.load(Ordering::Relaxed))
    }) {
        Err(Fault::new(
            "cancelled",
            "The host cancelled this call; it was not retried.",
        ))
    } else {
        Ok(())
    }
}

async fn blocking<T: Send + 'static>(
    cx: &CallContext,
    run: impl FnOnce() -> Result<T> + Send + 'static,
) -> vis_extension::Result<T> {
    struct Cancel(Arc<AtomicBool>);
    impl Drop for Cancel {
        fn drop(&mut self) {
            self.0.store(true, Ordering::Relaxed);
        }
    }
    cx.check_cancelled()?;
    let guard = Cancel(Arc::new(AtomicBool::new(false)));
    let flag = guard.0.clone();
    let (host, mut commands) = mpsc::unbounded_channel();
    let mut task = tokio::task::spawn_blocking(move || {
        CANCELLED.replace(Some(flag));
        let result = cli::with_host(host, || check_cancelled().and_then(|()| run()));
        CANCELLED.replace(None);
        result
    });
    let result = loop {
        tokio::select! {
            outcome = &mut task => break outcome.map_err(|_| Error::Protocol("Spel work failed."))??,
            Some(request) = commands.recv() => cli::handle(cx, request).await,
        }
    };
    drop(guard);
    Ok(result)
}

fn declaration_rows() -> &'static [Value] {
    static ROWS: LazyLock<Vec<Value>> = LazyLock::new(|| {
        serde_json::from_str(include_str!("tools.json")).expect("tool declarations")
    });
    &ROWS
}

struct SpelTool {
    row: &'static Value,
    state: Option<State>,
    executable: Rc<OnceCell<PathBuf>>,
}

impl SpelTool {
    async fn state(&self, cx: &CallContext) -> vis_extension::Result<State> {
        if let Some(state) = &self.state {
            return Ok(state.clone());
        }
        let executable = self
            .executable
            .get_or_try_init(|| cli::reviewed_path(cx))
            .await?
            .clone();
        Ok(State(cx.state_dir().await?.join("spel"), Some(executable)))
    }
}

impl Tool for SpelTool {
    fn namespace(&self) -> Option<&'static str> {
        Some("spel")
    }

    fn id(&self) -> &'static str {
        self.row["id"].as_str().expect("tool id")
    }
    fn call<'a>(&'a self, context: &'a CallContext, arguments: Value) -> HandlerFuture<'a> {
        Box::pin(async move {
            let method = self.id();
            let args = normalize_arguments(self.row, arguments)?;
            activity::start(context, self.row).await;
            let name = args["name"].as_str().map(str::to_owned);
            let result = if method == "batch" {
                batch::call(context, self.state(context).await?, args)
                    .await
                    .and_then(vis_extension::encode_result)
            } else if method == "help" {
                catalog::help_tool.call(context, args).await
            } else if method == "spec" {
                catalog::spec_tool.call(context, args).await
            } else if method == "releases" {
                blocking(context, move || {
                    install::releases(
                        args["page"].as_u64().unwrap_or(0),
                        args["per_page"].as_u64().unwrap_or(0),
                    )
                })
                .await
            } else {
                let caller = context
                    .context()
                    .get("session")
                    .and_then(|session| session.get("id"))
                    .and_then(Value::as_str)
                    .map(str::to_owned);
                let state = self.state(context).await?;
                blocking(context, move || {
                    dispatch(state, method, &args, caller.as_deref())
                })
                .await
            };
            activity::finish(context, self.row, name.as_deref(), &result).await;
            result
        })
    }
    // The existing declaration includes tags, Activity and package-level result refs.
    fn declaration(&self) -> vis_extension::Result<Value> {
        Ok(self.row.clone())
    }
}

fn dispatch(state: State, method: &str, args: &Value, caller: Option<&str>) -> Result<Value> {
    let text = |key| args[key].as_str().unwrap_or_default();
    match method {
        #[cfg(test)]
        "spec" => catalog::spec(args["name"].as_str()),
        #[cfg(test)]
        "help" => catalog::help(args["name"].as_str()),
        "installed" => encode(state.installation(true)?),
        "install" => encode(install::browsers(&state, args)?),
        "prepare_profile" => state.prepare_profile(text("name")),
        "reserve" => state.reserve(args, caller),
        "reservations" => state.list(args, caller, false),
        "share" | "unshare" | "hand_over" => {
            state.transfer(text("reservation_id"), text("session_id"), method)
        }
        _ => encode(browser::call(&state, method, args)?),
    }
}

fn encode(value: impl serde::Serialize) -> Result<Value> {
    serde_json::to_value(value).map_err(Fault::external)
}

fn normalize_arguments(row: &Value, arguments: Value) -> Result<Value> {
    let mut arguments = arguments
        .as_object()
        .cloned()
        .ok_or_else(|| Fault::argument("Expected arguments object"))?;
    let params = row["parameters"].as_array().expect("parameter rows");
    let accepts = |key: &str| {
        params.iter().any(|param| {
            param["name"] == key
                || param["aliases"]
                    .as_array()
                    .is_some_and(|aliases| aliases.iter().any(|alias| alias == key))
        })
    };
    if let Some(name) = arguments.keys().find(|key| !accepts(key)) {
        let known = params
            .iter()
            .filter_map(|param| param["name"].as_str())
            .collect::<Vec<_>>()
            .join(", ");
        return Err(Fault::argument(format!(
            "Unknown argument {name}. Arguments: {known}"
        )));
    }
    let mut result = serde_json::Map::new();
    for param in row["parameters"].as_array().expect("parameter rows") {
        let name = param["name"].as_str().expect("parameter name");
        let mut value = arguments.remove(name);
        if let Some(aliases) = param["aliases"].as_array() {
            for alias in aliases.iter().filter_map(Value::as_str) {
                if let Some(alternate) = arguments.remove(alias)
                    && value.replace(alternate).is_some()
                {
                    return Err(Fault::argument(format!(
                        "Give {name} or its alias {alias}, not both"
                    )));
                }
            }
        }
        let value = match value {
            Some(value) => value,
            None if param["required"] == true => {
                return Err(Fault::argument(format!("Argument {name} is required")));
            }
            None => param["default"].clone(),
        };
        let is_type = |kind: &str| match kind {
            "array" => value.is_array(),
            "boolean" => value.is_boolean(),
            "integer" => value.is_i64() || value.is_u64(),
            "number" => value.is_number(),
            "null" => value.is_null(),
            "object" => value.is_object(),
            "string" => value.is_string(),
            _ => false,
        };
        let types = &param["type"];
        if !(types.as_str().is_some_and(is_type)
            || types
                .as_array()
                .is_some_and(|types| types.iter().filter_map(Value::as_str).any(is_type)))
        {
            return Err(Fault::argument(format!(
                "Argument {name} must match {types}"
            )));
        }
        result.insert(name.into(), value);
    }
    Ok(Value::Object(result))
}

fn extension(state: Option<State>) -> Extension {
    let executable = Rc::new(OnceCell::new());
    declaration_rows().iter().fold(
        Extension::new().prompt(include_str!("prompt.txt")),
        |extension, row| {
            extension.tool(SpelTool {
                row,
                state: state.clone(),
                executable: executable.clone(),
            })
        },
    )
}

fn metadata() -> vis_extension::Result<Value> {
    serde_json::from_str(include_str!("package.json")).map_err(|_| Error::InvalidResult)
}

fn main() -> vis_extension::Result<()> {
    let mut args = std::env::args_os().skip(1);
    if args.next().is_some_and(|arg| arg == "migrate-legacy") {
        let state = args
            .next()
            .filter(|_| args.next().is_none())
            .ok_or(Error::Protocol(
                "Usage: vis-spel migrate-legacy <package-state-directory>",
            ))?;
        let home = std::env::home_dir().ok_or(Error::Protocol("Spel needs a home directory."))?;
        migrate::legacy(&home.join(".vis/spel"), Path::new(&state))
            .map_err(|error| Error::Declaration(error.message))?;
        return Ok(());
    }
    let extension = extension(None);
    if manifest::command(&extension, metadata()?, Path::new("vis-extension.json"))? {
        return Ok(());
    }
    vis_extension::serve(extension)
}

#[cfg(all(test, unix))]
mod tests;

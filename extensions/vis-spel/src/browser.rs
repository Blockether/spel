use std::{path::PathBuf, sync::LazyLock};

use regex::Regex;
use rusqlite::params;
use serde::Serialize;
use serde_json::{Value, json};
use url::Url;

use crate::{
    Fault, Result,
    cli::{execute, words},
    install,
    state::State,
};

pub const COMMANDS: &[&str] = &[
    "click",
    "dblclick",
    "fill",
    "type",
    "press",
    "keydown",
    "keyup",
    "hover",
    "mouse",
    "select",
    "check",
    "uncheck",
    "focus",
    "clear",
    "scroll",
    "scrollintoview",
    "drag",
    "upload",
    "back",
    "forward",
    "reload",
    "wait",
    "get",
    "is",
    "find",
    "tab",
    "frame",
    "set",
    "console",
    "errors",
    "network",
    "trace",
    "annotate",
    "unannotate",
    "diff",
    "cookies",
    "storage",
    "download",
];
const PROTECTED: &[&str] = &[
    "--session",
    "--cdp",
    "--cdp-url",
    "--auto-connect",
    "--auto-launch",
    "--browser",
    "--engine",
    "--provider",
    "--profile",
    "--user-data-dir",
    "--executable-path",
    "--channel",
    "--undetected",
    "--no-undetected",
    "--no-stealth",
    "--args",
    "--headed",
    "--headless",
    "--interactive",
    "--json",
    "--content-boundaries",
    "--command-budget",
    "--max-output",
    "--all-sessions",
    "--all",
    "--daemon",
    "--help",
    "-h",
];

#[derive(Serialize)]
pub struct BrowserResult {
    pub session: String,
    pub action: String,
    pub data: Value,
    pub warnings: String,
}

pub fn validate(args: &[String]) -> Result<()> {
    for arg in args {
        if matches!(arg.as_str(), "-h" | "--help") {
            return Err(Fault::argument(
                "Read syntax with spel.help('spel.command'); --help is not a browser action",
            ));
        }
        if arg.contains('\0') {
            return Err(Fault::argument(
                "An argument contains a NUL character. Remove it before calling Spel.",
            ));
        }
        let flag = arg.split('=').next().unwrap_or(arg);
        if PROTECTED.contains(&flag) {
            return Err(Fault::argument(format!(
                "Argument '{flag}' cannot override reservation or browser-global flags. Remove it and use the tool or reservation options instead."
            )));
        }
    }
    Ok(())
}

pub fn valid_url(url: &str) -> bool {
    let url = url.trim_start_matches(|c| c <= '\u{20}');
    url.split_once(':').is_some_and(|(scheme, _)| {
        ["http", "https", "file", "data", "about"]
            .iter()
            .any(|allowed| scheme.eq_ignore_ascii_case(allowed))
    })
}

pub fn invalid_url() -> Fault {
    Fault::argument("Supply an explicit http(s), file, data or about URL")
}

pub fn parse_words(value: &Value) -> Result<Vec<String>> {
    value
        .as_array()
        .filter(|args| !args.is_empty())
        .and_then(|args| {
            args.iter()
                .map(|arg| arg.as_str().map(str::to_owned))
                .collect()
        })
        .ok_or_else(|| {
            Fault::argument("Pass a non-empty list of strings, such as [\"get\", \"url\"].")
        })
}

const DEDICATED: &[(&str, &str)] = &[
    ("open", "spel.open(reservation_id, url)"),
    ("goto", "spel.open(reservation_id, url)"),
    ("navigate", "spel.open(reservation_id, url)"),
    ("eval", "spel.evaluate(reservation_id, code)"),
    ("eval-js", "spel.evaluate(reservation_id, code)"),
    ("evaluate", "spel.evaluate(reservation_id, code)"),
    ("js", "spel.evaluate(reservation_id, code)"),
    ("eval-sci", "spel.sci(reservation_id, code)"),
    ("sci", "spel.sci(reservation_id, code)"),
    ("close", "spel.release(reservation_id)"),
    ("quit", "spel.release(reservation_id)"),
    ("snapshot", "spel.snapshot(reservation_id)"),
    ("screenshot", "spel.screenshot(reservation_id, path)"),
    ("health", "spel.health(reservation_id)"),
    ("cancel", "spel.cancel(reservation_id, command_id)"),
];

fn command_tools(action: &str) -> Option<&'static str> {
    DEDICATED
        .iter()
        .find(|(name, _)| *name == action)
        .map(|(_, tool)| *tool)
}

// Match the old tool's close-action lookup for short ASCII command names.
fn matching_bytes(a: &[u8], b: &[u8]) -> usize {
    let (mut ai, mut bi, mut size) = (0, 0, 0);
    for i in 0..a.len() {
        for j in 0..b.len() {
            let count = a[i..]
                .iter()
                .zip(&b[j..])
                .take_while(|(a, b)| a == b)
                .count();
            if count > size {
                (ai, bi, size) = (i, j, count);
            }
        }
    }
    if size == 0 {
        0
    } else {
        size + matching_bytes(&a[..ai], &b[..bi]) + matching_bytes(&a[ai + size..], &b[bi + size..])
    }
}

fn closest_actions(action: &str) -> String {
    if action.len() > 40 || !action.is_ascii() {
        return String::new();
    }
    let mut ranked: Vec<_> = COMMANDS
        .iter()
        .copied()
        .chain(DEDICATED.iter().map(|(name, _)| *name))
        .filter_map(|name| {
            let score = 2.0 * matching_bytes(name.as_bytes(), action.as_bytes()) as f64
                / (name.len() + action.len()) as f64;
            (score >= 0.6).then_some((score, name))
        })
        .collect();
    ranked.sort_by(|(a, an), (b, bn)| b.total_cmp(a).then_with(|| bn.cmp(an)));
    let suggestions: Vec<_> = ranked
        .into_iter()
        .take(3)
        .map(|(_, name)| {
            command_tools(name).map_or_else(|| name.into(), |tool| format!("{name} ({tool})"))
        })
        .collect();
    if suggestions.is_empty() {
        String::new()
    } else {
        format!(" Closest actions: {}.", suggestions.join(", "))
    }
}

fn validate_command(args: &[String]) -> Result<()> {
    let action = &args[0];
    if let Some(tool) = command_tools(action) {
        return Err(Fault::argument(format!(
            "Unsupported action '{action}'; use {tool}."
        )));
    }
    if !COMMANDS.contains(&action.as_str()) {
        return Err(Fault::argument(format!(
            "Unsupported action '{action}'.{} Read syntax with spel.help('spel.command'), including set viewport.",
            closest_actions(action)
        )));
    }
    validate(args)
}

pub fn run(
    state: &State,
    session: &str,
    args: Vec<String>,
    input: Option<&str>,
    timeout: f64,
    diagnostic: bool,
) -> Result<BrowserResult> {
    if !(timeout > 0.0 && timeout <= 900.0) {
        return Err(Fault::argument("timeout must be in (0, 900] seconds"));
    }
    let row = state.reservation(session)?;
    let action = args[0].clone();
    let mut flags = words(&[
        "--session",
        &row.name,
        "--json",
        "--content-boundaries",
        if row.browser == "lightpanda" {
            "--engine"
        } else {
            "--browser"
        },
        &row.browser,
        "--no-stealth",
    ]);
    if row.headed {
        flags.push("--headed".into());
    }
    if let Some(cdp) = &row.cdp {
        flags.extend(words(&["--cdp", cdp]));
    }
    if let Some(profile) = &row.profile {
        flags.extend(words(&["--profile", &profile.to_string_lossy()]));
    }
    if row.undetected {
        flags.push("--undetected".into());
    }
    if let Some(channel) = &row.channel
        && row.cdp.is_none()
    {
        flags.extend(words(&["--channel", channel]));
    }
    let budget = (timeout * 1000.0) as u64;
    let mut process_timeout = timeout;
    if budget > 25000 && row.version_at_least([0, 9, 56]) {
        flags.extend(words(&["--command-budget", &budget.to_string()]));
        process_timeout += 10.0;
    }
    if !diagnostic {
        state.db(|db| {
            db.execute("UPDATE reservations SET started=1 WHERE id=?", [session])?;
            Ok(())
        })?;
    }
    flags.extend(args);
    let output = execute(&row.executable, &flags, input, process_timeout)?;
    let stderr = output.warnings.trim();
    let tail = stderr
        .chars()
        .rev()
        .take(2000)
        .collect::<Vec<_>>()
        .into_iter()
        .rev()
        .collect::<String>();
    let data: Value = if output.text.trim().is_empty() {
        Value::Null
    } else {
        serde_json::from_str(&output.text).map_err(|_| {
            let note = if tail.is_empty() { String::new() } else { format!(" Stderr: {tail}") };
            Fault::spel(format!("{action} returned non-JSON output (exit {}). Check spel.logs(reservation_id) before retrying.{note}",output.code))
        })?
    };
    let report = data.as_object().is_some_and(|obj| {
        (diagnostic && action == "health" && obj.contains_key("status"))
            || (action == "batch" && obj.contains_key("results"))
    });
    if output.code != 0 && !report {
        let code = data["error_code"].as_str();
        let hint = data["hint"].as_str();
        let mut failure = format!("{action} failed (exit {})", output.code);
        if let Some(code) = code {
            failure.push_str(&format!(" [{code}]"));
        }
        // Playwright explains a missing browser with a Maven command that does
        // not apply here; the browsers live in the private home of the CLI.
        let missing = data["error"]
            .as_str()
            .is_some_and(|error| error.contains("Executable doesn't exist"));
        // Spel reports a browser that cannot load its shared libraries as a
        // closed page; name the missing library and the command that adds it.
        let library = data["error"].as_str().and_then(|error| {
            let rest = error
                .split("error while loading shared libraries: ")
                .nth(1)?;
            Some(rest.split(':').next().unwrap_or(rest).trim().to_owned())
        });
        if missing {
            failure.push_str(": Chromium is not installed for Vis");
        } else if let Some(library) = &library {
            failure.push_str(&format!(
                ": Chromium cannot start because the system library {library} is missing"
            ));
        } else if let Some(error) = data["error"].as_str() {
            failure.push_str(&format!(": {error}"));
        } else if data.is_null() {
            failure.push_str(": no JSON output");
        }
        let hint = if missing {
            Some("Run spel.install() once, then retry")
        } else if library.is_some() {
            Some(
                "Install the system libraries of Chromium: run `spel install --with-deps chromium` \
                 in a terminal (it uses sudo), then retry",
            )
        } else {
            hint
        };
        let mut parts = vec![
            failure,
            hint.unwrap_or("Check spel.logs(reservation_id) before retrying")
                .to_owned(),
        ];
        if !tail.is_empty() {
            parts.push(format!("Stderr: {tail}"));
        }
        let message = parts
            .iter()
            .map(|part| part.trim().trim_end_matches('.'))
            .collect::<Vec<_>>()
            .join(". ")
            + ".";
        return Err(Fault {
            code: code
                .filter(|code| !code.trim().is_empty())
                .unwrap_or("spel-error")
                .into(),
            message,
            hint: hint.map(str::to_owned),
        });
    }
    Ok(BrowserResult {
        session: row.name,
        action,
        data,
        warnings: output.warnings,
    })
}

pub fn call(state: &State, method: &str, args: &Value) -> Result<BrowserResult> {
    let session = args["reservation_id"].as_str().unwrap_or_default();
    let timeout = args["timeout"].as_f64().unwrap_or(60.0);
    let plain = |args| run(state, session, args, None, 60.0, false);
    let diagnostic = |args| run(state, session, args, None, 60.0, true);
    let text = |key: &str| args[key].as_str().unwrap_or_default();
    match method {
        "connect" => connect(state, session, text("endpoint")),
        "open" => open(state, session, text("url"), timeout),
        "snapshot" => plain(snapshot(args)?),
        "command" => {
            let flags = parse_words(&args["arguments"])?;
            validate_command(&flags)?;
            run(state, session, flags, None, timeout, false)
        }
        "evaluate" => {
            let source = text("javascript");
            let script = if args["args"].is_null() {
                source.to_owned()
            } else {
                format!("({source}\n)(...{})", args["args"])
            };
            run(
                state,
                session,
                words(&["eval-js", "--stdin"]),
                Some(&script),
                timeout,
                false,
            )
        }
        "sci" => run(
            state,
            session,
            words(&["eval-sci", "--stdin"]),
            Some(text("code")),
            timeout,
            false,
        ),
        "screenshot" => plain(screenshot(state, session, args)?),
        "health" if args["reservation_id"].is_null() => readiness(state),
        "health" => diagnostic(words(&["health"])),
        "cancel" => {
            static ID: LazyLock<Regex> =
                LazyLock::new(|| Regex::new(r"^[A-Za-z0-9_-]+$").expect("command ID pattern"));
            let id = text("command_id");
            if id == "all" || !ID.is_match(id) {
                return Err(Fault::argument(
                    "Supply one command ID from health, not all",
                ));
            }
            diagnostic(words(&["cancel", id]))
        }
        "logs" => {
            let lines = args["lines"].as_i64().unwrap_or(50);
            if !(1..=500).contains(&lines) {
                return Err(Fault::argument("lines must be 1–500"));
            }
            diagnostic(words(&["logs", "-n", &lines.to_string()]))
        }
        "release" => {
            let result = diagnostic(words(&["close"]))?;
            state.db(|db| {
                db.execute("DELETE FROM reservations WHERE id=?", [session])?;
                db.execute("DELETE FROM shares WHERE reservation_id=?", [session])?;
                Ok(())
            })?;
            Ok(result)
        }
        _ => Err(Fault::argument("Unknown browser action")),
    }
}

fn connect(state: &State, session: &str, endpoint: &str) -> Result<BrowserResult> {
    if !endpoint.contains("://")
        || Url::parse(endpoint).ok().is_none_or(|url| {
            !matches!(url.scheme(), "http" | "https" | "ws" | "wss")
                || !url.has_host()
                || !url.username().is_empty()
                || url.password().is_some()
                || url.query().is_some()
                || url.fragment().is_some()
        })
    {
        return Err(Fault::argument(
            "Use an explicit HTTP(S)/WS(S) CDP endpoint without credentials, query or fragment",
        ));
    }
    let row = state.reservation(session)?;
    if row.browser != "chromium" {
        return Err(Fault::argument(
            "CDP requires a Chromium reservation. Reserve with browser='chromium'.",
        ));
    }
    if row.profile.is_some() {
        return Err(Fault::argument(
            "CDP cannot use a managed profile; reserve without profile",
        ));
    }
    let updated = state.db(|db| {
        Ok(db.execute(
            "UPDATE reservations SET cdp=?, started=1 WHERE id=? AND started=0",
            params![endpoint, session],
        )?)
    })?;
    if updated == 0 {
        return Err(Fault::spel(
            "Reservation already used. Reserve a new session to connect.",
        ));
    }
    run(
        state,
        session,
        words(&["open", "about:blank"]),
        None,
        60.0,
        false,
    )
}

fn open(state: &State, session: &str, url: &str, timeout: f64) -> Result<BrowserResult> {
    if !valid_url(url) {
        return Err(invalid_url());
    }
    if !(0.001..=895.0).contains(&timeout) {
        return Err(Fault::argument("timeout must be in [0.001, 895] seconds"));
    }
    let row = state.reservation(session)?;
    if !row.started
        && row.browser == "chromium"
        && row.cdp.is_none()
        && row.channel.is_none()
        && !row.headed
        && row.profile.is_none()
        && !row.undetected
        && install::chromium_installed(&row.executable)? == Some(false)
    {
        return Err(Fault {
            code: "browser-not-installed".into(),
            message: format!(
                "Headless Chromium for Spel {} is missing from the private cache. Run spel.install().",
                row.version.as_deref().unwrap_or("None")
            ),
            hint: None,
        });
    }
    let mut flags = words(&["open", url]);
    if row.version_at_least([0, 9, 58]) {
        flags.extend(words(&[
            "--load-timeout",
            &((timeout * 1000.0) as u64).to_string(),
        ]));
    }
    run(state, session, flags, None, timeout + 5.0, false)
}

fn snapshot(args: &Value) -> Result<Vec<String>> {
    let scope = args["scope"].as_str();
    let selector = args["selector"].as_str();
    if scope.is_some() && selector.is_some() && scope != selector {
        return Err(Fault::argument(
            "scope and selector name one subtree; give one value",
        ));
    }
    let frames = args["frames"].as_bool().unwrap_or(false);
    let mut flags = words(&["snapshot", "-c"]);
    if args["interactive"].as_bool().unwrap_or(true) {
        flags.push("-i".into());
    }
    if let Some(selector) = scope.or(selector) {
        if frames {
            return Err(Fault::argument(
                "scope and frames cannot be combined. Omit scope to include all iframes.",
            ));
        }
        flags.extend(words(&["-s", selector]));
    }
    if let Some(depth) = args["depth"].as_i64() {
        if !(1..=100).contains(&depth) {
            return Err(Fault::argument("depth must be 1–100"));
        }
        flags.extend(words(&["-d", &depth.to_string()]));
    }
    validate(&flags[1..])?;
    if frames {
        flags.push("--all".into());
    }
    Ok(flags)
}

fn screenshot(state: &State, session: &str, args: &Value) -> Result<Vec<String>> {
    let path = args["path"].as_str().unwrap_or_default();
    let target = if let Some(relative) = path.strip_prefix("~/") {
        std::env::home_dir()
            .map(|home| home.join(relative))
            .unwrap_or_else(|| PathBuf::from(path))
    } else {
        PathBuf::from(path)
    };
    if !target.is_absolute() {
        return Err(Fault::argument(format!(
            "Screenshot path '{path}' is not absolute. Use a new absolute path."
        )));
    }
    if target.symlink_metadata().is_ok() {
        return Err(Fault::argument(format!(
            "Screenshot path {target:?} already exists. Use a new path."
        )));
    }
    if !target.parent().is_some_and(|p| p.is_dir()) {
        return Err(Fault::argument(format!(
            "Screenshot path {target:?} has no parent directory. Create the directory or use an existing one."
        )));
    }
    let annotated = args["annotated"].as_bool().unwrap_or(true);
    let full = args["full_page"].as_bool();
    let mut flags = words(&["screenshot", &target.to_string_lossy()]);
    if annotated {
        flags.push("-a".into());
        if full == Some(false) {
            let output = execute(
                &state.reservation(session)?.executable,
                &words(&["version"]),
                None,
                60.0,
            )?;
            if output.code != 0
                || output
                    .text
                    .trim()
                    .strip_prefix("spel ")
                    .and_then(install::version)
                    .is_none_or(|version| version < [0, 9, 38])
            {
                return Err(Fault::spel(
                    "Annotated viewport screenshots require Spel 0.9.38 or newer. Install the current native release and reserve a new session.",
                ));
            }
            flags.push("--viewport".into());
        }
    }
    if full == Some(true) {
        flags.push("-f".into());
    }
    Ok(flags)
}

fn readiness(state: &State) -> Result<BrowserResult> {
    let installed = state.installation(true)?;
    let rows = state.list(&Value::Null, None, true)?;
    Ok(BrowserResult {
        session: String::new(),
        action: "health".into(),
        data: json!({"status":if installed.is_some() {"ok"} else {"not_installed"},"version":installed.as_ref().map(|row|&row.version),"browsers_installed":installed.as_ref().map(|row|row.browsers_installed),"reservations":rows}),
        warnings: String::new(),
    })
}

#[cfg(test)]
#[test]
fn typos_recommend_the_browser_action_or_dedicated_tool() {
    for (typo, expected) in [
        ("clik", "Closest actions: click"),
        ("screnshot", "screenshot (spel.screenshot"),
    ] {
        let error = validate_command(&words(&[typo])).unwrap_err();
        assert!(error.message.contains(expected), "{}", error.message);
    }
}

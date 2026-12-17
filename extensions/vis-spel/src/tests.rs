use std::{fs, os::unix::fs::PermissionsExt, path::Path, sync::LazyLock, time::Duration};

use rusqlite::params;
use serde_json::{Value, json};
use vis_extension_test::{Host, with_worker};

use super::*;

static FIXTURE: LazyLock<Value> = LazyLock::new(|| {
    serde_json::from_str(include_str!("../tests/fixtures/runtime-parity.json")).unwrap()
});

fn fixture(key: &str) -> &str {
    FIXTURE[key].as_str().unwrap()
}

fn fake_binary(root: &Path) -> std::path::PathBuf {
    let binary = root.join("fake-spel");
    let source = r#"#!/usr/bin/env python3
import json, sys, pathlib
args = sys.argv[1:]
root = pathlib.Path(__file__).parent
errors = root / 'fail'
if args == ['version']:
    print('spel ' + ((root / 'version').read_text().strip() if (root / 'version').exists() else '0.9.61'))
    sys.exit(0)
if args[:1] == ['install']:
    if args == ['install', '--dry-run', '--only-shell', 'chromium']:
        print('  Install location:  /host/cache/chromium_headless_shell-1280')
    elif args == ['install', '--list']:
        print('  Browsers:\n    /host/cache/chromium_headless_shell-1280')
    elif args == ['install', 'chromium']:
        (root / 'browser-installed').touch()
    else:
        sys.exit('unexpected browser installation')
    sys.exit(0)
payload = sys.stdin.read()
with (root / 'argv.jsonl').open('a') as log:
    log.write(json.dumps([args,payload])+'\n')
if errors.exists():
    print(json.dumps({'error_code':'fixture-error','error':'fixture failure','hint':'check fixture'}))
    sys.exit(2)
if (root / 'missing-library').exists():
    print(json.dumps({'error_code':'target_closed','error':"Target page, context or browser has been closed\nBrowser logs:\n[pid=7][err] /home/x/chrome-headless-shell: error while loading shared libraries: libatk-1.0.so.0: cannot open shared object file: No such file or directory",'hint':'The browser or tab closed during the command. Re-open the page and retry.'}))
    sys.exit(1)
if (root / 'missing-browser').exists():
    print(json.dumps({'error':"Executable doesn't exist at /home/chrome\nPlease run: mvn exec:java install"}))
    sys.exit(1)
response = json.loads((root / 'response.json').read_text())
if 'batch' in args:
    response = {'results':[{'cmd':cmd, 'success':True, 'data': {'result': cmd[-1]} if cmd[0]=='fill' else response, 'error':None} for cmd in json.loads(payload)]}
print(json.dumps(response))
sys.stderr.write('fixture warning\n')
"#;
    fs::write(&binary, source).unwrap();
    fs::set_permissions(&binary, fs::Permissions::from_mode(0o700)).unwrap();
    fs::write(
        root.join("response.json"),
        FIXTURE["native_response"].to_string(),
    )
    .unwrap();
    binary
}

fn pin(state: &State, binary: &Path, version: &str) {
    state
        .db(|db| {
            db.execute(
                "INSERT OR REPLACE INTO installation VALUES(1,?,?,0)",
                params![version, binary.to_str()],
            )?;
            Ok(())
        })
        .unwrap();
}

fn invoke(state: &State, method: &str, args: Value, caller: Option<&str>) -> Result<Value> {
    let row = declaration_rows()
        .iter()
        .find(|row| row["id"] == method)
        .unwrap();
    dispatch(
        state.clone(),
        method,
        &normalize_arguments(row, args)?,
        caller,
    )
}

fn fake_exec(event: &Value, binary: &Path) -> Value {
    let payload = &event["payload"];
    assert_eq!(payload["name"], "spel");
    assert_eq!(payload["env"]["SPEL_SESSION_IDLE_TIMEOUT"], "900000");
    let args: Vec<String> = serde_json::from_value(payload["args"].clone()).unwrap();
    let timeout = payload["timeout_ms"].as_u64().unwrap() as f64 / 1000.0;
    let input = payload["stdin"].as_str();
    if args.iter().any(|arg| arg == "batch") {
        assert!(input.is_some(), "batch parameters belong on stdin");
        assert_eq!(timeout, 310.0);
    }
    let output = cli::local::execute(binary, &args, input, timeout).unwrap();
    json!({"path":output.path,"home_mode":"private","jailed":true,"exit_code":output.code,"stdout":output.text,"stderr":output.warnings,"duration_ms":0})
}

async fn call_host(
    host: &mut Host,
    binary: &Path,
    method: &str,
    args: Value,
    caller: &str,
) -> Value {
    let id = host.request(json!({"op":"call","call":"test-call","kind":"tool","target":format!("spel.{method}"),"arguments":args,"context":{"session":{"id":caller}}})).await.unwrap();
    loop {
        let event = host.receive_control().await.unwrap();
        if event["id"] == id && event.get("value").is_some() {
            return event["value"].clone();
        }
        let reply = match event["service"].as_str().unwrap() {
            "activity-publish" => {
                assert!(event["payload"]["headline"].is_string(), "{event}");
                json!(true)
            }
            "host-exec" => fake_exec(&event, binary),
            "state-dir" => json!(binary.parent().unwrap()),
            service => panic!("unexpected host service {service}"),
        };
        host.answer(&event, reply).await.unwrap();
    }
}

#[test]
fn manifest_matches_the_spel_declaration() {
    let generated = manifest::declaration(&extension(None), metadata().unwrap()).unwrap();
    let stored: Value = serde_json::from_str(include_str!("../vis-extension.json")).unwrap();
    assert_eq!(generated, stored);
    assert_eq!(generated["name"], "vis-spel");
    assert_eq!(generated["alias"], "spel");
    assert_eq!(generated["version"], env!("CARGO_PKG_VERSION"));
    assert_eq!(
        generated["groups"][0]["methods"].as_array().unwrap().len(),
        23
    );
}

#[test]
fn discovery_requires_no_home_and_returns_complete_catalog() {
    let base = tempfile::tempdir().unwrap();
    let state = State(base.path().join("not-created"), None);
    let listing = invoke(&state, "help", json!({}), None).unwrap();
    let namespaces = invoke(&state, "spec", json!({}), None).unwrap();
    let tools = namespaces[0]["members"].as_array().unwrap();
    assert_eq!(tools.len(), 23);
    for tool in tools {
        let name = &tool["name"];
        let detail = invoke(&state, "help", json!({"name":name}), None).unwrap();
        assert!(listing.as_str().unwrap().contains(name.as_str().unwrap()));
        assert!(
            detail
                .as_str()
                .unwrap()
                .contains(tool["description"].as_str().unwrap())
        );
    }
    let spec = invoke(&state, "spec", json!({"name":"spel.snapshot"}), None).unwrap();
    assert_eq!(spec["returns"]["name"], "BrowserResult");
    assert_eq!(spec["parameters"][1]["kind"], "keyword_only");
    assert!(
        invoke(&state, "help", json!({"name":"spel.viewport"}), None)
            .unwrap_err()
            .message
            .contains("spel.command")
    );
    assert!(
        invoke(&state, "help", json!({"name":"workflow"}), None)
            .unwrap()
            .as_str()
            .unwrap()
            .contains(r#"spel.snapshot(lease["id"], frames=True)"#)
    );
    assert!(!state.0.exists());
}

#[test]
fn concurrent_profile_reservations_exclude_each_other() {
    let root = tempfile::tempdir().unwrap();
    let state = State(root.path().to_owned(), None);
    pin(&state, &fake_binary(root.path()), fixture("version"));
    state.prepare_profile("profile").unwrap();
    let barrier = std::sync::Barrier::new(2);
    std::thread::scope(|scope| {
        let first = scope.spawn(|| {
            barrier.wait();
            state.reserve(&json!({"profile":"profile","label":"first"}), None)
        });
        barrier.wait();
        let second = state.reserve(&json!({"profile":"profile","label":"second"}), None);
        assert_ne!(first.join().unwrap().is_ok(), second.is_ok());
    });
}

#[test]
fn legacy_database_rows_remain_visible_and_pinned() {
    let root = tempfile::tempdir().unwrap();
    let state = State(root.path().to_owned(), None);
    let id = "123456789012345678901234567890ab";
    let connection = rusqlite::Connection::open(root.path().join("sessions.sqlite3")).unwrap();
    connection.execute_batch("CREATE TABLE reservations (id TEXT PRIMARY KEY, name TEXT UNIQUE NOT NULL, label TEXT UNIQUE NOT NULL, executable TEXT NOT NULL, browser TEXT NOT NULL, headed INTEGER NOT NULL, cdp TEXT, started INTEGER NOT NULL DEFAULT 0); CREATE TABLE shares (reservation TEXT NOT NULL, session TEXT NOT NULL, PRIMARY KEY (reservation, session)); INSERT INTO shares VALUES ('gone','old-share');").unwrap();
    connection.execute("INSERT INTO reservations VALUES (?,'agent-legacy','legacy','/pinned/spel','chromium',0,NULL,0)",[id]).unwrap();
    drop(connection);
    let row = &state
        .list(&json!({}), Some(fixture("caller")), false)
        .unwrap()[0];
    assert_eq!(row["id"], id);
    assert_eq!(row["owner_session_id"], Value::Null);
    assert_eq!(
        state.reservation(id).unwrap().executable,
        Path::new("/pinned/spel")
    );
    assert_eq!(
        state
            .db(
                |db| Ok(db.query_row("SELECT count(*) FROM shares", [], |row| row
                    .get::<_, i64>(0))?)
            )
            .unwrap(),
        0
    );
}

#[test]
fn legacy_columns_become_ids_and_epoch_milliseconds() {
    let root = tempfile::tempdir().unwrap();
    let state = State(root.path().to_owned(), None);
    let id = "123456789012345678901234567890ab";
    let owner = fixture("caller");
    let target = fixture("target");
    let connection = rusqlite::Connection::open(root.path().join("sessions.sqlite3")).unwrap();
    connection.execute_batch("CREATE TABLE reservations (id TEXT PRIMARY KEY, name TEXT UNIQUE NOT NULL, label TEXT UNIQUE NOT NULL, executable TEXT NOT NULL, browser TEXT NOT NULL, headed INTEGER NOT NULL, cdp TEXT, started INTEGER NOT NULL DEFAULT 0, profile TEXT, owner TEXT, created INTEGER); CREATE TABLE shares (reservation TEXT NOT NULL, session TEXT NOT NULL, PRIMARY KEY (reservation, session));").unwrap();
    connection.execute("INSERT INTO reservations VALUES (?,'agent-old','old','/pinned/spel','chromium',0,NULL,0,NULL,?,1700000000)", params![id, owner]).unwrap();
    connection
        .execute("INSERT INTO shares VALUES (?,?)", params![id, target])
        .unwrap();
    drop(connection);
    for _ in 0..2 {
        let row = &state.list(&json!({}), Some(owner), false).unwrap()[0];
        assert_eq!(row["created_at"], 1_700_000_000_000_i64);
        assert_eq!(row["owner_session_id"], owner);
        assert_eq!(row["shared_session_ids"], json!([target]));
        assert!(
            row.get("created").is_none()
                && row.get("owner").is_none()
                && row.get("shared").is_none()
        );
    }
    let error = invoke(&state, "release", json!({"session":id}), Some(owner)).unwrap_err();
    assert!(
        error.message.contains("Unknown argument session"),
        "{}",
        error.message
    );
    assert!(
        error.message.contains("reservation_id"),
        "{}",
        error.message
    );
    let error = invoke(
        &state,
        "share",
        json!({"reservation_id":id,"to":target}),
        Some(owner),
    )
    .unwrap_err();
    assert!(error.message.contains("session_id"), "{}", error.message);
}

#[test]
fn command_policy_protects_global_flags_and_rejects_bad_endpoints() {
    let root = tempfile::tempdir().unwrap();
    let state = State(root.path().join("not-created"), None);
    for flag in [
        "--all-sessions",
        "--profile=personal",
        "--help",
        "--cdp=https://example.com",
        "--engine=lightpanda",
    ] {
        let error = invoke(
            &state,
            "command",
            json!({"reservation_id":"none","arguments":["get",flag]}),
            None,
        )
        .unwrap_err();
        assert_eq!(error.code, "invalid-arguments");
    }
    for endpoint in [
        "ws://name:password@localhost",
        "http://localhost/?secret=1",
        "ftp://localhost",
    ] {
        let error = invoke(
            &state,
            "connect",
            json!({"reservation_id":"none","endpoint":endpoint}),
            None,
        )
        .unwrap_err();
        assert_eq!(error.code, "invalid-arguments");
    }
    assert!(!state.0.exists());
}

#[test]
fn legacy_fixture_cli_shapes_and_reservation_visibility() {
    let root = tempfile::tempdir().unwrap();
    let state = State(root.path().to_owned(), None);
    let owner = fixture("caller");
    let target = fixture("target");
    assert_eq!(
        invoke(&state, "installed", json!({}), Some(owner)).unwrap(),
        Value::Null
    );
    assert_eq!(
        invoke(&state, "health", json!({}), Some(owner)).unwrap()["data"]["status"],
        "not_installed"
    );
    let binary = fake_binary(root.path());
    pin(&state, &binary, fixture("version"));
    assert_eq!(
        invoke(&state, "installed", json!({}), Some(owner)).unwrap()["browsers_installed"],
        false
    );
    invoke(
        &state,
        "prepare_profile",
        json!({"name":fixture("profile")}),
        Some(owner),
    )
    .unwrap();
    let lease = invoke(
        &state,
        "reserve",
        json!({"label":fixture("label"),"profile":fixture("profile")}),
        Some(owner),
    )
    .unwrap();
    let id = lease["id"].as_str().unwrap();
    let cdp = invoke(&state, "reserve", json!({"label":"other"}), Some(owner)).unwrap();
    let cdp_id = &cdp["id"];
    let list = |caller| {
        invoke(
            &state,
            "reservations",
            json!({"label":fixture("label")}),
            Some(caller),
        )
        .unwrap()[0]
            .clone()
    };
    assert_eq!(list(owner)["id"], id);
    assert_eq!(list(target)["id"], Value::Null);
    invoke(
        &state,
        "share",
        json!({"reservation_id":id,"session_id":target}),
        Some(owner),
    )
    .unwrap();
    assert_eq!(list(target)["id"], id);
    invoke(
        &state,
        "unshare",
        json!({"reservation_id":id,"session_id":target}),
        Some(owner),
    )
    .unwrap();
    assert_eq!(list(target)["id"], Value::Null);
    invoke(
        &state,
        "hand_over",
        json!({"reservation_id":id,"session_id":format!("vis_session_id#{target}")}),
        Some(owner),
    )
    .unwrap();
    assert_eq!(list(target)["id"], id);
    assert_eq!(list(owner)["id"], Value::Null);
    let picture = root.path().join("test-screen.png");
    for (tool, action, args) in [
        (
            "connect",
            "open",
            json!({"reservation_id":cdp_id,"endpoint":fixture("endpoint")}),
        ),
        (
            "open",
            "open",
            json!({"reservation_id":id,"url":fixture("url")}),
        ),
        (
            "snapshot",
            "snapshot",
            json!({"reservation_id":id,"selector":"#main","depth":2}),
        ),
        (
            "command",
            "get",
            json!({"reservation_id":id,"arguments":["get","title"]}),
        ),
        (
            "evaluate",
            "eval-js",
            json!({"reservation_id":id,"javascript":fixture("script"),"args":["a\nb"]}),
        ),
        (
            "sci",
            "eval-sci",
            json!({"reservation_id":id,"code":"(+ 20 22)"}),
        ),
        (
            "screenshot",
            "screenshot",
            json!({"reservation_id":id,"path":picture,"full_page":false}),
        ),
        ("health", "health", json!({"reservation_id":id})),
        (
            "cancel",
            "cancel",
            json!({"reservation_id":id,"command_id":"known-1"}),
        ),
        ("logs", "logs", json!({"reservation_id":id})),
    ] {
        let result = invoke(&state, tool, args, Some(target)).unwrap();
        assert_eq!(result["action"], action);
        assert_eq!(result["data"], FIXTURE["native_response"]);
        assert_eq!(result["warnings"], fixture("warnings"));
    }
    let log = fs::read_to_string(root.path().join("argv.jsonl")).unwrap();
    let calls: Vec<Value> = log
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect();
    let flags = |index: usize| calls[index][0].as_array().unwrap();
    assert!(
        flags(0)
            .windows(2)
            .any(|p| p == ["--cdp", fixture("endpoint")])
    );
    assert!(flags(1).ends_with(&[
        json!("open"),
        json!(fixture("url")),
        json!("--load-timeout"),
        json!("60000")
    ]));
    assert!(flags(2).ends_with(&[
        json!("snapshot"),
        json!("-c"),
        json!("-i"),
        json!("-s"),
        json!("#main"),
        json!("-d"),
        json!("2")
    ]));
    assert!(flags(4).ends_with(&[json!("eval-js"), json!("--stdin")]));
    assert_eq!(
        calls[4][1],
        format!("({}\n)(...[\"a\\nb\"])", fixture("script"))
    );
    assert_eq!(calls[5][1], "(+ 20 22)");
    assert!(flags(6).ends_with(&[
        json!("screenshot"),
        json!(picture),
        json!("-a"),
        json!("--viewport")
    ]));
    fs::write(root.path().join("fail"), "").unwrap();
    let error = invoke(
        &state,
        "release",
        json!({"reservation_id":id}),
        Some(target),
    )
    .unwrap_err();
    assert_eq!(error.code, "fixture-error");
    assert_eq!(error.hint.as_deref(), Some("check fixture"));
    assert_eq!(list(target)["id"], id);
    fs::remove_file(root.path().join("fail")).unwrap();
    // Seen in an end-to-end run: the private home had no browser yet, and
    // Playwright told the model to run Maven.
    fs::write(root.path().join("missing-browser"), "").unwrap();
    let error = invoke(
        &state,
        "open",
        json!({"reservation_id":id,"url":fixture("url")}),
        Some(target),
    )
    .unwrap_err();
    assert_eq!(
        error.hint.as_deref(),
        Some("Run spel.install() once, then retry")
    );
    assert!(
        error.message.contains("Chromium is not installed"),
        "{}",
        error.message
    );
    assert!(!error.message.contains("mvn"), "{}", error.message);
    fs::remove_file(root.path().join("missing-browser")).unwrap();
    // Seen on Ubuntu 24.04 arm64: Chromium exited at once without libatk,
    // and Spel told the model to re-open the page.
    fs::write(root.path().join("missing-library"), "").unwrap();
    let error = invoke(
        &state,
        "open",
        json!({"reservation_id":id,"url":fixture("url")}),
        Some(target),
    )
    .unwrap_err();
    assert!(
        error
            .message
            .contains("system library libatk-1.0.so.0 is missing"),
        "{}",
        error.message
    );
    assert!(
        error
            .hint
            .as_deref()
            .is_some_and(|hint| hint.contains("spel install --with-deps chromium")),
        "{:?}",
        error.hint
    );
    fs::remove_file(root.path().join("missing-library")).unwrap();
    for session in [json!(id), cdp_id.clone()] {
        assert_eq!(
            invoke(
                &state,
                "release",
                json!({"reservation_id":session}),
                Some(target)
            )
            .unwrap()["action"],
            "close"
        );
    }
    assert_eq!(
        invoke(&state, "reservations", json!({}), Some(target)).unwrap(),
        json!([])
    );
}

#[test]
fn issue_210_fake_host_recovers_owned_reservation_and_replays_batch() {
    let root = tempfile::tempdir().unwrap();
    let binary = fake_binary(root.path());
    let ext = extension(None);
    let declaration = manifest::declaration(&ext, metadata().unwrap()).unwrap();
    tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(with_worker(ext,Duration::from_secs(8),async move |mut host| {
        host.hello().await.unwrap();
        let bound = host.bind(declaration).await.unwrap();
        assert_eq!(bound["bound"].as_array().unwrap().len(),23);
        assert!(bound["bound"].as_array().unwrap().contains(&json!("spel.batch")));
        assert_eq!(bound["prompt"],include_str!("prompt.txt"));
        let caller = fixture("caller");
        let installed = call_host(&mut host,&binary,"installed",json!({}),caller).await;
        assert_eq!(installed["browsers_installed"], true);
        assert_eq!(installed["executable"], binary.to_str().unwrap());
        let setup = call_host(&mut host,&binary,"install",json!({}),caller).await;
        assert_eq!(setup["browsers_installed"], true);
        assert!(binary.with_file_name("browser-installed").is_file());
        let spec = call_host(&mut host,&binary,"spec",json!({"name":"spel.snapshot"}),caller).await;
        assert_eq!(spec["name"],"spel.snapshot");
        let reserve = call_host(&mut host,&binary,"reserve",json!({"label":fixture("label")}),caller).await;
        let rows = call_host(&mut host,&binary,"reservations",json!({}),caller).await;
        assert_eq!(rows[0]["owner_session_id"],caller);
        assert_eq!(rows[0]["id"],reserve["id"]);
        let logs = call_host(&mut host,&binary,"logs",json!({"reservation_id":rows[0]["id"]}),caller).await;
        assert_eq!(logs["data"], FIXTURE["native_response"]);
        let batch = call_host(&mut host,&binary,"batch",json!({"reservation_id":reserve["id"],"steps":FIXTURE["steps"]}),caller).await;
        assert_eq!(batch["session"],reserve["name"]);
        assert_eq!(batch["warnings"],fixture("warnings"));
        assert_eq!(batch["data"]["output"],json!([{"id":null,"log":"start"},{"id":"title","value":FIXTURE["native_response"]["result"]}]));
        host.stop().await.unwrap();
    })).unwrap();
}

#[test]
#[ignore = "requires official Spel CLI and installed Chromium"]
fn native_chromium_dom_roundtrip() {
    let root = tempfile::tempdir().unwrap();
    let state = State(root.path().to_owned(), None);
    let binary = std::env::var_os("SPEL_TEST_BINARY").expect("set SPEL_TEST_BINARY");
    let binary = Path::new(&binary);
    let output = cli::execute(binary, &cli::words(&["version"]), None, 10.0).unwrap();
    let version = output.text.trim().strip_prefix("spel ").unwrap();
    pin(&state, binary, version);
    let reserve = invoke(&state, "reserve", json!({}), None).unwrap();
    let id = &reserve["id"];
    let exercise = || -> Result<Value> {
        invoke(
            &state,
            "open",
            json!({"reservation_id":id,"url":"data:text/html,<title>Rust Spel test</title><label>Name<input id=name></label>"}),
            None,
        )?;
        let snapshot = invoke(&state, "snapshot", json!({"reservation_id":id}), None)?;
        assert!(
            snapshot["data"]["snapshot"]
                .as_str()
                .unwrap()
                .contains("Name")
        );
        invoke(
            &state,
            "command",
            json!({"reservation_id":id,"arguments":["fill","#name","Ada"]}),
            None,
        )?;
        invoke(
            &state,
            "evaluate",
            json!({"reservation_id":id,"javascript":"document.querySelector('#name').value"}),
            None,
        )
    };
    let outcome = std::panic::catch_unwind(exercise);
    let released = invoke(&state, "release", json!({"reservation_id":id}), None);
    assert_eq!(outcome.unwrap().unwrap()["data"]["result"], "Ada");
    assert!(released.is_ok(), "{released:?}");
}

#[test]
fn batch_masks_secrets_and_pause_stops_without_a_native_call() {
    let root = tempfile::tempdir().unwrap();
    let state = State(root.path().to_owned(), None);
    let binary = fake_binary(root.path());
    pin(&state, &binary, fixture("version"));
    let ext = extension(Some(state));
    let declaration = manifest::declaration(&ext, metadata().unwrap()).unwrap();
    tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(with_worker(ext,Duration::from_secs(8),async move |mut host| {
        host.hello().await.unwrap();
        host.bind(declaration).await.unwrap();
        let reserve = call_host(&mut host,&binary,"reserve",json!({}),fixture("caller")).await;
        let id = host.call("private-batch","spel.batch",json!({"reservation_id":reserve["id"],"steps":[["pause","Ready?","--timeout","2"],["fill","#secret","${PASSWORD}"]],"secrets":{"PASSWORD":"Synthetic password"}})).await.unwrap();
        let mut operations = Vec::new();
        loop {
            let event = host.receive_control().await.unwrap();
            if event["id"] == id && event.get("value").is_some() {
                assert_eq!(event["value"]["data"]["results"][1]["cmd"][2],"${PASSWORD}");
                assert_eq!(event["value"]["data"]["results"][1]["data"]["result"],"${PASSWORD}");
                assert!(!event.to_string().contains("test-only-plaintext"));
                break;
            }
            let payload = &event["payload"];
            let service = event["service"].as_str().unwrap();
            let value = match service {
                "activity-publish" => {
                    assert!(!payload.to_string().contains("test-only-plaintext")); json!(true)
                }
                "ask-form" if payload["title"] == "Browser step secrets" => {
                    operations.push("password");
                    assert_eq!(payload["nodes"][0]["type"],"password");
                    json!({"is_submitted":true,"request_id":"form","reason":"submitted","values":{"PASSWORD":"vis-secret:fake"}})
                }
                "ask-form" => {
                    operations.push("pause");
                    assert_eq!(payload["submit_label"],"Continue");
                    assert_eq!(payload["cancel_label"],"Stop");
                    assert_eq!(payload["timeout_ms"],2000);
                    json!({"is_submitted":true,"request_id":"pause","reason":"submitted"})
                }
                "secret-reveal" => {
                    operations.push("reveal"); assert_eq!(payload,"vis-secret:fake"); json!("test-only-plaintext")
                }
                "host-exec" => fake_exec(&event, &binary),
                "secret-forget" => {
                    operations.push("forget"); assert_eq!(payload,"vis-secret:fake"); json!(true)
                }
                _ => panic!("unexpected host service {service}"),
            };
            host.answer(&event,value).await.unwrap();
        }
        assert_eq!(operations,["password","reveal","forget","pause"]);
        let stop = host.call("stop-batch","spel.batch",json!({"reservation_id":reserve["id"],"steps":[["pause","Stop now"],["get","title"]]})).await.unwrap();
        loop {
            let event = host.receive_control().await.unwrap();
            if event["id"] == stop && event.get("error").is_some() {
                assert!(event["error"]["message"].as_str().unwrap().contains("got no Continue"));
                break;
            }
            let reply = match event["service"].as_str().unwrap() {
                "activity-publish" => json!(true),
                "ask-form" => json!({"is_submitted":false,"request_id":"stopped","reason":"cancelled"}),
                service => panic!("unexpected host service {service}"),
            };
            host.answer(&event,reply).await.unwrap();
        }
        host.stop().await.unwrap();
    })).unwrap();
    assert_eq!(
        fs::read_to_string(root.path().join("argv.jsonl"))
            .unwrap()
            .lines()
            .count(),
        1
    );
}

#[test]
fn subprocess_timeout_and_output_limit_do_not_retry() {
    let root = tempfile::tempdir().unwrap();
    let binary = root.path().join("fake");
    let marker = root.path().join("calls");
    fs::write(
        &binary,
        r#"#!/usr/bin/env python3
import pathlib, sys, time
with (pathlib.Path(__file__).parent / 'calls').open('a') as calls:
    calls.write('ran\n')
if sys.argv[1] == 'wait':
    time.sleep(20)
else:
    sys.stdout.write('a' * (4 * 1024 * 1024 + 1))
"#,
    )
    .unwrap();
    fs::set_permissions(&binary, fs::Permissions::from_mode(0o700)).unwrap();
    let wait = cli::execute(&binary, &cli::words(&["wait"]), None, 1.0)
        .err()
        .unwrap();
    assert!(wait.message.contains("timed out; not retried"));
    let large = cli::execute(&binary, &cli::words(&["large"]), None, 5.0)
        .err()
        .unwrap();
    assert!(large.message.contains("exceeded 4 MiB"));
    assert_eq!(fs::read_to_string(marker).unwrap(), "ran\nran\n");
}

#[test]
fn reviewed_host_spel_wins_over_the_managed_pin() {
    let root = tempfile::tempdir().unwrap();
    let host = fake_binary(root.path());
    let state = State(root.path().to_owned(), Some(host.clone()));
    pin(&state, Path::new("/not-reviewed"), "0.9.33");
    let installed = invoke(&state, "installed", json!({}), None).unwrap();
    assert_eq!(installed["executable"], host.to_str().unwrap());
    assert_eq!(installed["version"], "0.9.61");
    let reservation = invoke(&state, "reserve", json!({}), None).unwrap();
    let id = reservation["id"].as_str().unwrap();
    assert_eq!(state.reservation(id).unwrap().executable, host);
    let changed = State(state.0.clone(), Some(root.path().join("different")));
    assert!(changed.reservation(id).is_err());
    let error = invoke(&state, "install", json!({"version":"0.9.33"}), None).unwrap_err();
    assert!(error.message.contains("reviewed Spel CLI version"));
    assert!(!host.with_file_name("browser-installed").exists());
}

#[test]
fn spel_older_than_0_9_61_is_refused_with_its_version() {
    let root = tempfile::tempdir().unwrap();
    let host = fake_binary(root.path());
    fs::write(root.path().join("version"), "0.9.60").unwrap();
    let state = State(root.path().to_owned(), Some(host));
    for method in ["installed", "install", "health"] {
        let error = invoke(&state, method, json!({}), None).unwrap_err();
        assert!(error.message.contains("Spel 0.9.60"), "{}", error.message);
        assert!(
            error.message.contains("0.9.61 or newer"),
            "{}",
            error.message
        );
        assert!(
            error.message.contains("reinstall vis-spel"),
            "{}",
            error.message
        );
    }
}

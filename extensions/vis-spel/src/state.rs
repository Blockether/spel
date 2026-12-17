use crate::{Fault, Result, cli, install};
use rusqlite::{Connection, OptionalExtension, Row, Transaction, TransactionBehavior, params};
use serde::Serialize;
use serde_json::{Value, json};
use std::{
    fs,
    path::{Path, PathBuf},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use uuid::Uuid;

#[derive(Clone)]
pub struct State(pub PathBuf, pub Option<PathBuf>);

#[derive(Serialize)]
pub struct Installation {
    pub version: String,
    pub executable: PathBuf,
    pub browsers_installed: bool,
}

pub struct Reservation {
    pub id: String,
    pub name: String,
    pub label: String,
    pub executable: PathBuf,
    pub browser: String,
    pub headed: bool,
    pub cdp: Option<String>,
    pub started: bool,
    pub profile: Option<PathBuf>,
    pub undetected: bool,
    pub channel: Option<String>,
    pub owner_session_id: Option<String>,
    pub created_at: Option<i64>,
    pub version: Option<String>,
}

impl Reservation {
    fn row(row: &Row<'_>) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            name: row.get("name")?,
            label: row.get("label")?,
            executable: PathBuf::from(row.get::<_, String>("executable")?),
            browser: row.get("browser")?,
            headed: row.get("headed")?,
            cdp: row.get("cdp")?,
            started: row.get("started")?,
            profile: row.get::<_, Option<String>>("profile")?.map(PathBuf::from),
            undetected: row.get("undetected")?,
            channel: row.get("channel")?,
            owner_session_id: row.get("owner_session_id")?,
            created_at: row.get("created_at")?,
            version: row.get("version")?,
        })
    }

    pub fn public(&self) -> Value {
        json!({"id": self.id, "name": self.name, "label": self.label})
    }

    pub fn version_at_least(&self, minimum: [u64; 3]) -> bool {
        self.version
            .as_deref()
            .and_then(install::version)
            .is_some_and(|version| version >= minimum)
    }

    fn profile_name(&self) -> Option<&str> {
        self.profile.as_deref()?.file_name()?.to_str()
    }

    fn status(&self) -> (&'static str, Option<&'static str>) {
        if !self.started {
            return ("reserved", None);
        }
        let flags = cli::words(&["--session", &self.name, "--json", "health"]);
        if let Ok(output) = cli::execute(&self.executable, &flags, None, 8.0)
            && let Ok(report) = serde_json::from_str::<Value>(&output.text)
        {
            if matches!(
                report["status"].as_str(),
                Some("down" | "stale" | "stopped")
            ) {
                return (
                    "stopped",
                    report["last_exit"]
                        .as_str()
                        .filter(|s| s.starts_with("session idle timeout"))
                        .map(|_| "idle_timeout"),
                );
            }
            if let Some(connected) = report["browser"]["connected"].as_bool() {
                return (if connected { "running" } else { "stopped" }, None);
            }
        }
        ("unknown", None)
    }
}

/// Java and Chromium refuse Windows verbatim paths, so drop the `\\?\` prefix.
fn plain(path: PathBuf) -> PathBuf {
    #[cfg(windows)]
    if let Some(text) = path.to_str() {
        if let Some(share) = text.strip_prefix(r"\\?\UNC\") {
            return PathBuf::from(format!(r"\\{share}"));
        }
        if let Some(local) = text.strip_prefix(r"\\?\") {
            return PathBuf::from(local);
        }
    }
    path
}

pub fn private_dir(path: &Path) -> std::io::Result<()> {
    let mut builder = fs::DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.create(path)
}

impl State {
    pub fn db<T>(&self, run: impl FnOnce(&Transaction<'_>) -> Result<T>) -> Result<T> {
        private_dir(&self.0)?;
        let mut connection = Connection::open(self.0.join("sessions.sqlite3"))?;
        connection.busy_timeout(Duration::from_secs(10))?;
        let db = connection.transaction_with_behavior(TransactionBehavior::Immediate)?;
        db.execute_batch("CREATE TABLE IF NOT EXISTS installation (singleton INTEGER PRIMARY KEY CHECK(singleton=1), version TEXT NOT NULL, executable TEXT NOT NULL, browsers INTEGER NOT NULL);
            CREATE TABLE IF NOT EXISTS reservations (id TEXT PRIMARY KEY, name TEXT UNIQUE NOT NULL, label TEXT UNIQUE NOT NULL, executable TEXT NOT NULL, browser TEXT NOT NULL, headed INTEGER NOT NULL, cdp TEXT, started INTEGER NOT NULL DEFAULT 0, profile TEXT);")?;
        let columns = db
            .prepare("PRAGMA table_info(reservations)")?
            .query_map([], |row| row.get::<_, String>(1))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        // Older state named these columns owner and created (Unix seconds).
        if columns.iter().any(|column| column == "owner") {
            db.execute_batch("ALTER TABLE reservations RENAME COLUMN owner TO owner_session_id;")?;
        }
        if columns.iter().any(|column| column == "created") {
            db.execute_batch("ALTER TABLE reservations RENAME COLUMN created TO created_at;
                UPDATE reservations SET created_at = created_at * 1000 WHERE created_at IS NOT NULL;")?;
        }
        let columns = db
            .prepare("PRAGMA table_info(reservations)")?
            .query_map([], |row| row.get::<_, String>(1))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        for (name, kind) in [
            ("profile", "TEXT"),
            ("undetected", "INTEGER NOT NULL DEFAULT 0"),
            ("channel", "TEXT"),
            ("owner_session_id", "TEXT"),
            ("created_at", "INTEGER"),
            ("version", "TEXT"),
        ] {
            if !columns.iter().any(|column| column == name) {
                db.execute_batch(&format!(
                    "ALTER TABLE reservations ADD COLUMN {name} {kind}"
                ))?;
            }
        }
        let legacy_shares = db
            .prepare("PRAGMA table_info(shares)")?
            .query_map([], |row| row.get::<_, String>(1))?
            .collect::<rusqlite::Result<Vec<_>>>()?
            .iter()
            .any(|column| column == "reservation");
        if legacy_shares {
            db.execute_batch(
                "ALTER TABLE shares RENAME COLUMN reservation TO reservation_id;
                ALTER TABLE shares RENAME COLUMN session TO session_id;",
            )?;
        }
        db.execute_batch("CREATE UNIQUE INDEX IF NOT EXISTS reservations_profile ON reservations(profile) WHERE profile IS NOT NULL;
            CREATE TABLE IF NOT EXISTS shares (reservation_id TEXT NOT NULL, session_id TEXT NOT NULL, PRIMARY KEY (reservation_id, session_id));
            DELETE FROM shares WHERE reservation_id NOT IN (SELECT id FROM reservations);")?;
        let value = run(&db)?;
        db.commit()?;
        Ok(value)
    }

    pub fn installation(&self, check: bool) -> Result<Option<Installation>> {
        if let Some(executable) = &self.1 {
            let output = cli::execute(executable, &cli::words(&["version"]), None, 10.0)?;
            let version = output
                .text
                .trim()
                .strip_prefix("spel ")
                .filter(|text| output.code == 0 && install::version(text).is_some())
                .ok_or_else(|| {
                    Fault::spel("The reviewed executable did not report a Spel version.")
                })?;
            if install::version(version).is_some_and(|v| v < install::MIN_VERSION) {
                return Err(Fault::spel(format!(
                    "vis-spel needs Spel 0.9.61 or newer; the reviewed executable is Spel {version}. Update the Spel CLI outside Vis (https://github.com/Blockether/spel/releases), then reinstall vis-spel so Vis reviews the new binary."
                )));
            }
            return Ok(Some(Installation {
                version: version.into(),
                executable: executable.clone(),
                browsers_installed: check
                    && install::chromium_installed(executable)?.unwrap_or(false),
            }));
        }
        #[cfg(not(test))]
        return Ok(None);
        #[cfg(test)]
        self.db(|db| {
            Ok(db
                .query_row("SELECT * FROM installation WHERE singleton=1", [], |row| {
                    Ok(Installation {
                        version: row.get("version")?,
                        executable: PathBuf::from(row.get::<_, String>("executable")?),
                        browsers_installed: row.get("browsers")?,
                    })
                })
                .optional()?
                .filter(|row| row.executable.is_file()))
        })
    }

    fn profile(&self, name: &str) -> Result<PathBuf> {
        if !valid_label(name) {
            return Err(Fault::argument(
                "profile name must be 1–80 letters, digits, underscores or hyphens",
            ));
        }
        private_dir(&self.0)?;
        let root = plain(self.0.canonicalize()?).join("profiles");
        let path = root.join(name);
        for dir in [&root, &path] {
            match dir.symlink_metadata() {
                Ok(metadata) if !metadata.is_dir() => {
                    return Err(Fault::spel(format!(
                        "Managed profile path {dir:?} is not an ordinary directory. Use a private directory; profiles accept directories, not links."
                    )));
                }
                #[cfg(unix)]
                Ok(metadata)
                    if std::os::unix::fs::PermissionsExt::mode(&metadata.permissions()) & 0o077
                        != 0 =>
                {
                    return Err(Fault::spel(format!(
                        "Managed profile directory {dir:?} is not private. Set its mode to 0700."
                    )));
                }
                Ok(_) => (),
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => (),
                Err(error) => return Err(error.into()),
            }
        }
        Ok(path)
    }

    pub fn prepare_profile(&self, name: &str) -> Result<Value> {
        private_dir(&self.profile(name)?)?;
        Ok(json!({"name":name,"path":self.profile(name)?}))
    }

    pub fn reserve(&self, args: &Value, owner: Option<&str>) -> Result<Value> {
        let label = args["label"].as_str();
        let browser = args["browser"].as_str().unwrap_or("chromium");
        let headed = args["headed"].as_bool().unwrap_or(false);
        let profile_name = args["profile"].as_str();
        let undetected = args["undetected"].as_bool().unwrap_or(false);
        let channel = args["channel"].as_str();
        if !matches!(browser, "chromium" | "firefox" | "webkit" | "lightpanda") {
            return Err(Fault::argument(
                "browser must be chromium, firefox, webkit or lightpanda",
            ));
        }
        if browser == "lightpanda" && headed {
            return Err(Fault::argument("Lightpanda is headless; omit headed=True"));
        }
        if label.is_some_and(|label| !valid_label(label) || label == "default") {
            return Err(Fault::argument(
                "label must be 1–80 letters, digits, underscores or hyphens; not default",
            ));
        }
        let profile = profile_name.map(|name| self.profile(name)).transpose()?;
        if let Some(path) = &profile {
            if browser != "chromium" {
                return Err(Fault::argument(
                    "Persistent profiles require Chromium. Use browser='chromium' or omit profile.",
                ));
            }
            if !path.is_dir() {
                return Err(Fault::argument(
                    "Call spel.prepare_profile(name) before reserving it",
                ));
            }
        }
        if undetected && browser != "chromium" {
            return Err(Fault::argument(
                "undetected=True requires Chromium. Use browser='chromium' or omit undetected.",
            ));
        }
        if let Some(channel) = channel {
            const CHANNELS: &[&str] = &[
                "chrome",
                "chrome-beta",
                "chrome-dev",
                "chrome-canary",
                "msedge",
                "msedge-beta",
                "msedge-dev",
                "msedge-canary",
            ];
            if browser != "chromium" {
                return Err(Fault::argument(
                    "A browser channel requires Chromium. Use browser='chromium' or omit channel.",
                ));
            }
            if !CHANNELS.contains(&channel) {
                return Err(Fault::argument(format!(
                    "channel must be one of {}",
                    CHANNELS.join(", ")
                )));
            }
        }
        let installation = self.installation(false)?.ok_or_else(|| {
            Fault::spel("Spel is not installed. Call spel.install explicitly first.")
        })?;
        let version = install::version(&installation.version)
            .ok_or_else(|| Fault::spel("Invalid installed Spel version"))?;
        for (required, minimum, message) in [
            (
                profile.is_some(),
                [0, 9, 40],
                "Managed profiles require Spel 0.9.40 or newer for graceful close. Install that release and reserve a new session.",
            ),
            (
                browser == "lightpanda",
                [0, 9, 41],
                "Lightpanda requires Spel 0.9.41 or newer. Install a supported release with spel.install.",
            ),
            (
                undetected,
                [0, 9, 47],
                "undetected=True requires Spel 0.9.47 or newer. Install a supported release with spel.install.",
            ),
        ] {
            if required && version < minimum {
                return Err(Fault::spel(message));
            }
        }
        let id = Uuid::new_v4().simple().to_string();
        let created_at = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as i64;
        let name = format!("agent-{}-{}", created_at / 1000, &id[..12]);
        let label = label.unwrap_or(&name);
        self.db(|db| {
            let conflict = db.query_row("SELECT * FROM reservations WHERE label=?1 OR profile=?2 ORDER BY label=?1 DESC LIMIT 1", params![label, profile.as_deref().and_then(Path::to_str)], Reservation::row).optional()?;
            if let Some(row) = conflict {
                let what = if row.label == label { format!("Label '{label}'") } else { format!("Profile '{}'", profile_name.unwrap_or_default()) };
                return Err(conflict_error(db, &row, &what, owner)?);
            }
            db.execute("INSERT INTO reservations (id,name,label,executable,browser,headed,profile,undetected,channel,owner_session_id,created_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                params![id,name,label,installation.executable.to_str(),browser,headed,profile.as_deref().and_then(Path::to_str),undetected,channel,owner,created_at,installation.version])?;
            Ok(json!({"id":id,"name":name,"label":label}))
        })
    }

    pub fn reservation(&self, id: &str) -> Result<Reservation> {
        let row = self.db(|db| reservation(db, id))?;
        if !self.approved(&row) {
            return Err(Fault::spel(
                "The reservation pins a different Spel executable. Use a new reservation.",
            ));
        }
        Ok(row)
    }

    pub fn transfer(&self, id: &str, target: &str, action: &str) -> Result<Value> {
        let target = target.strip_prefix("vis_session_id#").unwrap_or(target);
        if Uuid::parse_str(target)
            .ok()
            .is_none_or(|id| id.hyphenated().to_string() != target)
        {
            return Err(Fault::argument(
                "session_id must be a Vis session id or a vis_session_id#<uuid> marker",
            ));
        }
        self.db(|db| {
            let row = reservation(db, id)?;
            if action == "hand_over" {
                db.execute(
                    "UPDATE reservations SET owner_session_id=? WHERE id=?",
                    params![target, id],
                )?;
            }
            if action == "share" {
                if row.owner_session_id.as_deref() != Some(target) {
                    db.execute(
                        "INSERT OR IGNORE INTO shares VALUES (?, ?)",
                        params![id, target],
                    )?;
                }
            } else {
                db.execute(
                    "DELETE FROM shares WHERE reservation_id=? AND session_id=?",
                    params![id, target],
                )?;
            }
            Ok(row.public())
        })
    }

    fn approved(&self, row: &Reservation) -> bool {
        self.1
            .as_ref()
            .is_none_or(|approved| *approved == row.executable)
    }

    pub fn list(&self, args: &Value, caller: Option<&str>, readiness: bool) -> Result<Value> {
        let profile = args["profile"]
            .as_str()
            .map(|name| self.profile(name))
            .transpose()?;
        let rows = self.db(|db| {
            let mut query = db.prepare("SELECT * FROM reservations WHERE (?1 IS NULL OR label=?1) AND (?2 IS NULL OR profile=?2) ORDER BY label")?;
            query.query_map(params![args["label"].as_str(), profile.as_deref().and_then(Path::to_str)], Reservation::row)?
                .map(|row| { let row = row?; let shared = shares(db, &row.id)?; Ok((row, shared)) }).collect::<Result<Vec<_>>>()
        })?;
        Ok(Value::Array(rows.into_iter().map(|(row, shared)| {
            let (status, reason) = if self.approved(&row) { row.status() } else { ("stopped", Some("Spel executable changed")) };
            if readiness {
                return json!({"label":row.label,"browser":row.browser,"profile":row.profile_name(),"status":status,"stop_reason":reason,
                    "headed":row.headed,"cdp":row.cdp.is_some(),"channel":row.channel,"undetected":row.undetected});
            }
            let show_id = caller.is_some_and(|id| row.owner_session_id.as_deref().is_none_or(|owner| owner == id) || shared.iter().any(|other| other == id));
            json!({"label":row.label,"browser":row.browser,"profile":row.profile_name(),"status":status,"stop_reason":reason,
                "created_at":row.created_at,"owner_session_id":row.owner_session_id,"is_owned":caller.is_some() && caller == row.owner_session_id.as_deref(),"shared_session_ids":shared,"id":show_id.then_some(row.id)})
        }).collect()))
    }
}

fn valid_label(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 80
        && name.as_bytes()[0].is_ascii_alphanumeric()
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}

fn reservation(db: &Transaction<'_>, id: &str) -> Result<Reservation> {
    if id.len() != 32
        || !id
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
    {
        return Err(Fault::argument(
            "Use the id returned by spel.reserve, not a native session name",
        ));
    }
    db.query_row("SELECT * FROM reservations WHERE id=?", [id], Reservation::row).optional()?.ok_or_else(|| Fault::spel("Unknown or released reservation; no browser was touched. Check spel.reservations() or call spel.reserve()."))
}

fn shares(db: &Transaction<'_>, id: &str) -> Result<Vec<String>> {
    Ok(db
        .prepare("SELECT session_id FROM shares WHERE reservation_id=? ORDER BY rowid")?
        .query_map([id], |row| row.get(0))?
        .collect::<rusqlite::Result<_>>()?)
}

fn conflict_error(
    db: &Transaction<'_>,
    row: &Reservation,
    what: &str,
    caller: Option<&str>,
) -> Result<Fault> {
    let label = &row.label;
    let id = &row.id;
    let target = caller.unwrap_or("<your session id>");
    let message = if caller.is_some() && row.owner_session_id.as_deref() == caller {
        format!(
            "{what} is already reserved by this session as '{label}', id {id}. Use that id, or release it before you reserve again."
        )
    } else if caller.is_some() && shares(db, id)?.iter().any(|shared| shared == target) {
        format!(
            "{what} is already reserved as '{label}' and shared with this session, id {id}. Use that id; agree with the other sessions who drives the page."
        )
    } else if let Some(owner) = &row.owner_session_id {
        format!(
            "{what} is already reserved as '{label}' by Vis session {owner}. Ask the holder to call spel.share(id, '{target}') to use it together, spel.hand_over(id, '{target}') to give it to this session, or spel.release(id); spel.reservations() then shows the id here. Do not prepare a second profile for the same sign-in."
        )
    } else {
        format!(
            "{what} is already reserved as '{label}' without a recorded owner session. In a Vis session, spel.reservations(label='{label}') shows its id: take it with spel.hand_over(id, '{target}'), or call spel.release(id) when spel.health(id) shows that nothing uses it. Do not prepare a second profile for the same sign-in."
        )
    };
    Ok(Fault::spel(message))
}

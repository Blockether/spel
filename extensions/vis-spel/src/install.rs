use std::{io::Read, path::Path, time::Duration};

use serde_json::{Value, json};
use ureq::Agent;

use crate::{
    Fault, Result, cli,
    state::{Installation, State},
};

const MAX_METADATA: u64 = 1024 * 1024;
// 0.9.61 keeps its files under HOME and TMPDIR, which the jail makes private.
pub const MIN_VERSION: [u64; 3] = [0, 9, 61];
const API: &str = "https://api.github.com/repos/Blockether/spel/releases";
const RELEASE: &str = "https://github.com/Blockether/spel/releases";

pub fn version(text: &str) -> Option<[u64; 3]> {
    let mut parts = text.split('.');
    let mut numbers = [0; 3];
    for number in &mut numbers {
        let part = parts.next()?;
        if !part.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        *number = part.parse().ok()?;
    }
    parts.next().is_none().then_some(numbers)
}

fn agent(timeout: u64) -> Agent {
    Agent::config_builder()
        .https_only(true)
        .timeout_global(Some(Duration::from_secs(timeout)))
        .timeout_connect(Some(Duration::from_secs(30)))
        .timeout_recv_body(Some(Duration::from_secs(30)))
        .user_agent("vis-spel")
        .build()
        .into()
}

fn metadata(path: &str) -> Result<(Value, bool)> {
    read_metadata(&agent(30), &format!("{API}{path}"))
}

fn read_metadata(agent: &Agent, url: &str) -> Result<(Value, bool)> {
    let response = agent
        .get(url)
        .header("Accept", "application/vnd.github+json")
        .call()
        .map_err(Fault::external)?;
    let next = response.headers().get_all("link").iter().any(|link| {
        link.to_str()
            .is_ok_and(|link| link.contains("rel=\"next\""))
    });
    let mut bytes = Vec::new();
    response
        .into_body()
        .into_reader()
        .take(MAX_METADATA + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() as u64 > MAX_METADATA {
        return Err(Fault::spel("Release metadata exceeds 1 MiB"));
    }
    Ok((
        serde_json::from_slice(&bytes).map_err(Fault::external)?,
        next,
    ))
}

pub fn releases(page: u64, per_page: u64) -> Result<Value> {
    if page == 0 {
        return Err(Fault::argument("page must be a positive integer"));
    }
    if !(1..=100).contains(&per_page) {
        return Err(Fault::argument(
            "per_page must be an integer between 1 and 100",
        ));
    }
    let (payload, next) = metadata(&format!("?per_page={per_page}&page={page}"))?;
    release_page(&payload, next, page)
}

fn release_page(payload: &Value, next: bool, page: u64) -> Result<Value> {
    let rows = payload
        .as_array()
        .filter(|rows| rows.iter().all(Value::is_object))
        .ok_or_else(|| Fault::spel("GitHub returned invalid release metadata"))?;
    let releases: Vec<_> = rows.iter().filter_map(|row| {
        let tag = row["tag_name"].as_str()?;
        let text = tag.strip_prefix('v')?;
        (version(text)? >= MIN_VERSION && stable(row)).then(|| json!({"version":text, "url":format!("{RELEASE}/tag/{tag}"), "published_at":row["published_at"].as_str().and_then(epoch_ms)}))
    }).collect();
    Ok(
        json!({"releases":releases,"page":page,"next_page":if next { page.checked_add(1) } else { None }}),
    )
}

/// Unix milliseconds of a GitHub UTC time such as `2025-01-02T03:04:05Z`.
fn epoch_ms(text: &str) -> Option<i64> {
    let bytes = text.as_bytes();
    if bytes.len() != 20
        || &text[4..5] != "-"
        || &text[7..8] != "-"
        || &text[10..11] != "T"
        || &text[13..14] != ":"
        || &text[16..17] != ":"
        || &text[19..] != "Z"
    {
        return None;
    }
    let number = |range: std::ops::Range<usize>| -> Option<i64> {
        let part = &text[range];
        part.bytes()
            .all(|b| b.is_ascii_digit())
            .then(|| part.parse().ok())?
    };
    let (year, month, day) = (number(0..4)?, number(5..7)?, number(8..10)?);
    let (hour, minute, second) = (number(11..13)?, number(14..16)?, number(17..19)?);
    if !(1..=12).contains(&month)
        || !(1..=31).contains(&day)
        || hour > 23
        || minute > 59
        || second > 60
    {
        return None;
    }
    // Days from 1970-01-01 in the proleptic Gregorian calendar (Howard Hinnant).
    let shifted = if month <= 2 { year - 1 } else { year };
    let era = shifted.div_euclid(400);
    let year_of_era = shifted - era * 400;
    let day_of_year = (153 * ((month + 9) % 12) + 2) / 5 + day - 1;
    let day_of_era = year_of_era * 365 + year_of_era / 4 - year_of_era / 100 + day_of_year;
    let days = era * 146_097 + day_of_era - 719_468;
    Some(((days * 24 + hour) * 60 + minute) * 60_000 + second * 1000)
}

fn stable(row: &Value) -> bool {
    !row["draft"].as_bool().unwrap_or(false) && !row["prerelease"].as_bool().unwrap_or(false)
}

pub fn browsers(state: &State, args: &Value) -> Result<Installation> {
    let mut installed = state.installation(false)?.ok_or_else(|| {
        Fault::spel("Install the Spel CLI outside Vis and reinstall vis-spel to review it.")
    })?;
    if args["version"]
        .as_str()
        .is_some_and(|version| version != installed.version)
    {
        return Err(Fault::spel(
            "To change the reviewed Spel CLI version, install it outside Vis and reinstall vis-spel.",
        ));
    }
    if args["browsers"] == true {
        let output = cli::execute(
            &installed.executable,
            &cli::words(&["install", "chromium"]),
            None,
            900.0,
        )?;
        if output.code != 0 {
            return Err(Fault::spel(format!(
                "Spel could not install Chromium: {}\n{}",
                output.text.trim(),
                output.warnings.trim()
            )));
        }
    }
    installed.browsers_installed = chromium_installed(&installed.executable)?.unwrap_or(false);
    Ok(installed)
}

pub fn chromium_installed(binary: &Path) -> Result<Option<bool>> {
    let planned = cli::execute(
        binary,
        &cli::words(&["install", "--dry-run", "--only-shell", "chromium"]),
        None,
        60.0,
    )?;
    if planned.code != 0 {
        return Ok(None);
    }
    let Some(location) = planned.text.lines().find_map(|line| {
        let path = line.trim().strip_prefix("Install location:")?.trim();
        Path::new(path)
            .file_name()?
            .to_str()?
            .starts_with("chromium_headless_shell-")
            .then_some(path)
    }) else {
        return Ok(None);
    };
    let installed = cli::execute(binary, &cli::words(&["install", "--list"]), None, 60.0)?;
    Ok((installed.code == 0).then(|| installed.text.lines().any(|line| line.trim() == location)))
}

#[cfg(test)]
mod tests {
    use super::*;

    use std::io::{self, Write};

    const TAG: &str = "v0.9.61";

    #[test]
    fn fake_github_page_filters_stable_tags_but_keeps_pagination() {
        use std::{io::BufRead, net::TcpListener};
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = server.local_addr().unwrap();
        let thread = std::thread::spawn(move || {
            let (mut client, _) = server.accept().unwrap();
            client
                .set_read_timeout(Some(Duration::from_secs(3)))
                .unwrap();
            let mut reader = io::BufReader::new(&mut client);
            let mut request = String::new();
            reader.read_line(&mut request).unwrap();
            assert!(request.starts_with("GET /releases?page=2 HTTP/1.1"));
            loop {
                let mut header = String::new();
                if reader.read_line(&mut header).unwrap() == 0 || header == "\r\n" {
                    break;
                }
            }
            let body = json!([
                {"tag_name":"vis-spel/v0.4.0"}, {"tag_name":"v0.9.60"}, {"tag_name":"v0.9.63","draft":true},
                {"tag_name":"v0.9.64","prerelease":true},{"tag_name":"v0.9.62","published_at":"2025-01-02T03:04:05Z"}, {"tag_name":TAG}
            ]).to_string();
            write!(client,"HTTP/1.1 200 OK\r\nContent-Length: {}\r\nLink: <https://example.com/>; rel=\"next\"\r\nConnection: close\r\n\r\n{body}",body.len()).unwrap();
        });
        let url = format!("http://{address}/releases?page=2");
        assert!(
            read_metadata(&agent(3), &url).is_err(),
            "production rejects HTTP"
        );
        let local: Agent = Agent::config_builder()
            .proxy(None)
            .timeout_global(Some(Duration::from_secs(3)))
            .build()
            .into();
        let (payload, next) = read_metadata(&local, &url).unwrap();
        let page = release_page(&payload, next, 2).unwrap();
        assert_eq!(page["next_page"], 3);
        assert_eq!(
            page["releases"],
            json!([
                {"version":"0.9.62","published_at":1_735_787_045_000_i64,"url":format!("{RELEASE}/tag/v0.9.62")},
                {"version":"0.9.61","published_at":null,"url":format!("{RELEASE}/tag/{TAG}")}
            ])
        );
        assert_eq!(epoch_ms("1970-01-01T00:00:00Z"), Some(0));
        assert_eq!(epoch_ms("2024-02-29T23:59:59Z"), Some(1_709_251_199_000));
        assert_eq!(epoch_ms("time"), None);
        assert_eq!(release_page(&json!([]), true, 1).unwrap()["next_page"], 2);
        assert!(release_page(&json!([42]), false, 1).is_err());
        assert!(releases(0, 30).is_err());
        assert!(releases(1, 101).is_err());
        thread.join().unwrap();
    }
}

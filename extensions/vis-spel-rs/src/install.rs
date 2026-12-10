use std::{
    fs::{self, File},
    io::{self, Read, Write},
    path::{Path, PathBuf},
    time::Duration,
};

use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use ureq::Agent;

use crate::{
    Fault, Result, cli,
    state::{Installation, State, private_dir},
};

const MAX_BINARY: u64 = 256 * 1024 * 1024;
const MAX_METADATA: u64 = 1024 * 1024;
const MIN_VERSION: [u64; 3] = [0, 9, 33];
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

fn asset_name(os: &str, arch: &str) -> Result<&'static str> {
    match (os, arch) {
        ("linux", "x86_64") => Ok("spel-linux-amd64"),
        ("linux", "aarch64") => Ok("spel-linux-arm64"),
        ("macos", "aarch64") => Ok("spel-macos-arm64"),
        ("windows", "x86_64") => Ok("spel-windows-amd64.exe"),
        _ => Err(Fault::argument(format!(
            "No official Spel binary for {os}/{arch}"
        ))),
    }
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
        (version(text)? >= MIN_VERSION && stable(row)).then(|| json!({"version":text, "url":format!("{RELEASE}/tag/{tag}"), "published_at":row["published_at"]}))
    }).collect();
    Ok(
        json!({"releases":releases,"page":page,"next_page":if next { page.checked_add(1) } else { None }}),
    )
}

fn stable(row: &Value) -> bool {
    !row["draft"].as_bool().unwrap_or(false) && !row["prerelease"].as_bool().unwrap_or(false)
}

struct Asset<'a> {
    url: String,
    digest: &'a str,
    size: u64,
}

fn asset<'a>(release: &'a Value, tag: &str, name: &str) -> Result<Asset<'a>> {
    if release["tag_name"].as_str() != Some(tag) || !stable(release) {
        return Err(Fault::spel(
            "GitHub did not return the requested stable release",
        ));
    }
    let asset = release["assets"]
        .as_array()
        .and_then(|assets| assets.iter().find(|row| row["name"].as_str() == Some(name)));
    let digest = asset
        .and_then(|row| row["digest"].as_str())
        .and_then(|digest| digest.strip_prefix("sha256:"))
        .filter(|text| {
            text.len() == 64
                && text
                    .bytes()
                    .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
        })
        .ok_or_else(|| Fault::spel("Release asset has no SHA-256 digest; installation refused"))?;
    let asset = asset.ok_or_else(|| Fault::spel("Missing release asset"))?;
    let url = format!("{RELEASE}/download/{tag}/{name}");
    if asset["browser_download_url"].as_str() != Some(url.as_str()) {
        return Err(Fault::spel(
            "Release asset URL does not match the official release",
        ));
    }
    let size = asset["size"]
        .as_u64()
        .filter(|size| (1..=MAX_BINARY).contains(size))
        .ok_or_else(|| Fault::spel("Release asset size is invalid"))?;
    Ok(Asset { url, digest, size })
}

fn check(asset: &Asset<'_>, source: impl Read, sink: impl Write) -> Result<()> {
    let mut hash = Sha256::new();
    struct HashWriter<'a, W> {
        hash: &'a mut Sha256,
        out: W,
    }
    impl<W: Write> Write for HashWriter<'_, W> {
        fn write(&mut self, data: &[u8]) -> io::Result<usize> {
            let written = self.out.write(data)?;
            self.hash.update(&data[..written]);
            Ok(written)
        }
        fn flush(&mut self) -> io::Result<()> {
            self.out.flush()
        }
    }
    let size = io::copy(
        &mut source.take(asset.size + 1),
        &mut HashWriter {
            hash: &mut hash,
            out: sink,
        },
    )?;
    if size != asset.size || format!("{:x}", hash.finalize()) != asset.digest {
        return Err(Fault::spel(
            "Release download failed SHA-256 or size verification",
        ));
    }
    Ok(())
}

fn verify_existing(asset: &Asset<'_>, path: &Path) -> Result<()> {
    if !path.symlink_metadata()?.is_file() || check(asset, File::open(path)?, io::sink()).is_err() {
        return Err(Fault::spel(
            "Existing managed binary has a different SHA-256 or size; remove it explicitly before reinstalling",
        ));
    }
    Ok(())
}

fn admit<R: Read>(
    asset: &Asset<'_>,
    destination: &Path,
    download: impl FnOnce() -> Result<R>,
) -> Result<()> {
    match destination.symlink_metadata() {
        Ok(_) => return verify_existing(asset, destination),
        Err(error) if error.kind() == io::ErrorKind::NotFound => (),
        Err(error) => return Err(error.into()),
    }
    let dir = destination
        .parent()
        .ok_or_else(|| Fault::spel("Missing binary parent"))?;
    private_dir(dir)?;
    let mut file = tempfile::NamedTempFile::new_in(dir)?;
    check(asset, download()?, file.as_file_mut())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        file.as_file()
            .set_permissions(fs::Permissions::from_mode(0o755))?;
    }
    file.as_file().sync_all()?;
    match file.persist_noclobber(destination) {
        Ok(_) => Ok(()),
        Err(error) if error.error.kind() == io::ErrorKind::AlreadyExists => {
            verify_existing(asset, destination)
        }
        Err(error) => Err(error.error.into()),
    }
}

fn download(home: &Path, text: &str) -> Result<PathBuf> {
    if version(text)
        .ok_or_else(|| Fault::argument("version must be a stable version such as 0.9.33"))?
        < MIN_VERSION
    {
        return Err(Fault::argument(
            "Spel 0.9.33 or newer is required; the browser bridge is not supported",
        ));
    }
    let name = asset_name(std::env::consts::OS, std::env::consts::ARCH)?;
    let tag = format!("v{text}");
    let (release, _) = metadata(&format!("/tags/{tag}"))?;
    let asset = asset(&release, &tag, name)?;
    let destination = home.join("bin").join(text).join(name);
    admit(&asset, &destination, || {
        let response = agent(180).get(&asset.url).call().map_err(Fault::external)?;
        Ok(response.into_body().into_reader())
    })?;
    Ok(destination)
}

pub fn install(state: &State, version: &str, browsers: bool) -> Result<Installation> {
    if state.1.is_some() {
        return Err(Fault::spel(
            "Install Spel and its browsers outside Vis, then reinstall vis-spel to review the executable.",
        ));
    }
    let binary = download(&state.0, version)?;
    let output = cli::execute(&binary, &cli::words(&["version"]), None, 60.0)?;
    if output.code != 0 || output.text.trim() != format!("spel {version}") {
        return Err(Fault::spel(format!(
            "Downloaded executable did not report Spel {version}. Check spel.releases() for a supported release."
        )));
    }
    if browsers {
        let output = cli::execute(&binary, &cli::words(&["install"]), None, 900.0)?;
        if output.code != 0 {
            let detail = if output.warnings.is_empty() {
                output.text
            } else {
                output.warnings
            };
            return Err(Fault::spel(format!(
                "Playwright browser installation failed (exit {}). Check the setup error before retrying: {detail}",
                output.code
            )));
        }
    }
    state.db(|db| {
        db.execute("INSERT INTO installation VALUES (1, ?, ?, ?) ON CONFLICT(singleton) DO UPDATE SET version=excluded.version, executable=excluded.executable, browsers=excluded.browsers", rusqlite::params![version,binary.to_str(),browsers])?;
        Ok(())
    })?;
    Ok(Installation {
        version: version.into(),
        executable: binary,
        browsers_installed: browsers,
    })
}

pub fn chromium_installed(binary: &Path) -> Result<bool> {
    let output = cli::execute(
        binary,
        &cli::words(&["install", "--dry-run", "--only-shell", "chromium"]),
        None,
        60.0,
    )?;
    if output.code != 0 {
        return Ok(false);
    }
    for path in output
        .text
        .lines()
        .filter_map(|line| line.trim_start().strip_prefix("Install location:"))
    {
        let root = Path::new(path.trim());
        if !root
            .file_name()
            .and_then(|name| name.to_str())
            .is_some_and(|name| name.starts_with("chromium_headless_shell-"))
        {
            continue;
        }
        if fs::read_dir(root)
            .into_iter()
            .flatten()
            .flatten()
            .any(|entry| {
                [
                    "headless_shell",
                    "headless_shell.exe",
                    "chrome-headless-shell",
                    "chrome-headless-shell.exe",
                ]
                .iter()
                .any(|name| {
                    let Ok(metadata) = entry.path().join(name).metadata() else {
                        return false;
                    };
                    #[cfg(unix)]
                    if std::os::unix::fs::PermissionsExt::mode(&metadata.permissions()) & 0o111 == 0
                    {
                        return false;
                    }
                    metadata.is_file()
                })
            })
        {
            return Ok(true);
        }
        return Ok(false);
    }
    Ok(false)
}

#[cfg(test)]
mod tests {
    use super::*;

    const TAG: &str = "v0.9.33";
    const NAME: &str = "spel-macos-arm64";
    const BYTES: &[u8] = b"verified executable";

    fn release() -> Value {
        json!({"tag_name":TAG,"draft":false,"prerelease":false,"assets":[{
            "name":NAME,"digest":format!("sha256:{:x}",Sha256::digest(BYTES)),"size":BYTES.len(),
            "browser_download_url":format!("{RELEASE}/download/{TAG}/{NAME}")
        }]})
    }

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
                {"tag_name":"vis-spel/v0.4.0"}, {"tag_name":"v0.9.32"}, {"tag_name":"v0.9.60","draft":true},
                {"tag_name":"v0.9.62","prerelease":true},{"tag_name":"v0.9.59","published_at":"time"}, {"tag_name":TAG}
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
                {"version":"0.9.59","published_at":"time","url":format!("{RELEASE}/tag/v0.9.59")},
                {"version":"0.9.33","published_at":null,"url":format!("{RELEASE}/tag/{TAG}")}
            ])
        );
        assert_eq!(release_page(&json!([]), true, 1).unwrap()["next_page"], 2);
        assert!(release_page(&json!([42]), false, 1).is_err());
        assert!(releases(0, 30).is_err());
        assert!(releases(1, 101).is_err());
        thread.join().unwrap();
    }

    #[test]
    fn admit_checks_digest_size_and_cache_without_overwrite() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join(NAME);
        let metadata = release();
        let admission = asset(&metadata, TAG, NAME).unwrap();
        assert!(admit(&admission, &path, || Ok(&b"different bytes!!!"[..])).is_err());
        assert!(admit(&admission, &path, || Ok(&b"short"[..])).is_err());
        assert!(!path.exists());
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 0);
        admit(&admission, &path, || Ok(BYTES)).unwrap();
        admit(&admission, &path, || -> Result<&[u8]> {
            panic!("cache re-verification must not download")
        })
        .unwrap();
        assert_eq!(fs::read(&path).unwrap(), BYTES);
        fs::write(&path, b"corrupt").unwrap();
        assert!(
            admit(&admission, &path, || Ok(BYTES))
                .unwrap_err()
                .message
                .contains("remove it explicitly")
        );
        assert_eq!(fs::read(&path).unwrap(), b"corrupt");
    }

    #[test]
    fn metadata_checks_platform_origin_and_bounds() {
        assert_eq!(asset_name("macos", "aarch64").unwrap(), NAME);
        assert!(asset_name("macos", "x86_64").is_err());
        for (key, value) in [
            ("digest", Value::Null),
            ("browser_download_url", json!("http://github.com/download")),
            ("size", json!(0)),
            ("size", json!(MAX_BINARY + 1)),
        ] {
            let mut meta = release();
            meta["assets"][0][key] = value;
            assert!(asset(&meta, TAG, NAME).is_err(), "{key}");
        }
        assert!(asset(&json!([]), TAG, NAME).is_err());
        assert!(asset(&release(), "v0.9.34", NAME).is_err());
    }
}

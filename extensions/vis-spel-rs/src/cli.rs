use std::{
    io::{Read, Write},
    path::Path,
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant},
};

use crate::{Fault, Result};

const MAX_OUTPUT: u64 = 4 * 1024 * 1024;

pub struct Output {
    pub code: i32,
    pub text: String,
    pub warnings: String,
}

pub fn execute(
    binary: &Path,
    args: &[String],
    input: Option<&str>,
    timeout: f64,
) -> Result<Output> {
    let mut out = tempfile::tempfile()?;
    let mut err = tempfile::tempfile()?;
    // Feed stdin from a private file: no writer can hang when the child stops reading.
    let stdin = match input {
        None => Stdio::null(),
        Some(text) => {
            let mut file = tempfile::tempfile()?;
            file.write_all(text.as_bytes())?;
            file.rewind()?;
            Stdio::from(file)
        }
    };
    let mut child = Command::new(binary)
        .args(args)
        .env("SPEL_SESSION_IDLE_TIMEOUT", "900000")
        .stdin(stdin)
        .stdout(out.try_clone()?)
        .stderr(err.try_clone()?)
        .spawn()?;
    let deadline = Instant::now() + Duration::from_secs_f64(timeout);
    let status = loop {
        let check = (|| {
            if out.metadata()?.len() > MAX_OUTPUT || err.metadata()?.len() > MAX_OUTPUT {
                return Err(oversized());
            }
            child.try_wait().map_err(Fault::from)
        })();
        let failure = match check {
            Ok(Some(status)) => break status,
            Ok(None) if Instant::now() < deadline => {
                thread::sleep(Duration::from_millis(10));
                continue;
            }
            Ok(None) => Fault::spel(
                "Spel command timed out; not retried. Inspect health and cancel its in-flight command before continuing.",
            ),
            Err(failure) => failure,
        };
        let _ = child.kill();
        let _ = child.wait();
        return Err(failure);
    };
    Ok(Output {
        code: status.code().unwrap_or(-1),
        text: read_output(&mut out)?,
        warnings: read_output(&mut err)?,
    })
}

use std::io::Seek;

fn oversized() -> Fault {
    Fault::spel(
        "Spel output exceeded 4 MiB. Scope the snapshot or JavaScript result; the command was not retried.",
    )
}

fn read_output(file: &mut std::fs::File) -> Result<String> {
    file.rewind()?;
    let mut bytes = Vec::new();
    file.take(MAX_OUTPUT + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > MAX_OUTPUT {
        return Err(oversized());
    }
    Ok(String::from_utf8_lossy(&bytes).into_owned())
}

pub fn words(args: &[&str]) -> Vec<String> {
    args.iter().map(|arg| (*arg).into()).collect()
}

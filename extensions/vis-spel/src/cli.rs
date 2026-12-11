use std::{
    cell::RefCell,
    path::{Path, PathBuf},
    time::Duration,
};

use tokio::sync::{mpsc, oneshot};
use vis_extension::{CallContext, Error, HostExec};

use crate::{Fault, Result};

pub struct Output {
    pub path: PathBuf,
    pub code: i32,
    pub text: String,
    pub warnings: String,
}

pub struct Request(HostExec, oneshot::Sender<Result<Output>>);

type Sender = mpsc::UnboundedSender<Request>;

thread_local! {
    static HOST: RefCell<Option<Sender>> = const { RefCell::new(None) };
}

// The blocking thread owns the SQLite work; only the async worker owns CallContext.
pub fn with_host<T>(host: Sender, run: impl FnOnce() -> T) -> T {
    struct Reset;
    impl Drop for Reset {
        fn drop(&mut self) {
            HOST.replace(None);
        }
    }
    HOST.replace(Some(host));
    let _reset = Reset;
    run()
}

pub async fn handle(cx: &CallContext, Request(request, reply): Request) {
    let _ = reply.send(host_exec(cx, request).await);
}

async fn host_exec(cx: &CallContext, request: HostExec) -> Result<Output> {
    let result = cx.host_exec(request).await.map_err(|error| match error {
        Error::Remote(fault) => Fault::new(&fault.code, fault.message),
        Error::Cancelled => Fault::new(
            "cancelled",
            "The host cancelled this call; it was not retried.",
        ),
        error => Fault::external(error),
    })?;
    Ok(Output {
        path: result.path,
        code: result.exit_code.unwrap_or(-1),
        text: result.stdout,
        warnings: result.stderr,
    })
}

fn command(args: &[String], input: Option<&str>, timeout: f64) -> HostExec {
    let request = HostExec::new("spel")
        .args(args.iter().cloned())
        .env("SPEL_SESSION_IDLE_TIMEOUT", "900000")
        .timeout(Duration::from_secs_f64(timeout));
    match input {
        Some(text) => request.stdin(text),
        None => request,
    }
}

pub async fn reviewed_path(cx: &CallContext) -> Result<PathBuf> {
    let output = host_exec(cx, command(&words(&["version"]), None, 10.0)).await?;
    if !output.path.is_absolute() || output.code != 0 {
        return Err(Fault::spel(
            "The reviewed Spel executable did not respond to version.",
        ));
    }
    Ok(output.path)
}

pub fn execute(
    binary: &Path,
    args: &[String],
    input: Option<&str>,
    timeout: f64,
) -> Result<Output> {
    crate::check_cancelled()?;
    let host = HOST.with(|host| host.borrow().clone());
    #[cfg(test)]
    if host.is_none() {
        return local::execute(binary, args, input, timeout);
    }
    let host = host.ok_or_else(|| Fault::spel("Spel needs a Vis host call."))?;
    let (reply, result) = oneshot::channel();
    host.send(Request(command(args, input, timeout), reply))
        .map_err(|_| closed())?;
    let output = result.blocking_recv().map_err(|_| closed())??;
    if output.path != binary {
        return Err(Fault::spel(
            "The reservation pins a different Spel executable. Use a new reservation.",
        ));
    }
    Ok(output)
}

fn closed() -> Fault {
    Fault::spel("The Vis host call closed; the Spel command was not retried.")
}

pub fn words(args: &[&str]) -> Vec<String> {
    args.iter().map(|arg| (*arg).into()).collect()
}

#[cfg(test)]
pub mod local {
    use super::{Fault, Output, Result};
    use std::{
        io::{Read, Seek, Write},
        path::Path,
        process::{Command, Stdio},
        thread,
        time::{Duration, Instant},
    };

    const MAX_OUTPUT: u64 = 4 * 1024 * 1024;

    pub(crate) fn execute(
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
            path: binary.to_owned(),
            code: status.code().unwrap_or(-1),
            text: read_output(&mut out)?,
            warnings: read_output(&mut err)?,
        })
    }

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
}

//! Offline import; never move or modify legacy data.
use std::{fs, io, path::Path};

use crate::{Fault, Result, state::State};

pub fn legacy(source: &Path, package_state: &Path) -> Result<()> {
    for path in [source, package_state] {
        if !path.symlink_metadata()?.is_dir() {
            return Err(Fault::argument(format!(
                "Expected a real directory: {path:?}"
            )));
        }
    }
    let target = package_state.join("spel");
    require_absent(&target, "The native Spel state directory already exists")?;
    for sidecar in ["sessions.sqlite3-wal", "sessions.sqlite3-journal"] {
        require_absent(
            &source.join(sidecar),
            "Close the legacy worker and checkpoint SQLite first",
        )?;
    }
    let staging = tempfile::tempdir_in(package_state)?;
    let database = source.join("sessions.sqlite3");
    if !database.symlink_metadata()?.is_file() {
        return Err(Fault::argument(
            "The legacy sessions.sqlite3 must be a regular file.",
        ));
    }
    fs::copy(&database, staging.path().join("sessions.sqlite3"))?;
    let profiles = source.join("profiles");
    match profiles.symlink_metadata() {
        Ok(info) if info.is_dir() => copy_tree(&profiles, &staging.path().join("profiles"))?,
        Err(error) if error.kind() == io::ErrorKind::NotFound => (),
        Ok(_) => {
            return Err(Fault::argument(
                "The legacy profiles path must be a real directory.",
            ));
        }
        Err(error) => return Err(error.into()),
    }
    // Legacy daemon names and absolute executable/profile paths are not portable.
    State(staging.path().to_owned(), None).db(|db| {
        db.execute_batch(
            "DELETE FROM shares; DELETE FROM reservations; DELETE FROM installation;",
        )?;
        Ok(())
    })?;
    require_absent(&target, "The native Spel state directory already exists")?;
    fs::rename(staging.path(), target)?;
    Ok(())
}

fn require_absent(path: &Path, message: &str) -> Result<()> {
    match path.symlink_metadata() {
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        Ok(_) => Err(Fault::argument(format!("{message}: {path:?}"))),
        Err(error) => Err(error.into()),
    }
}

fn copy_tree(source: &Path, target: &Path) -> Result<()> {
    fs::create_dir(target)?;
    for entry in fs::read_dir(source)? {
        let entry = entry?;
        let destination = target.join(entry.file_name());
        let kind = entry.file_type()?;
        if kind.is_dir() {
            copy_tree(&entry.path(), &destination)?;
        } else if kind.is_file() {
            fs::copy(entry.path(), destination)?;
        } else {
            return Err(Fault::argument(format!(
                "Refusing link or special file: {:?}",
                entry.path()
            )));
        }
    }
    Ok(())
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;

    #[test]
    fn copies_profiles_once_without_touching_legacy_state() {
        let old = tempfile::tempdir().unwrap();
        let new = tempfile::tempdir().unwrap();
        let state = State(old.path().to_owned(), None);
        state
            .db(|db| {
                db.execute(
                    "INSERT INTO installation VALUES(1, '0.9.57', '/not-reviewed', 1)",
                    [],
                )?;
                Ok(())
            })
            .unwrap();
        let original = fs::read(old.path().join("sessions.sqlite3")).unwrap();
        fs::create_dir_all(old.path().join("profiles/demo")).unwrap();
        fs::write(old.path().join("profiles/demo/Cookies"), "fixture").unwrap();
        let link = old.path().join("profiles/demo/link");
        std::os::unix::fs::symlink("Cookies", &link).unwrap();
        assert!(legacy(old.path(), new.path()).is_err());
        assert!(!new.path().join("spel").exists());
        fs::remove_file(link).unwrap();
        legacy(old.path(), new.path()).unwrap();
        assert_eq!(
            fs::read(old.path().join("sessions.sqlite3")).unwrap(),
            original
        );
        assert_eq!(
            fs::read(new.path().join("spel/profiles/demo/Cookies")).unwrap(),
            b"fixture"
        );
        assert!(legacy(old.path(), new.path()).is_err());
        assert!(
            State(new.path().join("spel"), None)
                .installation(false)
                .unwrap()
                .is_none()
        );
    }
}

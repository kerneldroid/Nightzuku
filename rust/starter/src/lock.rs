use std::ffi::CString;
use std::fs::{DirBuilder, File, OpenOptions, Permissions};
use std::io::ErrorKind;
use std::os::fd::{AsRawFd, FromRawFd};
use std::os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::PathBuf;
use std::time::Duration;

const DEFAULT_LOCK_RETRY_ATTEMPTS: usize = 80;
const DEFAULT_LOCK_RETRY_DELAY_US: libc::useconds_t = 50_000;
const MAX_PACKAGE_NAME_LEN: usize = 200;

/// Sanitizes an Android package name into a safe single-component filename prefix.
/// Returns `None` for empty or oversized names.
pub(crate) fn sanitize_package_name(package: &str) -> Option<String> {
    if package.is_empty() || package.len() > MAX_PACKAGE_NAME_LEN {
        return None;
    }
    let mut sanitized = String::with_capacity(package.len());
    for (idx, ch) in package.chars().enumerate() {
        let allowed =
            ch.is_ascii_alphanumeric() || ch == '_' || ch == '-' || (ch == '.' && idx > 0);
        if allowed {
            sanitized.push(ch);
        } else {
            sanitized.push('_');
        }
    }
    if sanitized.is_empty() || sanitized == "." || sanitized == ".." {
        return None;
    }
    Some(sanitized)
}

/// Returns the UID-scoped private directory for starter lockfiles.
pub(crate) fn lock_dir_path() -> PathBuf {
    let euid = unsafe { libc::geteuid() };
    #[cfg(target_os = "android")]
    {
        PathBuf::from(format!("/data/local/tmp/.nightzuku_locks_{euid}"))
    }
    #[cfg(not(target_os = "android"))]
    {
        std::env::temp_dir().join(format!(".nightzuku_locks_{euid}"))
    }
}

/// Returns the full lockfile path for `package` inside the UID-scoped private directory.
#[cfg(test)]
pub(crate) fn lock_file_path(package: &str) -> Option<PathBuf> {
    let sanitized = sanitize_package_name(package)?;
    Some(lock_dir_path().join(format!("{sanitized}.lock")))
}

/// Creates (if needed), opens with `O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC`, and verifies
/// ownership (`st_uid == geteuid()`) and `0700` permissions on the private lock directory.
fn open_verified_lock_dir(euid: libc::uid_t) -> Option<File> {
    let path = lock_dir_path();
    if let Err(error) = DirBuilder::new().mode(0o700).create(&path) {
        if error.kind() != ErrorKind::AlreadyExists {
            return None;
        }
    }
    let dir = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
        .ok()?;
    let meta = dir.metadata().ok()?;
    if !meta.is_dir() || meta.uid() != euid {
        return None;
    }
    if meta.mode() & 0o7777 != 0o700 {
        dir.set_permissions(Permissions::from_mode(0o700)).ok()?;
    }
    Some(dir)
}

/// Acquires an exclusive, DAC-protected `flock(LOCK_EX | LOCK_NB)` file lock in a UID-scoped
/// private directory (`0700` dir, `0600` regular lockfile) to serialize concurrent starter
/// invocations (e.g., BootReceiver + NightDog + manual ADB/root start) without exposing a
/// globally squattable abstract Unix socket.
pub(crate) fn acquire_startup_lock(package: &str) -> Option<File> {
    acquire_startup_lock_with_retries(
        package,
        DEFAULT_LOCK_RETRY_ATTEMPTS,
        DEFAULT_LOCK_RETRY_DELAY_US,
    )
}

pub(crate) fn acquire_startup_lock_with_retries(
    package: &str,
    max_attempts: usize,
    retry_delay_us: libc::useconds_t,
) -> Option<File> {
    let sanitized = sanitize_package_name(package)?;
    let file_name = CString::new(format!("{sanitized}.lock")).ok()?;
    let euid = unsafe { libc::geteuid() };

    let dir = open_verified_lock_dir(euid)?;
    // SAFETY: the directory stays open and the validated name is one NUL-terminated component.
    let fd = unsafe {
        libc::openat(
            dir.as_raw_fd(),
            file_name.as_ptr(),
            libc::O_RDWR | libc::O_CREAT | libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK,
            0o600 as libc::c_uint,
        )
    };
    if fd < 0 {
        return None;
    }
    // SAFETY: openat returned a fresh owned descriptor.
    let file = unsafe { File::from_raw_fd(fd) };
    let meta = file.metadata().ok()?;
    if !meta.is_file() || meta.uid() != euid || meta.nlink() != 1 {
        return None;
    }
    if meta.mode() & 0o7777 != 0o600 {
        file.set_permissions(Permissions::from_mode(0o600)).ok()?;
    }

    let attempts = max_attempts.max(1);
    for attempt in 0..attempts {
        if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == 0 {
            return Some(file);
        }
        match std::io::Error::last_os_error().kind() {
            ErrorKind::Interrupted => continue,
            ErrorKind::WouldBlock if attempt + 1 < attempts => {
                std::thread::sleep(Duration::from_micros(retry_delay_us.into()));
            }
            _ => break,
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::os::unix::fs::{MetadataExt, symlink};
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::thread;
    use std::time::Duration;

    fn unique_test_pkg(label: &str) -> String {
        static COUNTER: AtomicUsize = AtomicUsize::new(0);
        let seq = COUNTER.fetch_add(1, Ordering::Relaxed);
        let pid = unsafe { libc::getpid() };
        format!("kerneldroid.nightzuku.{label}.{pid}.{seq}")
    }

    #[test]
    fn acquire_startup_lock_is_exclusive_and_releases_on_close() {
        let pkg = unique_test_pkg("exclusive");
        let fd1 = acquire_startup_lock(&pkg).expect("first lock should succeed");

        // While fd1 is open, a competing acquisition with a short retry budget must fail.
        assert!(
            acquire_startup_lock_with_retries(&pkg, 2, 1_000).is_none(),
            "second lock must fail while first lock is held"
        );

        drop(fd1);

        let fd2 = acquire_startup_lock(&pkg).expect("lock should be re-acquirable after close");
        drop(fd2);
        if let Some(path) = lock_file_path(&pkg) {
            let _ = fs::remove_file(path);
        }
    }

    #[test]
    fn acquire_startup_lock_enforces_dac_0600_file_and_0700_dir_permissions() {
        let pkg = unique_test_pkg("dac_perms");
        let fd = acquire_startup_lock(&pkg).expect("lock should succeed");

        let dir_meta = fs::metadata(lock_dir_path()).expect("lock dir metadata should exist");
        assert_eq!(
            dir_meta.mode() & 0o777,
            0o700,
            "lock directory must be restricted to 0700"
        );

        let file_path = lock_file_path(&pkg).expect("lock file path should resolve");
        let file_meta = fs::metadata(&file_path).expect("lock file metadata should exist");
        assert_eq!(
            file_meta.mode() & 0o777,
            0o600,
            "lockfile must have DAC permissions 0600"
        );
        assert_eq!(
            file_meta.uid(),
            unsafe { libc::geteuid() },
            "lockfile must be owned by effective UID"
        );

        drop(fd);
        let _ = fs::remove_file(file_path);
    }

    #[test]
    fn acquire_startup_lock_rejects_symlink_with_o_nofollow() {
        let pkg = unique_test_pkg("symlink_reject");
        let euid = unsafe { libc::geteuid() };
        let dir_fd = open_verified_lock_dir(euid).expect("lock dir should open");
        drop(dir_fd);

        let lock_path = lock_file_path(&pkg).expect("lock file path should resolve");
        let target_path = lock_dir_path().join(format!("{pkg}.target"));
        fs::write(&target_path, b"decoy").expect("decoy target file should be created");
        let _ = fs::remove_file(&lock_path);
        symlink(&target_path, &lock_path).expect("symlink at lock path should be created");

        assert!(
            acquire_startup_lock_with_retries(&pkg, 1, 0).is_none(),
            "symlink at lockfile path must be rejected via O_NOFOLLOW"
        );

        let _ = fs::remove_file(&lock_path);
        let _ = fs::remove_file(&target_path);
    }

    #[test]
    fn acquire_startup_lock_succeeds_after_holder_releases_during_retry_window() {
        let pkg = unique_test_pkg("contended");
        let fd1 = acquire_startup_lock(&pkg).expect("initial holder lock should succeed");

        let holder = thread::spawn(move || {
            thread::sleep(Duration::from_millis(30));
            drop(fd1);
        });

        let fd2 = acquire_startup_lock_with_retries(&pkg, 40, 10_000)
            .expect("contender should acquire lock once holder closes fd");
        drop(fd2);
        holder
            .join()
            .expect("holder thread should complete cleanly");
        if let Some(path) = lock_file_path(&pkg) {
            let _ = fs::remove_file(path);
        }
    }

    #[test]
    fn hard_link_is_rejected_before_changing_permissions() {
        let pkg = unique_test_pkg("hardlink");
        drop(open_verified_lock_dir(unsafe { libc::geteuid() }).unwrap());
        let path = lock_file_path(&pkg).unwrap();
        let other = path.with_extension("target");
        fs::write(&other, b"decoy").unwrap();
        fs::set_permissions(&other, Permissions::from_mode(0o644)).unwrap();
        fs::hard_link(&other, &path).unwrap();
        assert!(acquire_startup_lock_with_retries(&pkg, 1, 0).is_none());
        assert_eq!(other.metadata().unwrap().mode() & 0o777, 0o644);
        fs::remove_file(path).unwrap();
        fs::remove_file(other).unwrap();
    }

    #[test]
    fn distinct_packages_acquire_independent_locks() {
        let pkg_a = unique_test_pkg("pkg_a");
        let pkg_b = unique_test_pkg("pkg_b");

        let fd_a = acquire_startup_lock(&pkg_a).expect("lock A should succeed");
        let fd_b = acquire_startup_lock(&pkg_b).expect("lock B should succeed concurrently");

        drop(fd_a);
        drop(fd_b);
        if let Some(path) = lock_file_path(&pkg_a) {
            let _ = fs::remove_file(path);
        }
        if let Some(path) = lock_file_path(&pkg_b) {
            let _ = fs::remove_file(path);
        }
    }

    #[test]
    fn sanitize_package_name_rejects_empty_and_oversized_inputs() {
        assert_eq!(sanitize_package_name(""), None);
        let oversized = "a".repeat(MAX_PACKAGE_NAME_LEN + 1);
        assert_eq!(sanitize_package_name(&oversized), None);
        assert!(acquire_startup_lock_with_retries(&oversized, 1, 0).is_none());
        assert_eq!(
            sanitize_package_name("../escape/pkg").as_deref(),
            Some("_._escape_pkg")
        );
    }
}

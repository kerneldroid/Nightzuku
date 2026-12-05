use std::ffi::{CString, c_int};
use std::mem::MaybeUninit;
use std::os::unix::ffi::OsStrExt;
use std::path::PathBuf;

use crate::misc;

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
        let allowed = ch.is_ascii_alphanumeric() || ch == '_' || ch == '-' || (ch == '.' && idx > 0);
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
fn open_verified_lock_dir(euid: libc::uid_t) -> Option<c_int> {
    let dir_path = lock_dir_path();
    let dir_cstr = CString::new(dir_path.as_os_str().as_bytes()).ok()?;

    if unsafe { libc::mkdir(dir_cstr.as_ptr(), 0o700 as libc::mode_t) } != 0
        && misc::errno() != libc::EEXIST
    {
        return None;
    }

    let dir_fd = unsafe {
        libc::open(
            dir_cstr.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if dir_fd < 0 {
        return None;
    }

    let mut stat_buf = MaybeUninit::<libc::stat>::zeroed();
    if unsafe { libc::fstat(dir_fd, stat_buf.as_mut_ptr()) } != 0 {
        unsafe {
            libc::close(dir_fd);
        }
        return None;
    }
    let st = unsafe { stat_buf.assume_init() };
    #[allow(clippy::unnecessary_cast)]
    let is_dir = (st.st_mode as u32 & libc::S_IFMT as u32) == libc::S_IFDIR as u32;
    if !is_dir || st.st_uid != euid {
        unsafe {
            libc::close(dir_fd);
        }
        return None;
    }

    if (st.st_mode & 0o777) != 0o700
        && unsafe { libc::fchmod(dir_fd, 0o700 as libc::mode_t) } != 0
    {
        unsafe {
            libc::close(dir_fd);
        }
        return None;
    }

    Some(dir_fd)
}

/// Acquires an exclusive, DAC-protected `flock(LOCK_EX | LOCK_NB)` file lock in a UID-scoped
/// private directory (`0700` dir, `0600` regular lockfile) to serialize concurrent starter
/// invocations (e.g., BootReceiver + NightDog + manual ADB/root start) without exposing a
/// globally squattable abstract Unix socket.
pub(crate) fn acquire_startup_lock(package: &str) -> Option<c_int> {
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
) -> Option<c_int> {
    let sanitized = sanitize_package_name(package)?;
    let file_name = CString::new(format!("{sanitized}.lock")).ok()?;
    let euid = unsafe { libc::geteuid() };

    let dir_fd = open_verified_lock_dir(euid)?;
    let fd = unsafe {
        libc::openat(
            dir_fd,
            file_name.as_ptr(),
            libc::O_RDWR | libc::O_CREAT | libc::O_NOFOLLOW | libc::O_CLOEXEC,
            0o600 as libc::c_uint,
        )
    };
    unsafe {
        libc::close(dir_fd);
    }
    if fd < 0 {
        return None;
    }

    let mut stat_buf = MaybeUninit::<libc::stat>::zeroed();
    if unsafe { libc::fstat(fd, stat_buf.as_mut_ptr()) } != 0 {
        unsafe {
            libc::close(fd);
        }
        return None;
    }
    let st = unsafe { stat_buf.assume_init() };
    #[allow(clippy::unnecessary_cast)]
    let is_regular = (st.st_mode as u32 & libc::S_IFMT as u32) == libc::S_IFREG as u32;
    if !is_regular || st.st_uid != euid {
        unsafe {
            libc::close(fd);
        }
        return None;
    }

    if (st.st_mode & 0o777) != 0o600 && unsafe { libc::fchmod(fd, 0o600 as libc::mode_t) } != 0 {
        unsafe {
            libc::close(fd);
        }
        return None;
    }

    let attempts = max_attempts.max(1);
    for attempt in 0..attempts {
        let rc = unsafe { libc::flock(fd, libc::LOCK_EX | libc::LOCK_NB) };
        if rc == 0 {
            return Some(fd);
        }
        let err = misc::errno();
        if err == libc::EINTR {
            continue;
        }
        if err != libc::EWOULDBLOCK && err != libc::EAGAIN {
            break;
        }
        if attempt + 1 < attempts && retry_delay_us > 0 {
            unsafe {
                libc::usleep(retry_delay_us);
            }
        }
    }

    unsafe {
        libc::close(fd);
    }
    None
}

pub(crate) fn release_lock_fd(fd: Option<c_int>) {
    if let Some(fd) = fd {
        unsafe {
            libc::close(fd);
        }
    }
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
        assert_eq!(
            acquire_startup_lock_with_retries(&pkg, 2, 1_000),
            None,
            "second lock must fail while first lock is held"
        );

        release_lock_fd(Some(fd1));

        let fd2 = acquire_startup_lock(&pkg).expect("lock should be re-acquirable after close");
        release_lock_fd(Some(fd2));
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

        release_lock_fd(Some(fd));
        let _ = fs::remove_file(file_path);
    }

    #[test]
    fn acquire_startup_lock_rejects_symlink_with_o_nofollow() {
        let pkg = unique_test_pkg("symlink_reject");
        let euid = unsafe { libc::geteuid() };
        let dir_fd = open_verified_lock_dir(euid).expect("lock dir should open");
        unsafe {
            libc::close(dir_fd);
        }

        let lock_path = lock_file_path(&pkg).expect("lock file path should resolve");
        let target_path = lock_dir_path().join(format!("{pkg}.target"));
        fs::write(&target_path, b"decoy").expect("decoy target file should be created");
        let _ = fs::remove_file(&lock_path);
        symlink(&target_path, &lock_path).expect("symlink at lock path should be created");

        assert_eq!(
            acquire_startup_lock_with_retries(&pkg, 1, 0),
            None,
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
            release_lock_fd(Some(fd1));
        });

        let fd2 = acquire_startup_lock_with_retries(&pkg, 40, 10_000)
            .expect("contender should acquire lock once holder closes fd");
        release_lock_fd(Some(fd2));
        holder.join().expect("holder thread should complete cleanly");
        if let Some(path) = lock_file_path(&pkg) {
            let _ = fs::remove_file(path);
        }
    }

    #[test]
    fn distinct_packages_acquire_independent_locks() {
        let pkg_a = unique_test_pkg("pkg_a");
        let pkg_b = unique_test_pkg("pkg_b");

        let fd_a = acquire_startup_lock(&pkg_a).expect("lock A should succeed");
        let fd_b = acquire_startup_lock(&pkg_b).expect("lock B should succeed concurrently");

        release_lock_fd(Some(fd_a));
        release_lock_fd(Some(fd_b));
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
        assert_eq!(acquire_startup_lock_with_retries(&oversized, 1, 0), None);
        assert_eq!(
            sanitize_package_name("../escape/pkg").as_deref(),
            Some("_._escape_pkg")
        );
    }
}

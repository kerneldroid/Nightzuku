use std::ffi::{c_char, c_int};
use std::mem;

use crate::misc;

const DEFAULT_LOCK_RETRY_ATTEMPTS: usize = 80;
const DEFAULT_LOCK_RETRY_DELAY_US: libc::useconds_t = 50_000;

pub(crate) fn format_lock_name(package: &str) -> Option<String> {
    let lock_name = format!("nightzuku_starter_lock_{package}");
    let max_sun_path =
        mem::size_of::<libc::sockaddr_un>() - mem::offset_of!(libc::sockaddr_un, sun_path);
    // Account for the leading NUL byte that selects the Linux abstract socket namespace.
    if lock_name.len() + 1 > max_sun_path {
        return None;
    }
    Some(lock_name)
}

/// Acquires an exclusive Linux abstract-namespace Unix socket lock to serialize concurrent
/// starter invocations (e.g., BootReceiver + NightDog + manual ADB/root start) and prevent
/// duplicate `shizuku_server` instances. Works across UID 0 (root) and UID 2000 (shell)
/// without filesystem permission clashes and is automatically released by the kernel on exit.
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
    let lock_name = format_lock_name(package)?;
    let name_bytes = lock_name.as_bytes();

    let fd = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM | libc::SOCK_CLOEXEC, 0) };
    if fd < 0 {
        return None;
    }

    let mut addr: libc::sockaddr_un = unsafe { mem::zeroed() };
    addr.sun_family = libc::AF_UNIX as libc::sa_family_t;
    // Leading NUL byte selects the Linux abstract socket namespace.
    addr.sun_path[0] = 0;
    for (i, b) in name_bytes.iter().enumerate() {
        addr.sun_path[1 + i] = *b as c_char;
    }
    let addr_len =
        (mem::offset_of!(libc::sockaddr_un, sun_path) + 1 + name_bytes.len()) as libc::socklen_t;

    let attempts = max_attempts.max(1);
    for attempt in 0..attempts {
        let rc = unsafe {
            libc::bind(
                fd,
                (&addr as *const libc::sockaddr_un).cast::<libc::sockaddr>(),
                addr_len,
            )
        };
        if rc == 0 {
            return Some(fd);
        }
        if misc::errno() != libc::EADDRINUSE {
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
    }

    #[test]
    fn distinct_packages_acquire_independent_locks() {
        let pkg_a = unique_test_pkg("pkg_a");
        let pkg_b = unique_test_pkg("pkg_b");

        let fd_a = acquire_startup_lock(&pkg_a).expect("lock A should succeed");
        let fd_b = acquire_startup_lock(&pkg_b).expect("lock B should succeed concurrently");

        release_lock_fd(Some(fd_a));
        release_lock_fd(Some(fd_b));
    }

    #[test]
    fn format_lock_name_rejects_paths_exceeding_sun_path_capacity() {
        let oversized_pkg = "a".repeat(200);
        assert_eq!(format_lock_name(&oversized_pkg), None);
        assert_eq!(acquire_startup_lock_with_retries(&oversized_pkg, 1, 0), None);
    }
}

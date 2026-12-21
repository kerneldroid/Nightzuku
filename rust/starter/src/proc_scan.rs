use std::ffi::{CStr, CString, c_int};
use std::time::{Duration, Instant};

use crate::{logging, misc};

pub(crate) const REPLACE_WAIT_TIMEOUT_MS: u64 = 5_000;
const REPLACE_POLL_INTERVAL_US: libc::useconds_t = 25_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ProcMatch {
    Ignore,
    OldServer,
    OldSupervisor,
}

pub(crate) fn read_self_exe() -> Option<Vec<u8>> {
    let mut buf = [0u8; libc::PATH_MAX as usize];
    let len = unsafe {
        libc::readlink(
            c"/proc/self/exe".as_ptr(),
            buf.as_mut_ptr().cast(),
            buf.len() - 1,
        )
    };
    if len > 0 {
        Some(buf[..len as usize].to_vec())
    } else {
        None
    }
}

pub(crate) fn is_privileged_uid(pid: c_int) -> bool {
    matches!(misc::get_proc_uid(pid), Some(0 | 2000))
}

pub(crate) fn wait_for_process_exit(pid: c_int, timeout: Duration) {
    let start = Instant::now();
    while start.elapsed() < timeout {
        let alive = unsafe { libc::kill(pid, 0) } == 0 || misc::errno() != libc::ESRCH;
        if !alive {
            break;
        }
        unsafe {
            libc::usleep(REPLACE_POLL_INTERVAL_US);
        }
    }
}

/// Extracts `(package_name, binary_name)` from a standard Android extracted-native-lib path:
/// `/data/app/[~~<rand>/]<pkg>-<hash>/lib/<abi>/<binary>`.
pub(crate) fn parse_app_native_exe(path: &str) -> Option<(&str, &str)> {
    let trimmed = path.strip_suffix(" (deleted)").unwrap_or(path);
    let binary = trimmed.rsplit('/').next()?;
    let lib_idx = trimmed.rfind("/lib/")?;
    let app_dir = &trimmed[..lib_idx];
    let dir_name = app_dir.rsplit('/').next()?;
    let pkg = dir_name.split('-').next()?;
    if pkg.contains('.') && !pkg.is_empty() && !binary.is_empty() {
        Some((pkg, binary))
    } else {
        None
    }
}

/// Returns true when `candidate_exe` belongs to an older supervisor instance of this starter,
/// including after an APK update where Android randomizes `/data/app/~~<hash>/<pkg>-<hash>/`
/// and the kernel appends `" (deleted)"` to `/proc/<pid>/exe`.
pub(crate) fn is_matching_supervisor_exe(candidate_exe: &[u8], my_exe: &[u8]) -> bool {
    let cand_clean = candidate_exe
        .strip_suffix(b" (deleted)")
        .unwrap_or(candidate_exe);
    let my_clean = my_exe.strip_suffix(b" (deleted)").unwrap_or(my_exe);
    if cand_clean == my_clean {
        return true;
    }
    match (
        std::str::from_utf8(cand_clean),
        std::str::from_utf8(my_clean),
    ) {
        (Ok(cand_str), Ok(my_str)) => {
            matches!(
                (parse_app_native_exe(cand_str), parse_app_native_exe(my_str)),
                (Some((cand_pkg, cand_bin)), Some((my_pkg, my_bin)))
                    if cand_pkg == my_pkg && cand_bin == my_bin
            )
        }
        _ => false,
    }
}

pub(crate) fn should_skip_pid(
    pid: c_int,
    self_pid: c_int,
    parent_pid: c_int,
    replace_pid: Option<c_int>,
) -> bool {
    pid == self_pid || Some(pid) == replace_pid || (replace_pid.is_some() && pid == parent_pid)
}

/// Classifies a scanned `/proc/<pid>` entry given its NUL-terminated `argv[0]` (`cmdline_arg0`)
/// and optional `/proc/<pid>/exe` target (`exe_link`).
pub(crate) fn classify_process(
    cmdline_arg0: &[u8],
    exe_link: Option<&[u8]>,
    self_exe: Option<&[u8]>,
    server_name: &str,
) -> ProcMatch {
    if cmdline_arg0 == server_name.as_bytes() {
        return ProcMatch::OldServer;
    }
    if let Some(my_exe) = self_exe {
        // Check /proc/<pid>/cmdline (argv[0]) as well as /proc/<pid>/exe because after an
        // APK update Android removes the old /data/app/~~<hash>/ directory and readlink(/proc/<pid>/exe)
        // may fail or no longer contain the original path, whereas argv[0] remains intact.
        if is_matching_supervisor_exe(cmdline_arg0, my_exe) {
            return ProcMatch::OldSupervisor;
        }
        if let Some(exe_bytes) = exe_link {
            if is_matching_supervisor_exe(exe_bytes, my_exe) {
                return ProcMatch::OldSupervisor;
            }
        }
    }
    ProcMatch::Ignore
}

fn read_proc_exe(pid: c_int) -> Option<Vec<u8>> {
    let exe_path = CString::new(format!("/proc/{pid}/exe")).ok()?;
    let mut exe_buf = [0u8; libc::PATH_MAX as usize];
    let len = unsafe {
        libc::readlink(
            exe_path.as_ptr(),
            exe_buf.as_mut_ptr().cast(),
            exe_buf.len() - 1,
        )
    };
    if len > 0 {
        Some(exe_buf[..len as usize].to_vec())
    } else {
        None
    }
}

pub(crate) fn kill_old_processes(replace_pid: Option<c_int>, server_name: &str) {
    let self_pid = unsafe { libc::getpid() };
    let parent_pid = unsafe { libc::getppid() };
    let self_exe = read_self_exe();

    // Collect supervisors and servers separately so supervisors are terminated BEFORE
    // shizuku_server; otherwise a surviving supervisor mistakes the intentional restart
    // for an unexpected crash and logs false-positive SmartLog errors.
    let mut old_supervisors: Vec<(c_int, String)> = Vec::new();
    let mut old_servers: Vec<(c_int, String)> = Vec::new();

    misc::foreach_proc(|pid| {
        if should_skip_pid(pid, self_pid, parent_pid, replace_pid) {
            return;
        }

        // Only signal processes owned by root (0) or shell (2000) to avoid killing spoofed app processes
        if !is_privileged_uid(pid) {
            return;
        }

        let mut buf = [0u8; 1024];
        if misc::get_proc_name(pid, &mut buf) != 0 {
            return;
        }

        let name = unsafe { CStr::from_ptr(buf.as_ptr().cast()) };
        let name_bytes = name.to_bytes();

        let proc_match = match classify_process(name_bytes, None, self_exe.as_deref(), server_name)
        {
            ProcMatch::Ignore if self_exe.is_some() => {
                let exe_bytes = read_proc_exe(pid);
                classify_process(
                    name_bytes,
                    exe_bytes.as_deref(),
                    self_exe.as_deref(),
                    server_name,
                )
            }
            other => other,
        };
        match proc_match {
            ProcMatch::OldServer => old_servers.push((pid, name.to_string_lossy().into_owned())),
            ProcMatch::OldSupervisor => {
                old_supervisors.push((pid, name.to_string_lossy().into_owned()))
            }
            ProcMatch::Ignore => {}
        }
    });

    // Pass 1: terminate old supervisors first so they cannot react to server SIGKILL.
    for (pid, name) in old_supervisors {
        if unsafe { libc::kill(pid, libc::SIGKILL) } == 0 {
            println!("info: killed {pid} ({name})");
            wait_for_process_exit(pid, Duration::from_millis(500));
        } else if std::io::Error::last_os_error().raw_os_error() == Some(libc::EPERM) {
            println!("warn: can't kill {pid} (EPERM), ignoring potential fake process.");
        } else {
            println!("warn: failed to kill {pid} ({name})");
        }
    }

    if let Some(target_pid) = replace_pid {
        if target_pid > 1
            && target_pid != self_pid
            && target_pid != parent_pid
            && is_privileged_uid(target_pid)
        {
            let mut buf = [0u8; 1024];
            if misc::get_proc_name(target_pid, &mut buf) == 0 {
                let name = unsafe { CStr::from_ptr(buf.as_ptr().cast()) };
                if name.to_bytes() == server_name.as_bytes()
                    && unsafe { libc::kill(target_pid, libc::SIGKILL) } == 0
                {
                    logging::logi(&format!("replaced old shizuku_server pid {target_pid}"));
                    wait_for_process_exit(
                        target_pid,
                        Duration::from_millis(REPLACE_WAIT_TIMEOUT_MS),
                    );
                }
            }
        }
    }

    // Pass 2: terminate old shizuku_server instances.
    for (pid, name) in old_servers {
        if unsafe { libc::kill(pid, libc::SIGKILL) } == 0 {
            println!("info: killed {pid} ({name})");
            wait_for_process_exit(pid, Duration::from_millis(1_000));
        } else if std::io::Error::last_os_error().raw_os_error() == Some(libc::EPERM) {
            println!("warn: can't kill {pid} (EPERM), ignoring potential fake process.");
        } else {
            println!("warn: failed to kill {pid} ({name})");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_app_native_exe_handles_modern_legacy_and_deleted_paths() {
        assert_eq!(
            parse_app_native_exe(
                "/data/app/~~KpviCe==/kerneldroid.nightzuku-fdYW99==/lib/arm64/libshizuku.so"
            ),
            Some(("kerneldroid.nightzuku", "libshizuku.so"))
        );
        assert_eq!(
            parse_app_native_exe(
                "/data/app/kerneldroid.nightzuku-1/lib/x86_64/libshizuku.so (deleted)"
            ),
            Some(("kerneldroid.nightzuku", "libshizuku.so"))
        );
        assert_eq!(
            parse_app_native_exe("/data/app/io.stealth.mgr/lib/arm/libshizuku.so"),
            Some(("io.stealth.mgr", "libshizuku.so"))
        );
        assert_eq!(parse_app_native_exe("/system/bin/app_process64"), None);
        assert_eq!(
            parse_app_native_exe("/data/local/tmp/lib/arm64/libshizuku.so"),
            None
        );
        assert_eq!(parse_app_native_exe("/data/app/pkg.name/lib/arm64/"), None);
    }

    #[test]
    fn is_matching_supervisor_exe_across_apk_updates() {
        let current =
            b"/data/app/~~KpviCe==/kerneldroid.nightzuku-fdYW99==/lib/x86_64/libshizuku.so";
        let old_deleted = b"/data/app/~~BORgWx==/kerneldroid.nightzuku-A0GLLH==/lib/x86_64/libshizuku.so (deleted)";
        let old_other_abi =
            b"/data/app/~~BORgWx==/kerneldroid.nightzuku-A0GLLH==/lib/arm64/libshizuku.so";
        let other_pkg = b"/data/app/~~Other==/com.example.other-abc==/lib/x86_64/libshizuku.so";
        let other_bin =
            b"/data/app/~~BORgWx==/kerneldroid.nightzuku-A0GLLH==/lib/x86_64/librish.so";

        assert!(is_matching_supervisor_exe(current, current));
        assert!(is_matching_supervisor_exe(old_deleted, current));
        assert!(is_matching_supervisor_exe(current, old_deleted));
        assert!(is_matching_supervisor_exe(old_other_abi, current));
        assert!(!is_matching_supervisor_exe(other_pkg, current));
        assert!(!is_matching_supervisor_exe(other_bin, current));
        // Exact binary match still works for non-UTF-8 paths.
        assert!(is_matching_supervisor_exe(
            b"/tmp/\xff/starter (deleted)",
            b"/tmp/\xff/starter"
        ));
        assert!(!is_matching_supervisor_exe(b"/tmp/\xff/a", b"/tmp/\xff/b"));
    }

    #[test]
    fn classify_process_distinguishes_server_supervisor_and_unrelated() {
        let my_exe = b"/data/app/~~New==/kerneldroid.nightzuku-new==/lib/arm64/libshizuku.so";
        let old_cmdline = b"/data/app/~~Old==/kerneldroid.nightzuku-old==/lib/arm64/libshizuku.so";
        let old_exe_deleted =
            b"/data/app/~~Old==/kerneldroid.nightzuku-old==/lib/arm64/libshizuku.so (deleted)";

        assert_eq!(
            classify_process(b"shizuku_server", None, Some(my_exe), "shizuku_server"),
            ProcMatch::OldServer
        );
        // Matched purely via argv[0] even when /proc/<pid>/exe readlink fails after APK removal.
        assert_eq!(
            classify_process(old_cmdline, None, Some(my_exe), "shizuku_server"),
            ProcMatch::OldSupervisor
        );
        // Matched via /proc/<pid>/exe when argv[0] was rewritten or short.
        assert_eq!(
            classify_process(
                b"libshizuku.so",
                Some(old_exe_deleted),
                Some(my_exe),
                "shizuku_server"
            ),
            ProcMatch::OldSupervisor
        );
        // Unrelated processes are ignored.
        assert_eq!(
            classify_process(
                b"/system/bin/app_process64",
                Some(b"/system/bin/app_process64"),
                Some(my_exe),
                "shizuku_server"
            ),
            ProcMatch::Ignore
        );
        // Without self_exe, only shizuku_server can match.
        assert_eq!(
            classify_process(old_cmdline, Some(old_exe_deleted), None, "shizuku_server"),
            ProcMatch::Ignore
        );
    }

    #[test]
    fn should_skip_pid_protects_self_replace_target_and_parent_during_replace() {
        assert!(should_skip_pid(100, 100, 50, None));
        assert!(!should_skip_pid(50, 100, 50, None));
        assert!(should_skip_pid(50, 100, 50, Some(200)));
        assert!(should_skip_pid(200, 100, 50, Some(200)));
        assert!(!should_skip_pid(201, 100, 50, Some(200)));
    }
}

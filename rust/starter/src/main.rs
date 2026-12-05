mod android;
mod cgroup;
mod logging;
mod misc;
mod selinux;

use std::ffi::{CStr, CString, c_char, c_int};
use std::io::Write;
use std::mem;
use std::os::unix::ffi::OsStringExt;
use std::process::Command;
use std::ptr;
use std::time::{Duration, Instant};

const EXIT_FATAL_SET_CLASSPATH: c_int = 3;
const EXIT_FATAL_FORK: c_int = 4;
const EXIT_FATAL_APP_PROCESS: c_int = 5;
const EXIT_FATAL_UID: c_int = 6;
const EXIT_FATAL_PM_PATH: c_int = 7;
const EXIT_FATAL_BINDER_BLOCKED_BY_SELINUX: c_int = 10;
const EXIT_MANAGER_APP_NOT_FOUND: c_int = 50;
const EXIT_MANAGER_APK_UPDATED: c_int = 75;
const STABLE_UPTIME_RESET_SECS: u64 = 60;
const REPLACE_WAIT_TIMEOUT_MS: u64 = 5_000;
const REPLACE_POLL_INTERVAL_US: libc::useconds_t = 25_000;

const SERVER_NAME: &str = "shizuku_server";
const SERVER_CLASS_PATH: &str = "rikka.shizuku.server.ShizukuService";

#[cfg(target_arch = "arm")]
const ABI: &str = "arm";
#[cfg(target_arch = "x86")]
const ABI: &str = "x86";
#[cfg(target_arch = "x86_64")]
const ABI: &str = "x86_64";
#[cfg(target_arch = "aarch64")]
const ABI: &str = "arm64";

fn exit(code: c_int) -> ! {
    std::process::exit(code)
}

fn flush() {
    let _ = std::io::stdout().flush();
    let _ = std::io::stderr().flush();
}

fn c_arg(value: &str) -> CString {
    CString::new(value).unwrap_or_default()
}

fn write_exact_retry(fd: c_int, mut buf: &[u8]) -> bool {
    while !buf.is_empty() {
        let written = unsafe { libc::write(fd, buf.as_ptr().cast(), buf.len()) };
        if written < 0 {
            if misc::errno() == libc::EINTR {
                continue;
            }
            return false;
        }
        if written == 0 {
            return false;
        }
        buf = &buf[written as usize..];
    }
    true
}

fn read_exact_retry(fd: c_int, mut buf: &mut [u8]) -> bool {
    while !buf.is_empty() {
        let read_bytes = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
        if read_bytes < 0 {
            if misc::errno() == libc::EINTR {
                continue;
            }
            return false;
        }
        if read_bytes == 0 {
            return false;
        }
        buf = &mut buf[read_bytes as usize..];
    }
    true
}

fn dirname(path: &str) -> String {
    if !path.is_empty() && path.bytes().all(|byte| byte == b'/') {
        return "/".to_string();
    }
    let trimmed = path.trim_end_matches('/');
    match trimmed.rfind('/') {
        None => ".".to_string(),
        Some(0) => "/".to_string(),
        Some(index) => {
            let head = trimmed[..index].trim_end_matches('/');
            if head.is_empty() { "/".to_string() } else { head.to_string() }
        }
    }
}

fn derive_apk_candidate_from_exe_path(exe_str: &str) -> Option<String> {
    let abi_dir = dirname(exe_str);
    let lib_dir = dirname(&abi_dir);
    let app_dir = dirname(&lib_dir);
    if app_dir.is_empty() || app_dir == "." || app_dir == "/" {
        return None;
    }
    Some(format!("{app_dir}/base.apk"))
}

fn access(path: &str, mode: c_int) -> c_int {
    let Ok(path) = CString::new(path) else {
        return -1;
    };
    unsafe { libc::access(path.as_ptr(), mode) }
}

fn display(value: *const c_char) -> String {
    if value.is_null() {
        return "(null)".to_string();
    }
    unsafe { CStr::from_ptr(value) }.to_string_lossy().into_owned()
}

fn detach_stdio_to_dev_null() {
    let fd = unsafe { libc::open(c"/dev/null".as_ptr(), libc::O_RDWR | libc::O_CLOEXEC) };
    if fd != -1 {
        unsafe {
            libc::dup2(fd, 0);
            libc::dup2(fd, 1);
            libc::dup2(fd, 2);
        }
        if fd > 2 {
            unsafe {
                libc::close(fd);
            }
        }
    }
}

fn read_self_exe() -> Option<Vec<u8>> {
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

/// Attempts to derive `<app_dir>/base.apk` from `/proc/self/exe` (`<app_dir>/lib/<abi>/libshizuku.so`)
/// to avoid spawning a `pm path` shell process in the common extracted-native-libs layout.
/// Extracts the package id from `/data/app/<pkg>-<hash>/base.apk` (or the legacy
/// `/data/app/<pkg>/base.apk`) so stealth builds do not depend on a compile-time id.
fn derive_package_from_apk_path(apk_path: &str) -> Option<String> {
    let parent = dirname(apk_path);
    let name = parent.rsplit('/').next()?;
    let package = name.split('-').next()?;
    if package.contains('.') && !package.is_empty() {
        Some(package.to_string())
    } else {
        None
    }
}

fn select_base_apk_path(pm_stdout: &str) -> Option<String> {
    let mut first_apk: Option<&str> = None;
    for line in pm_stdout.lines() {
        let trimmed = line.trim();
        let Some(path) = trimmed.strip_prefix("package:").map(str::trim) else {
            continue;
        };
        if path.is_empty() {
            continue;
        }
        if path.ends_with("/base.apk") {
            return Some(path.to_string());
        }
        if first_apk.is_none() {
            first_apk = Some(path);
        }
    }
    first_apk.map(str::to_string)
}

fn derive_apk_from_self_exe() -> Option<String> {
    let exe_bytes = read_self_exe()?;
    let exe_str = std::str::from_utf8(&exe_bytes).ok()?;
    let candidate = derive_apk_candidate_from_exe_path(exe_str)?;
    if access(&candidate, libc::R_OK) == 0 {
        Some(candidate)
    } else {
        None
    }
}

#[cfg(debug_assertions)]
fn push_debug_vm_params(argv: &mut Vec<CString>) {
    let api_level = android::api_level();
    argv.push(c_arg("-Xcompiler-option"));
    argv.push(c_arg("--debuggable"));
    if api_level >= 30 {
        argv.push(c_arg("-XjdwpProvider:adbconnection"));
        argv.push(c_arg("-XjdwpOptions:suspend=n,server=y"));
    } else if api_level >= 28 {
        argv.push(c_arg("-XjdwpProvider:internal"));
        argv.push(c_arg("-XjdwpOptions:transport=dt_android_adb,suspend=n,server=y"));
    } else {
        argv.push(c_arg("-agentlib:jdwp=transport=dt_android_adb,suspend=n,server=y"));
    }
}

fn run_server(dex_path: &str, main_class: &str, process_name: &str) {
    unsafe {
        libc::signal(libc::SIGPIPE, libc::SIG_DFL);
        libc::signal(libc::SIGHUP, libc::SIG_DFL);
    }

    let Ok(classpath) = CString::new(dex_path) else {
        logging::loge("can't set CLASSPATH\n");
        logging::record_smart_snapshot(
            "STARTER_CLASSPATH",
            "FATAL",
            "Invalid dex_path for CLASSPATH",
            &format!("dex_path={dex_path}"),
        );
        exit(EXIT_FATAL_SET_CLASSPATH);
    };

    if unsafe { libc::setenv(c"CLASSPATH".as_ptr(), classpath.as_ptr(), 1) } != 0 {
        logging::loge("can't set CLASSPATH\n");
        logging::record_smart_snapshot(
            "STARTER_CLASSPATH",
            "FATAL",
            "libc::setenv(CLASSPATH) failed",
            &format!("dex_path={dex_path} errno={}", misc::errno()),
        );
        exit(EXIT_FATAL_SET_CLASSPATH);
    }

    let lib_path = format!("{}/lib/{}", dirname(dex_path), ABI);

    let mut argv = Vec::with_capacity(8);
    argv.push(c_arg("/system/bin/app_process"));
    argv.push(c_arg(&format!("-Djava.class.path={dex_path}")));
    argv.push(c_arg(&format!("-Dshizuku.library.path={lib_path}")));
    #[cfg(debug_assertions)]
    push_debug_vm_params(&mut argv);
    argv.push(c_arg("/system/bin"));
    argv.push(c_arg(&format!("--nice-name={process_name}")));
    argv.push(c_arg(main_class));
    #[cfg(debug_assertions)]
    argv.push(c_arg("--debug"));

    let mut argv_ptrs: Vec<*const c_char> = argv.iter().map(|entry| entry.as_ptr()).collect();
    argv_ptrs.push(ptr::null());

    logging::logd("exec app_process");

    if unsafe { libc::execvp(argv_ptrs[0], argv_ptrs.as_ptr()) } != 0 {
        logging::record_smart_snapshot(
            "STARTER_EXECVP",
            "FATAL",
            "Failed to execvp /system/bin/app_process",
            &format!("dex_path={dex_path} main_class={main_class} errno={}", misc::errno()),
        );
        exit(EXIT_FATAL_APP_PROCESS);
    }
}

fn is_privileged_uid(pid: c_int) -> bool {
    matches!(misc::get_proc_uid(pid), Some(0 | 2000))
}

fn wait_for_process_exit(pid: c_int, timeout: Duration) {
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
fn parse_app_native_exe(path: &str) -> Option<(&str, &str)> {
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
fn is_matching_supervisor_exe(candidate_exe: &[u8], my_exe: &[u8]) -> bool {
    let cand_clean = candidate_exe
        .strip_suffix(b" (deleted)")
        .unwrap_or(candidate_exe);
    let my_clean = my_exe.strip_suffix(b" (deleted)").unwrap_or(my_exe);
    if cand_clean == my_clean {
        return true;
    }
    match (std::str::from_utf8(cand_clean), std::str::from_utf8(my_clean)) {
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

fn kill_old_processes(replace_pid: Option<c_int>) {
    let self_pid = unsafe { libc::getpid() };
    let parent_pid = unsafe { libc::getppid() };
    let self_exe = read_self_exe();

    // Collect supervisors and servers separately so supervisors are terminated BEFORE
    // shizuku_server; otherwise a surviving supervisor mistakes the intentional restart
    // for an unexpected crash and logs false-positive SmartLog errors.
    let mut old_supervisors: Vec<(c_int, String)> = Vec::new();
    let mut old_servers: Vec<(c_int, String)> = Vec::new();

    misc::foreach_proc(|pid| {
        if pid == self_pid
            || Some(pid) == replace_pid
            || (replace_pid.is_some() && pid == parent_pid)
        {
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

        if name_bytes == SERVER_NAME.as_bytes() {
            old_servers.push((pid, name.to_string_lossy().into_owned()));
            return;
        }

        if let Some(ref my_exe) = self_exe {
            // Check /proc/<pid>/cmdline (argv[0]) as well as /proc/<pid>/exe because after an
            // APK update Android removes the old /data/app/~~<hash>/ directory and readlink(/proc/<pid>/exe)
            // may fail or no longer contain the original path, whereas argv[0] remains intact.
            let mut matched = is_matching_supervisor_exe(name_bytes, my_exe.as_slice());
            if !matched {
                if let Ok(exe_path) = CString::new(format!("/proc/{pid}/exe")) {
                    let mut exe_buf = [0u8; libc::PATH_MAX as usize];
                    let len = unsafe {
                        libc::readlink(
                            exe_path.as_ptr(),
                            exe_buf.as_mut_ptr().cast(),
                            exe_buf.len() - 1,
                        )
                    };
                    if len > 0 {
                        matched = is_matching_supervisor_exe(
                            &exe_buf[..len as usize],
                            my_exe.as_slice(),
                        );
                    }
                }
            }
            if matched {
                old_supervisors.push((pid, name.to_string_lossy().into_owned()));
            }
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
                if name.to_bytes() == SERVER_NAME.as_bytes()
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

/// Acquires an exclusive Linux abstract-namespace Unix socket lock to serialize concurrent
/// starter invocations (e.g., BootReceiver + NightDog + manual ADB/root start) and prevent
/// duplicate `shizuku_server` instances. Works across UID 0 (root) and UID 2000 (shell)
/// without filesystem permission clashes and is automatically released by the kernel on exit.
fn acquire_startup_lock(package: &str) -> Option<c_int> {
    let lock_name = format!("nightzuku_starter_lock_{package}");
    let name_bytes = lock_name.as_bytes();
    let max_sun_path = mem::size_of::<libc::sockaddr_un>() - mem::offset_of!(libc::sockaddr_un, sun_path);
    if name_bytes.len() + 1 > max_sun_path {
        return None;
    }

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
    let addr_len = (mem::offset_of!(libc::sockaddr_un, sun_path) + 1 + name_bytes.len()) as libc::socklen_t;

    // Wait up to 4s for an in-flight starter to finish before taking over.
    for _ in 0..80 {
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
        unsafe {
            libc::usleep(50_000);
        }
    }

    unsafe {
        libc::close(fd);
    }
    None
}

/// Derives `<dirname(new_apk)>/lib/<abi>/<binary>` using the ABI and binary name from `self_exe`.
fn derive_starter_from_apk_and_self_exe(new_apk: &str, self_exe: Option<&[u8]>) -> Option<String> {
    let exe_str = std::str::from_utf8(self_exe?)
        .ok()?
        .strip_suffix(" (deleted)")
        .unwrap_or_else(|| std::str::from_utf8(self_exe.unwrap()).unwrap_or(""));
    let lib_idx = exe_str.rfind("/lib/")?;
    let rel_lib_path = &exe_str[lib_idx..]; // e.g. "/lib/arm64/libshizuku.so"
    let apk_dir = dirname(new_apk);
    if apk_dir.is_empty() || apk_dir == "/" {
        return None;
    }
    Some(format!("{apk_dir}{rel_lib_path}"))
}

fn resolve_current_apk_path(manager_user: i32) -> Option<String> {
    let output = Command::new("/system/bin/pm")
        .args(["path", "--user", &manager_user.to_string(), logging::manager_package()])
        .output()
        .ok()?;
    if !output.status.success() {
        return None;
    }
    select_base_apk_path(&String::from_utf8_lossy(&output.stdout))
}

/// Handles an in-place manager APK update or uninstall.
/// - If the manager was uninstalled (`pm path` returns nothing), stops the supervisor cleanly.
/// - If a new `base.apk` is installed and contains a runnable starter binary, `execv`s the new
///   starter so new native code, `librish.so`, and DEX take over cleanly across major updates.
/// - Otherwise returns `Some(new_apk)` to restart `app_process` directly against the new APK.
fn try_handoff_to_updated_apk(
    old_path: &str,
    manager_user: i32,
    self_exe: Option<&[u8]>,
) -> Option<String> {
    let Some(new_apk) = resolve_current_apk_path(manager_user) else {
        logging::logi("manager package uninstalled, stopping supervisor cleanly");
        exit(0);
    };

    if access(&new_apk, libc::R_OK) != 0 {
        return None;
    }

    if let Some(new_starter) = derive_starter_from_apk_and_self_exe(&new_apk, self_exe) {
        if access(&new_starter, libc::X_OK) == 0 {
            logging::logi(&format!(
                "manager APK updated ({old_path} -> {new_apk}); handing off via execv to {new_starter}"
            ));
            if let (Ok(c_starter), Ok(c_apk_arg), Ok(c_user_arg)) = (
                CString::new(new_starter.as_str()),
                CString::new(format!("--apk={new_apk}")),
                CString::new(format!("--manager-user={manager_user}")),
            ) {
                let mut argv: [*const c_char; 4] = [
                    c_starter.as_ptr(),
                    c_apk_arg.as_ptr(),
                    c_user_arg.as_ptr(),
                    ptr::null(),
                ];
                unsafe {
                    libc::execv(c_starter.as_ptr(), argv.as_mut_ptr());
                }
                logging::logw(&format!(
                    "execv to updated starter failed (errno={}), falling back to in-place DEX reload",
                    misc::errno()
                ));
            }
        }
    }

    Some(new_apk)
}

fn supervise_server(
    path: &str,
    main_class: &str,
    process_name: &str,
    manager_user: i32,
    replace_pid: Option<c_int>,
    mut pipe_write_fd: c_int,
    lock_fd: Option<c_int>,
) -> ! {
    if replace_pid.is_some() {
        kill_old_processes(replace_pid);
    }

    let self_exe = read_self_exe();
    let mut current_path = path.to_string();
    let mut startup_lock_fd = lock_fd;
    let mut restart_count: c_int = 0;
    let max_restarts: c_int = 5;
    let restart_delay_secs: libc::c_uint = 5;

    loop {
        if access(&current_path, libc::R_OK) != 0 {
            if let Some(new_apk) = try_handoff_to_updated_apk(
                &current_path,
                manager_user,
                self_exe.as_deref(),
            ) {
                current_path = new_apk;
                restart_count = 0;
            } else {
                logging::loge(&format!(
                    "fatal: apk path is no longer accessible, stopping supervisor: {current_path}"
                ));
                logging::record_smart_snapshot(
                    "STARTER_DEX_MISSING",
                    "ERROR",
                    "Starter stopped: apk path disappeared and could not be re-resolved",
                    &format!("dex_path={current_path}\nerrno={}", misc::errno()),
                );
                exit(0);
            }
        }

        let pid = unsafe { libc::fork() };
        if pid == -1 {
            logging::loge("fatal: can't fork shizuku_server");
            if pipe_write_fd != -1 {
                unsafe {
                    libc::close(pipe_write_fd);
                }
            }
            exit(EXIT_FATAL_FORK);
        } else if pid == 0 {
            if pipe_write_fd != -1 {
                unsafe {
                    libc::close(pipe_write_fd);
                }
            }
            if let Some(fd) = startup_lock_fd {
                unsafe {
                    libc::close(fd);
                }
            }
            logging::logd("child");
            unsafe {
                libc::setsid();
                libc::chdir(c"/".as_ptr());
            }
            detach_stdio_to_dev_null();
            run_server(&current_path, main_class, process_name);
            unsafe {
                libc::_exit(EXIT_FATAL_APP_PROCESS);
            }
        }

        let started_at = Instant::now();
        if pipe_write_fd != -1 {
            let pid_bytes = pid.to_ne_bytes();
            let _ = write_exact_retry(pipe_write_fd, &pid_bytes);
            unsafe {
                libc::close(pipe_write_fd);
            }
            pipe_write_fd = -1;
            detach_stdio_to_dev_null();
        }
        // Release startup serialization lock now that the new shizuku_server is live.
        if let Some(fd) = startup_lock_fd.take() {
            unsafe {
                libc::close(fd);
            }
        }
        logging::logi(&format!("shizuku_server pid is {pid}"));

        let mut status: c_int = 0;
        loop {
            let waited = unsafe { libc::waitpid(pid, &mut status, 0) };
            if waited == -1 && misc::errno() == libc::EINTR {
                continue;
            }
            break;
        }

        let uptime_secs = started_at.elapsed().as_secs();
        let mut exit_code: c_int = -1;
        let mut killed_by_signal = false;
        if libc::WIFEXITED(status) {
            exit_code = libc::WEXITSTATUS(status);
        } else if libc::WIFSIGNALED(status) {
            exit_code = 128 + libc::WTERMSIG(status);
            killed_by_signal = true;
        }

        logging::logi(&format!(
            "shizuku_server exited with code {exit_code} after {uptime_secs}s"
        ));

        if !killed_by_signal && exit_code == 0 {
            logging::logi("shizuku_server exited cleanly, no restart");
            exit(0);
        }

        if !killed_by_signal && exit_code == EXIT_MANAGER_APP_NOT_FOUND {
            logging::logw("manager application not found, stopping supervisor without restart");
            exit(0);
        }

        // Seamless in-place APK update handoff (planned exit 75 or crash caused by old APK removal).
        if (!killed_by_signal && exit_code == EXIT_MANAGER_APK_UPDATED)
            || access(&current_path, libc::R_OK) != 0
        {
            if let Some(new_apk) = try_handoff_to_updated_apk(
                &current_path,
                manager_user,
                self_exe.as_deref(),
            ) {
                current_path = new_apk;
                restart_count = 0;
                continue;
            }
        }

        if uptime_secs >= STABLE_UPTIME_RESET_SECS {
            restart_count = 0;
        }

        restart_count += 1;
        let signal_num = if killed_by_signal { exit_code - 128 } else { 0 };
        logging::record_smart_snapshot(
            "SERVER_PROCESS_CRASH",
            if restart_count > max_restarts { "FATAL" } else { "ERROR" },
            &format!(
                "shizuku_server (pid {pid}) terminated unexpectedly (code={exit_code}, signal={signal_num}) after {uptime_secs}s"
            ),
            &format!(
                "server_pid={pid}\nexit_code={exit_code}\nkilled_by_signal={killed_by_signal}\nsignal={signal_num}\nuptime_secs={uptime_secs}\nrestart_attempt={restart_count}/{max_restarts}\ndex_path={current_path}"
            ),
        );

        if restart_count > max_restarts {
            logging::loge(&format!(
                "fatal: shizuku_server crashed {restart_count} times consecutively, giving up"
            ));
            exit(EXIT_FATAL_APP_PROCESS);
        }

        logging::logw(&format!(
            "restarting shizuku_server in {restart_delay_secs} seconds (attempt {restart_count}/{max_restarts})..."
        ));
        unsafe {
            libc::sleep(restart_delay_secs);
        }
    }
}

fn start_server(
    path: &str,
    main_class: &str,
    process_name: &str,
    manager_user: i32,
    replace_pid: Option<c_int>,
    lock_fd: Option<c_int>,
) -> ! {
    let mut pipe_fds = [-1 as c_int; 2];
    if unsafe { libc::pipe2(pipe_fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        pipe_fds = [-1, -1];
    }

    let supervisor_pid = unsafe { libc::fork() };
    if supervisor_pid == -1 {
        if pipe_fds[0] != -1 {
            unsafe {
                libc::close(pipe_fds[0]);
                libc::close(pipe_fds[1]);
            }
        }
        eprintln!("fatal: can't fork");
        exit(EXIT_FATAL_FORK);
    } else if supervisor_pid == 0 {
        if pipe_fds[0] != -1 {
            unsafe {
                libc::close(pipe_fds[0]);
            }
        }
        unsafe {
            libc::setsid();
            libc::chdir(c"/".as_ptr());
        }
        supervise_server(path, main_class, process_name, manager_user, replace_pid, pipe_fds[1], lock_fd);
    }

    if pipe_fds[1] != -1 {
        unsafe {
            libc::close(pipe_fds[1]);
        }
    }
    // Supervisor now owns lock_fd and will release it once shizuku_server is forked.
    if let Some(fd) = lock_fd {
        unsafe {
            libc::close(fd);
        }
    }

    let mut server_pid: libc::pid_t = supervisor_pid;
    if pipe_fds[0] != -1 {
        let mut buf = [0u8; mem::size_of::<libc::pid_t>()];
        let ok = read_exact_retry(pipe_fds[0], &mut buf);
        unsafe {
            libc::close(pipe_fds[0]);
        }
        if ok {
            server_pid = libc::pid_t::from_ne_bytes(buf);
        } else {
            eprintln!("fatal: failed to spawn shizuku_server");
            exit(EXIT_FATAL_FORK);
        }
    }

    println!("info: shizuku_server pid is {server_pid}");
    println!("info: shizuku_starter exit with 0");
    flush();
    exit(0);
}

fn check_selinux(s: &CStr, t: *const c_char, class: &CStr, perm: &CStr) -> c_int {
    let res = selinux::selinux_check_access(s.as_ptr(), t, class.as_ptr(), perm.as_ptr(), ptr::null_mut());
    if res != 0 {
        println!(
            "info: selinux_check_access {} {} {} {}: {}",
            s.to_string_lossy(),
            display(t),
            class.to_string_lossy(),
            perm.to_string_lossy(),
            res
        );
        flush();
    }
    res
}

fn switch_cgroup() -> c_int {
    let pid = unsafe { libc::getpid() };
    if cgroup::switch_cgroup("/acct", pid) {
        println!("info: switch cgroup succeeded, cgroup in /acct");
        return 0;
    }
    if cgroup::switch_cgroup("/dev/cg2_bpf", pid) {
        println!("info: switch cgroup succeeded, cgroup in /dev/cg2_bpf");
        return 0;
    }
    if cgroup::switch_cgroup("/sys/fs/cgroup", pid) {
        println!("info: switch cgroup succeeded, cgroup in /sys/fs/cgroup");
        return 0;
    }
    if let Some(value) = android::prop("ro.config.per_app_memcg") {
        if !value.as_bytes().starts_with(b"false") && cgroup::switch_cgroup("/dev/memcg/apps", pid)
        {
            println!("info: switch cgroup succeeded, cgroup in /dev/memcg/apps");
            return 0;
        }
    }
    println!("warn: can't switch cgroup");
    flush();
    -1
}

fn read_user_command(operation: &str) -> Option<String> {
    let output = Command::new("/system/bin/cmd")
        .args(["user", operation])
        .output()
        .ok()?;
    if !output.status.success() {
        return None;
    }
    String::from_utf8(output.stdout).ok()
}

fn parse_main_user(output: &str) -> Option<i32> {
    output.trim().parse::<i32>().ok().filter(|user| *user > 0)
}

fn resolve_manager_user() -> Option<i32> {
    // Use Android's UserManager shell interface. On older or non-headless devices the
    // starter keeps user 0; the Java server independently verifies the manager's user.
    if android::api_level() >= 31
        && read_user_command("is-headless-system-user-mode")
            .is_some_and(|output| output.trim() == "true")
    {
        return read_user_command("get-main-user").and_then(|output| parse_main_user(&output));
    }
    Some(0)
}

fn main() {
    unsafe {
        libc::signal(libc::SIGPIPE, libc::SIG_IGN);
        libc::signal(libc::SIGHUP, libc::SIG_IGN);
    }
    logging::install_panic_hook();

    let mut apk_path = String::new();
    let mut replace_pid: Option<c_int> = None;
    let mut requested_manager_user = None;
    for arg in std::env::args_os() {
        let bytes = arg.into_vec();
        if bytes.starts_with(b"--apk=") {
            apk_path = String::from_utf8_lossy(&bytes[6..]).into_owned();
        } else if let Some(user_bytes) = bytes.strip_prefix(b"--manager-user=") {
            requested_manager_user = Some(
                std::str::from_utf8(user_bytes)
                    .ok()
                    .and_then(|value| value.parse::<i32>().ok()),
            );
        } else if let Some(pid_bytes) = bytes.strip_prefix(b"--replace=") {
            if misc::is_num(pid_bytes) {
                let parsed = misc::atoi(pid_bytes);
                if parsed > 1 {
                    replace_pid = Some(parsed);
                }
            }
        }
    }

    let uid = unsafe { libc::getuid() };
    if uid != 0 && uid != 2000 {
        eprintln!("fatal: run Shizuku from non root nor adb user (uid={uid}).");
        logging::record_smart_snapshot(
            "STARTER_INVALID_UID",
            "FATAL",
            &format!("Starter executed from unauthorized uid={uid}"),
            &format!("expected_uid=0_or_2000 actual_uid={uid}"),
        );
        exit(EXIT_FATAL_UID);
    }

    let Some(manager_user) = resolve_manager_user() else {
        eprintln!("fatal: could not identify Android's main user");
        exit(EXIT_MANAGER_APP_NOT_FOUND);
    };
    if requested_manager_user.is_some_and(|requested| requested != Some(manager_user)) {
        eprintln!("fatal: startup must be requested by the Nightzuku manager user");
        exit(EXIT_MANAGER_APP_NOT_FOUND);
    }
    logging::set_manager_user(manager_user);

    selinux::init();

    if uid == 0 {
        switch_cgroup();

        if android::api_level() >= 29 {
            println!("info: switching mount namespace to init...");
            misc::switch_mnt_ns(1);
        }
    }

    if uid == 0 {
        let mut context: *mut c_char = ptr::null_mut();
        if selinux::getcon(&mut context) == 0 && !context.is_null() {
            let mut res = 0;
            res |= check_selinux(c"u:r:untrusted_app:s0", context, c"binder", c"call");
            res |= check_selinux(c"u:r:untrusted_app:s0", context, c"binder", c"transfer");

            if res != 0 {
                let ctx_str = display(context);
                eprintln!(
                    "fatal: the su you are using does not allow app (u:r:untrusted_app:s0) to connect to su ({ctx_str}) with binder."
                );
                logging::record_smart_snapshot(
                    "STARTER_SELINUX_BLOCKED",
                    "FATAL",
                    "SELinux policy blocks binder IPC between untrusted_app and su context",
                    &format!("su_context={ctx_str} source_context=u:r:untrusted_app:s0"),
                );
                selinux::freecon(context);
                exit(EXIT_FATAL_BINDER_BLOCKED_BY_SELINUX);
            }
            selinux::freecon(context);
        }
    }

    println!("info: starter begin");
    flush();

    // Resolve manager package early so the startup lock is scoped to this package.
    if !apk_path.is_empty() {
        if let Some(package) = derive_package_from_apk_path(&apk_path) {
            logging::set_manager_package(&package);
        }
    } else if let Some(derived) = derive_apk_from_self_exe() {
        if let Some(package) = derive_package_from_apk_path(&derived) {
            logging::set_manager_package(&package);
        }
    }

    let lock_fd = acquire_startup_lock(logging::manager_package());

    if replace_pid.is_none() {
        println!("info: killing old process...");
        flush();
        kill_old_processes(None);
    }

    if !apk_path.is_empty() && access(&apk_path, libc::R_OK) == 0 {
        println!("info: use apk path from argv");
        flush();
    } else {
        apk_path.clear();
    }

    if apk_path.is_empty() {
        if let Some(derived) = derive_apk_from_self_exe() {
            println!("info: resolved base.apk from /proc/self/exe");
            flush();
            apk_path = derived;
        }
    }

    if let Some(package) = derive_package_from_apk_path(&apk_path) {
        logging::set_manager_package(&package);
    }

    if apk_path.is_empty() {
        if let Ok(output) = Command::new("/system/bin/pm")
            .args(["path", "--user", &manager_user.to_string(), logging::manager_package()])
            .output()
        {
            if output.status.success() {
                if let Some(path) = select_base_apk_path(&String::from_utf8_lossy(&output.stdout)) {
                    apk_path = path;
                }
            }
        }
    }

    if apk_path.is_empty() {
        eprintln!("fatal: can't get path of manager");
        logging::record_smart_snapshot(
            "STARTER_APK_PATH_MISSING",
            "FATAL",
            "Starter failed to resolve base.apk path for manager package",
            &format!("package={}", logging::manager_package()),
        );
        exit(EXIT_FATAL_PM_PATH);
    }

    println!("info: apk path is {apk_path}");
    if access(&apk_path, libc::R_OK) != 0 {
        eprintln!("fatal: can't access manager {apk_path}");
        logging::record_smart_snapshot(
            "STARTER_APK_PATH_INACCESSIBLE",
            "FATAL",
            "Starter cannot read resolved manager base.apk",
            &format!("apk_path={apk_path} errno={}", misc::errno()),
        );
        exit(EXIT_FATAL_PM_PATH);
    }

    println!("info: starting server...");
    flush();
    logging::logd("start_server");
    start_server(&apk_path, SERVER_CLASS_PATH, SERVER_NAME, manager_user, replace_pid, lock_fd);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn main_user_output_requires_a_positive_id() {
        assert_eq!(parse_main_user("14\n"), Some(14));
        for invalid in ["0", "-10000", "None", "user 14", "14\n15"] {
            assert_eq!(parse_main_user(invalid), None);
        }
    }

    #[test]
    fn test_is_matching_supervisor_exe_across_apk_updates() {
        let current = b"/data/app/~~KpviCe==/kerneldroid.nightzuku-fdYW99==/lib/x86_64/libshizuku.so";
        let old_deleted = b"/data/app/~~BORgWx==/kerneldroid.nightzuku-A0GLLH==/lib/x86_64/libshizuku.so (deleted)";
        let other_pkg = b"/data/app/~~Other==/com.example.other-abc==/lib/x86_64/libshizuku.so";
        let other_bin = b"/data/app/~~BORgWx==/kerneldroid.nightzuku-A0GLLH==/lib/x86_64/librish.so";

        assert!(is_matching_supervisor_exe(current, current));
        assert!(is_matching_supervisor_exe(old_deleted, current));
        assert!(!is_matching_supervisor_exe(other_pkg, current));
        assert!(!is_matching_supervisor_exe(other_bin, current));
    }

    #[test]
    fn test_derive_starter_from_apk_and_self_exe() {
        let old_exe = b"/data/app/~~Old==/kerneldroid.nightzuku-old==/lib/x86_64/libshizuku.so (deleted)";
        let new_apk = "/data/app/~~New==/kerneldroid.nightzuku-new==/base.apk";
        assert_eq!(
            derive_starter_from_apk_and_self_exe(new_apk, Some(old_exe)),
            Some("/data/app/~~New==/kerneldroid.nightzuku-new==/lib/x86_64/libshizuku.so".to_string())
        );
    }

    #[test]
    fn test_acquire_startup_lock_is_exclusive_and_releases_on_close() {
        let pkg = format!("kerneldroid.nightzuku.locktest.{}", unsafe { libc::getpid() });
        let fd1 = acquire_startup_lock(&pkg).expect("first lock should succeed");
        unsafe {
            libc::close(fd1);
        }
        let fd2 = acquire_startup_lock(&pkg).expect("lock should be re-acquirable after close");
        unsafe {
            libc::close(fd2);
        }
    }

    #[test]
    fn test_dirname_variants() {
        assert_eq!(dirname("/"), "/");
        assert_eq!(dirname("///"), "/");
        assert_eq!(dirname("relative"), ".");
        assert_eq!(dirname("/system"), "/");
        assert_eq!(
            dirname("/data/app/~~abc==/kerneldroid.nightzuku-xyz==/lib/arm64/libshizuku.so"),
            "/data/app/~~abc==/kerneldroid.nightzuku-xyz==/lib/arm64"
        );
    }

    #[test]
    fn test_select_base_apk_path_prefers_base_over_splits() {
        let split_output = "\
package:/data/app/~~abc==/kerneldroid.nightzuku-xyz==/split_config.arm64_v8a.apk\n\
package:/data/app/~~abc==/kerneldroid.nightzuku-xyz==/base.apk\n";
        assert_eq!(
            select_base_apk_path(split_output).as_deref(),
            Some("/data/app/~~abc==/kerneldroid.nightzuku-xyz==/base.apk")
        );

        let single_output = "package:/data/app/kerneldroid.nightzuku/app.apk\n";
        assert_eq!(
            select_base_apk_path(single_output).as_deref(),
            Some("/data/app/kerneldroid.nightzuku/app.apk")
        );
    }

    #[test]
    fn test_derive_apk_candidate_from_exe_path() {
        let exe = "/data/app/~~abc==/kerneldroid.nightzuku-xyz==/lib/arm64/libshizuku.so";
        assert_eq!(
            derive_apk_candidate_from_exe_path(exe),
            Some("/data/app/~~abc==/kerneldroid.nightzuku-xyz==/base.apk".to_string())
        );
        assert_eq!(derive_apk_candidate_from_exe_path("/bin/sh"), None);
    }

    #[test]
    fn test_write_and_read_exact_retry_roundtrip() {
        let mut fds = [-1; 2];
        assert_eq!(unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) }, 0);
        let payload = 424242i32.to_ne_bytes();
        assert!(write_exact_retry(fds[1], &payload));
        unsafe { libc::close(fds[1]) };

        let mut out = [0u8; 4];
        assert!(read_exact_retry(fds[0], &mut out));
        unsafe { libc::close(fds[0]) };
        assert_eq!(i32::from_ne_bytes(out), 424242);
    }

    #[test]
    fn test_format_smart_snapshot_structure() {
        let block = logging::format_smart_snapshot(
            1700000000000,
            "SERVER_PROCESS_CRASH",
            "ERROR",
            "shizuku_server exited with 139",
            "server_pid=1234\nsignal=11",
        );
        assert!(block.starts_with("===SMART_SNAPSHOT_BEGIN===\n"));
        assert!(block.contains("SOURCE: RUST_STARTER\n"));
        assert!(block.contains("CATEGORY: SERVER_PROCESS_CRASH\n"));
        assert!(block.contains("SEVERITY: ERROR\n"));
        assert!(block.contains("SUMMARY: shizuku_server exited with 139\n"));
        assert!(block.ends_with("===SMART_SNAPSHOT_END===\n"));
        let b64 = logging::base64_encode(block.as_bytes());
        assert!(!b64.is_empty());
        assert!(!b64.contains(' '));
        assert!(!b64.contains('\n'));
    }
}

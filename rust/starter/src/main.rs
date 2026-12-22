mod android;
mod cgroup;
mod handoff;
mod lock;
mod logging;
mod misc;
mod proc_scan;
mod selinux;
mod session;
mod startup;

use std::ffi::{CStr, CString, c_char, c_int};
use std::fs::File;
use std::io::Write;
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

fn display(value: *const c_char) -> String {
    if value.is_null() {
        return "(null)".to_string();
    }
    unsafe { CStr::from_ptr(value) }
        .to_string_lossy()
        .into_owned()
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
        argv.push(c_arg(
            "-XjdwpOptions:transport=dt_android_adb,suspend=n,server=y",
        ));
    } else {
        argv.push(c_arg(
            "-agentlib:jdwp=transport=dt_android_adb,suspend=n,server=y",
        ));
    }
}

fn build_server_argv(
    dex_path: &str,
    lib_path: &str,
    main_class: &str,
    process_name: &str,
    compact_cmdline: bool,
) -> Vec<CString> {
    let mut argv = Vec::with_capacity(8);
    argv.push(c_arg("/system/bin/app_process"));
    if !compact_cmdline {
        argv.push(c_arg(&format!("-Djava.class.path={dex_path}")));
        argv.push(c_arg(&format!("-Dshizuku.library.path={lib_path}")));
    }
    #[cfg(debug_assertions)]
    push_debug_vm_params(&mut argv);
    argv.push(c_arg("/system/bin"));
    argv.push(c_arg(&format!("--nice-name={process_name}")));
    argv.push(c_arg(main_class));
    #[cfg(debug_assertions)]
    argv.push(c_arg("--debug"));
    argv
}

fn run_server(
    dex_path: &str,
    main_class: &str,
    process_name: &str,
    mut startup: Option<File>,
) -> ! {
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

    let lib_path = format!("{}/lib/{}", handoff::dirname(dex_path), ABI);

    // On Samsung One UI, vendor media libraries copy /proc/self/cmdline into a ~256-byte
    // stack buffer (Genymobile/scrcpy#7169). CLASSPATH is already exported above, so moving
    // shizuku.library.path to SHIZUKU_LIBRARY_PATH keeps shizuku_server's argv compact.
    let compact_cmdline = if android::is_one_ui() {
        match CString::new(lib_path.as_str()) {
            Ok(lib_cstr) => {
                // SAFETY: Both pointers are valid NUL-terminated C strings; called in the
                // single-threaded forked child immediately before execv.
                unsafe { libc::setenv(c"SHIZUKU_LIBRARY_PATH".as_ptr(), lib_cstr.as_ptr(), 1) == 0 }
            }
            Err(_) => false,
        }
    } else {
        false
    };

    let argv = build_server_argv(
        dex_path,
        &lib_path,
        main_class,
        process_name,
        compact_cmdline,
    );
    let mut argv_ptrs: Vec<*const c_char> = argv.iter().map(|entry| entry.as_ptr()).collect();
    argv_ptrs.push(ptr::null());

    logging::logd("exec app_process");

    if let Some(pipe) = &mut startup {
        let _ = pipe.write_all(&std::process::id().to_ne_bytes());
    }
    // SAFETY: argv points to live C strings and ends with a null pointer.
    unsafe { libc::execv(argv_ptrs[0], argv_ptrs.as_ptr()) };
    let errno = misc::errno();
    if let Some(mut pipe) = startup {
        let _ = pipe.write_all(&[EXIT_FATAL_APP_PROCESS as u8]);
    }
    logging::record_smart_snapshot(
        "STARTER_EXECVP",
        "FATAL",
        "Failed to exec /system/bin/app_process",
        &format!("dex_path={dex_path} main_class={main_class} errno={errno}"),
    );
    exit(EXIT_FATAL_APP_PROCESS);
}

fn supervise_server(
    path: &str,
    main_class: &str,
    process_name: &str,
    manager_user: i32,
    replace_pid: Option<c_int>,
    startup: File,
    lock_fd: File,
) -> ! {
    if replace_pid.is_some() {
        proc_scan::kill_old_processes(replace_pid, SERVER_NAME);
    }

    let self_exe = proc_scan::read_self_exe();
    let mut current_path = path.to_string();
    let mut startup_lock_fd = Some(lock_fd);
    let mut startup = Some(startup);
    let mut restart_count: c_int = 0;
    let max_restarts: c_int = 5;
    let restart_delay_secs: libc::c_uint = 5;

    loop {
        if handoff::access(&current_path, libc::R_OK) != 0 {
            if let Some(new_apk) = handoff::try_handoff_to_updated_apk(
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

        // A missing channel disables offline actions without breaking ordinary startup.
        let channel = if unsafe { libc::geteuid() } == 2000 {
            session::channel().ok()
        } else {
            None
        };
        let apk_identity = std::fs::metadata(&current_path).ok();
        let pid = unsafe { libc::fork() };
        if pid == -1 {
            logging::loge("fatal: can't fork shizuku_server");
            exit(EXIT_FATAL_FORK);
        } else if pid == 0 {
            // Keep the close-on-exec lock in this child until exec or failure.
            logging::logd("child");
            unsafe {
                libc::setsid();
                libc::chdir(c"/".as_ptr());
            }
            detach_stdio_to_dev_null();
            // SAFETY: the forked native child is single-threaded.
            unsafe { std::env::remove_var("NIGHTZUKU_SESSION_FDS") };
            if let Some((_, client)) = &channel {
                if let Err(error) = client.inherit() {
                    logging::logw(&format!("session channel unavailable: {error}"));
                }
            }
            run_server(&current_path, main_class, process_name, startup);
        }

        let supervisor = channel.map(|(parent, _)| parent);
        let started_at = Instant::now();
        if let Some(writer) = startup.take() {
            drop(writer);
            detach_stdio_to_dev_null();
        }
        drop(startup_lock_fd.take());
        logging::logi(&format!("shizuku_server pid is {pid}"));

        let mut status: c_int = 0;
        loop {
            let waited = unsafe { libc::waitpid(pid, &mut status, 0) };
            if waited == pid {
                break;
            }
            let error = std::io::Error::last_os_error();
            if error.kind() != std::io::ErrorKind::Interrupted {
                logging::loge(&format!("waitpid({pid}) failed: {error}"));
                exit(EXIT_FATAL_APP_PROCESS);
            }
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

        if let Some(duration) = session::timeout(exit_code) {
            use std::os::unix::fs::MetadataExt;
            let Some(parent) = supervisor else { exit(0) };
            if !parent.wait(duration).unwrap_or(false) {
                exit(0);
            }
            // A normal start may replace this supervisor. Serialize the next fork with it.
            let Some(lock) = lock::acquire_startup_lock(logging::manager_package()) else {
                exit(0)
            };
            let (Some(old), Ok(now)) = (apk_identity, std::fs::metadata(&current_path)) else {
                exit(0)
            };
            if (old.dev(), old.ino(), old.ctime(), old.ctime_nsec())
                != (now.dev(), now.ino(), now.ctime(), now.ctime_nsec())
            {
                logging::logw("ending offline session after APK change");
                exit(0);
            }
            startup_lock_fd = Some(lock);
            continue;
        }

        // Seamless in-place APK update handoff (planned exit 75 or crash caused by old APK removal).
        if (!killed_by_signal && exit_code == EXIT_MANAGER_APK_UPDATED)
            || handoff::access(&current_path, libc::R_OK) != 0
        {
            if let Some(new_apk) = handoff::try_handoff_to_updated_apk(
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
            if restart_count > max_restarts {
                "FATAL"
            } else {
                "ERROR"
            },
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
        std::thread::sleep(Duration::from_secs(restart_delay_secs.into()));
    }
}

fn start_server(
    path: &str,
    main_class: &str,
    process_name: &str,
    manager_user: i32,
    replace_pid: Option<c_int>,
    lock_fd: File,
) -> ! {
    let (reader, writer) = startup::channel().unwrap_or_else(|error| {
        eprintln!("fatal: cannot open startup channel: {error}");
        exit(EXIT_FATAL_FORK)
    });

    let supervisor_pid = unsafe { libc::fork() };
    if supervisor_pid == -1 {
        eprintln!("fatal: can't fork");
        exit(EXIT_FATAL_FORK);
    } else if supervisor_pid == 0 {
        drop(reader);
        unsafe {
            libc::setsid();
            libc::chdir(c"/".as_ptr());
        }
        supervise_server(
            path,
            main_class,
            process_name,
            manager_user,
            replace_pid,
            writer,
            lock_fd,
        );
    }

    drop(writer);
    drop(lock_fd);
    let server_pid = startup::await_exec(reader, Duration::from_secs(15)).unwrap_or_else(|error| {
        eprintln!("fatal: cannot confirm shizuku_server startup: {error}");
        exit(EXIT_FATAL_APP_PROCESS)
    });

    println!("info: shizuku_server pid is {server_pid}");
    println!("info: shizuku_starter exit with 0");
    flush();
    exit(0);
}

fn check_selinux(s: &CStr, t: *const c_char, class: &CStr, perm: &CStr) -> c_int {
    let res = selinux::selinux_check_access(
        s.as_ptr(),
        t,
        class.as_ptr(),
        perm.as_ptr(),
        ptr::null_mut(),
    );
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

const USER_FLAG_ADMIN: u32 = 0x0000_0002;
const USER_FLAG_GUEST: u32 = 0x0000_0004;
const USER_FLAG_RESTRICTED: u32 = 0x0000_0008;
const USER_FLAG_MANAGED_PROFILE: u32 = 0x0000_0020;
const USER_FLAG_DISABLED: u32 = 0x0000_0040;
const USER_FLAG_EPHEMERAL: u32 = 0x0000_0100;
const USER_FLAG_DEMO: u32 = 0x0000_0200;
const USER_FLAG_FULL: u32 = 0x0000_0400;
const USER_FLAG_PROFILE: u32 = 0x0000_1000;
const USER_FLAG_MAIN: u32 = 0x0000_4000;
const REQUIRED_FALLBACK_ADMIN_FLAGS: u32 = USER_FLAG_FULL | USER_FLAG_ADMIN;
const DISALLOWED_FALLBACK_ADMIN_FLAGS: u32 = USER_FLAG_PROFILE
    | USER_FLAG_MANAGED_PROFILE
    | USER_FLAG_GUEST
    | USER_FLAG_RESTRICTED
    | USER_FLAG_DISABLED
    | USER_FLAG_EPHEMERAL
    | USER_FLAG_DEMO;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MainUserLookup {
    User(i32),
    None,
    Invalid,
}

fn run_user_command(operation: &str) -> Option<(bool, String, String)> {
    let output = Command::new("/system/bin/cmd")
        .args(["user", operation])
        .output()
        .ok()?;
    let stdout = String::from_utf8(output.stdout).ok()?;
    let stderr = String::from_utf8_lossy(&output.stderr).into_owned();
    Some((output.status.success(), stdout, stderr))
}

fn read_user_command(operation: &str) -> Option<String> {
    let (success, stdout, _) = run_user_command(operation)?;
    if !success {
        return None;
    }
    Some(stdout)
}

fn parse_main_user(output: &str) -> Option<i32> {
    output.trim().parse::<i32>().ok().filter(|user| *user > 0)
}

fn classify_main_user_output(success: bool, stdout: &str, stderr: &str) -> MainUserLookup {
    let trimmed = stdout.trim();
    match (success, parse_main_user(trimmed)) {
        (true, Some(user)) => MainUserLookup::User(user),
        (_, _)
            if trimmed == "None"
                || trimmed == "-10000"
                || (!success
                    && (trimmed.contains("Unknown command")
                        || stderr.contains("Unknown command"))) =>
        {
            MainUserLookup::None
        }
        _ => MainUserLookup::Invalid,
    }
}

fn parse_user_list(output: &str) -> Vec<(i32, u32)> {
    output
        .lines()
        .filter_map(|line| {
            let (_, rest) = line.split_once("UserInfo{")?;
            let (info, _) = rest.split_once('}')?;
            let (id_str, after_id) = info.split_once(':')?;
            let (_, flags_str) = after_id.rsplit_once(':')?;
            let id = id_str.trim().parse::<i32>().ok()?;
            let flags = u32::from_str_radix(flags_str.trim(), 16).ok()?;
            Some((id, flags))
        })
        .collect()
}

fn select_headless_fallback_user(users: &[(i32, u32)]) -> Option<i32> {
    if let Some((id, _)) = users
        .iter()
        .copied()
        .filter(|&(id, flags)| {
            id > 0 && (flags & USER_FLAG_MAIN) != 0 && (flags & USER_FLAG_DISABLED) == 0
        })
        .min_by_key(|&(id, _)| id)
    {
        return Some(id);
    }

    users
        .iter()
        .copied()
        .filter(|&(id, flags)| {
            id > 0
                && (flags & REQUIRED_FALLBACK_ADMIN_FLAGS) == REQUIRED_FALLBACK_ADMIN_FLAGS
                && (flags & DISALLOWED_FALLBACK_ADMIN_FLAGS) == 0
        })
        .min_by_key(|&(id, _)| id)
        .map(|(id, _)| id)
}

fn resolve_manager_user() -> Option<i32> {
    // Use Android's UserManager shell interface. On older or non-headless devices the
    // starter keeps user 0; the Java server independently verifies the manager's user.
    if android::api_level() >= 31
        && read_user_command("is-headless-system-user-mode")
            .is_some_and(|output| output.trim() == "true")
    {
        let (success, stdout, stderr) = run_user_command("get-main-user")?;
        return match classify_main_user_output(success, &stdout, &stderr) {
            MainUserLookup::User(user) => Some(user),
            MainUserLookup::None => read_user_command("list")
                .map(|output| parse_user_list(&output))
                .and_then(|users| select_headless_fallback_user(&users)),
            MainUserLookup::Invalid => None,
        };
    }
    Some(0)
}

fn main() {
    unsafe {
        libc::signal(libc::SIGPIPE, libc::SIG_IGN);
        libc::signal(libc::SIGHUP, libc::SIG_IGN);
    }
    logging::install_panic_hook();

    let args = handoff::parse_starter_args(std::env::args_os());
    let mut apk_path = args.apk_path;
    let replace_pid = args.replace_pid;
    let requested_manager_user = args.requested_manager_user;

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

    if !apk_path.is_empty() && handoff::access(&apk_path, libc::R_OK) == 0 {
        println!("info: use apk path from argv");
        flush();
    } else {
        apk_path.clear();
    }

    if apk_path.is_empty() {
        if let Some(derived) = handoff::derive_apk_from_self_exe() {
            println!("info: resolved base.apk from /proc/self/exe");
            flush();
            apk_path = derived;
        }
    }

    if let Some(package) = handoff::derive_package_from_apk_path(&apk_path) {
        logging::set_manager_package(&package);
    }

    if apk_path.is_empty() {
        if let Some(path) = handoff::resolve_current_apk_path(manager_user) {
            apk_path = path;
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
    if handoff::access(&apk_path, libc::R_OK) != 0 {
        eprintln!("fatal: can't access manager {apk_path}");
        logging::record_smart_snapshot(
            "STARTER_APK_PATH_INACCESSIBLE",
            "FATAL",
            "Starter cannot read resolved manager base.apk",
            &format!("apk_path={apk_path} errno={}", misc::errno()),
        );
        exit(EXIT_FATAL_PM_PATH);
    }

    // Validate the replacement and serialize starts before disturbing a running server.
    let Some(lock_fd) = lock::acquire_startup_lock(logging::manager_package()) else {
        eprintln!("fatal: startup lock unavailable or busy");
        exit(EXIT_FATAL_FORK);
    };
    if replace_pid.is_none() {
        println!("info: killing old process...");
        flush();
        proc_scan::kill_old_processes(None, SERVER_NAME);
    }

    println!("info: starting server...");
    flush();
    logging::logd("start_server");
    start_server(
        &apk_path,
        SERVER_CLASS_PATH,
        SERVER_NAME,
        manager_user,
        replace_pid,
        lock_fd,
    );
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
    fn classify_main_user_distinguishes_absent_from_invalid() {
        assert_eq!(
            classify_main_user_output(true, "14\n", ""),
            MainUserLookup::User(14)
        );
        assert_eq!(
            classify_main_user_output(false, "None\n", ""),
            MainUserLookup::None
        );
        assert_eq!(
            classify_main_user_output(true, "-10000\n", ""),
            MainUserLookup::None
        );
        assert_eq!(
            classify_main_user_output(false, "", "Unknown command: get-main-user\n"),
            MainUserLookup::None
        );
        assert_eq!(
            classify_main_user_output(true, "0\n", ""),
            MainUserLookup::Invalid
        );
        assert_eq!(
            classify_main_user_output(false, "", "SecurityException\n"),
            MainUserLookup::Invalid
        );
    }

    #[test]
    fn headless_fallback_selects_full_admin_when_main_user_is_unset() {
        let googlebook_users = "\
Users:
\tUserInfo{0:System User:811} running
\tUserInfo{10:Owner:c13} running
\tUserInfo{11:Work profile:1030} running
";
        let parsed = parse_user_list(googlebook_users);
        assert_eq!(parsed, vec![(0, 0x811), (10, 0xc13), (11, 0x1030)]);
        assert_eq!(select_headless_fallback_user(&parsed), Some(10));

        // Display names containing colons still parse flags accurately.
        let colon_name = "\tUserInfo{12:Owner: Desk:412} running\n";
        assert_eq!(parse_user_list(colon_name), vec![(12, 0x412)]);
        assert_eq!(select_headless_fallback_user(&[(12, 0x412)]), Some(12));

        // Multiple full admins deterministically pick lowest ID; FLAG_MAIN wins if present.
        assert_eq!(
            select_headless_fallback_user(&[(0, 0x811), (12, 0x412), (10, 0x412)]),
            Some(10)
        );
        assert_eq!(
            select_headless_fallback_user(&[(0, 0x811), (10, 0x412), (14, 0x4412)]),
            Some(14)
        );

        // Non-admin, profile, guest, restricted, disabled, and ephemeral users fail closed.
        let ineligible = [
            (0, 0x813),   // headless system
            (11, 0x1030), // managed profile
            (12, 0x410),  // non-admin full secondary
            (13, 0x514),  // ephemeral guest
            (14, 0x452),  // disabled admin
            (15, 0x1402), // profile bit set
        ];
        assert_eq!(select_headless_fallback_user(&ineligible), None);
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

    #[test]
    fn test_build_server_argv_compact_keeps_cmdline_under_oneui_limit() {
        let dex_path = "/data/app/~~abcdefghijklmnopqrstuv==/kerneldroid.nightzuku-1234567890abcdefghij==/base.apk";
        let lib_path = "/data/app/~~abcdefghijklmnopqrstuv==/kerneldroid.nightzuku-1234567890abcdefghij==/lib/arm64";

        let standard = build_server_argv(dex_path, lib_path, SERVER_CLASS_PATH, SERVER_NAME, false);
        let standard_strs: Vec<&str> = standard.iter().map(|s| s.to_str().unwrap()).collect();
        assert!(standard_strs.contains(&format!("-Djava.class.path={dex_path}").as_str()));
        assert!(standard_strs.contains(&format!("-Dshizuku.library.path={lib_path}").as_str()));

        let compact = build_server_argv(dex_path, lib_path, SERVER_CLASS_PATH, SERVER_NAME, true);
        let compact_strs: Vec<&str> = compact.iter().map(|s| s.to_str().unwrap()).collect();
        assert!(
            !compact_strs
                .iter()
                .any(|s| s.starts_with("-Djava.class.path="))
        );
        assert!(
            !compact_strs
                .iter()
                .any(|s| s.starts_with("-Dshizuku.library.path="))
        );
        assert!(compact_strs.contains(&"--nice-name=shizuku_server"));
        assert!(compact_strs.contains(&SERVER_CLASS_PATH));

        let cmdline_bytes: usize = compact.iter().map(|s| s.as_bytes_with_nul().len()).sum();
        assert!(
            cmdline_bytes < 256,
            "compact server cmdline ({cmdline_bytes} bytes) must stay below 256 bytes"
        );
    }
}

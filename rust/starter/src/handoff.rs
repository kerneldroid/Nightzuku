use std::ffi::{CString, OsString, c_char, c_int};
use std::os::unix::ffi::OsStringExt;
use std::process::Command;
use std::ptr;

use crate::{logging, misc, proc_scan};

#[derive(Debug, Default, PartialEq, Eq)]
pub(crate) struct StarterArgs {
    pub(crate) apk_path: String,
    pub(crate) replace_pid: Option<c_int>,
    pub(crate) requested_manager_user: Option<Option<i32>>,
}

pub(crate) fn parse_starter_args<I>(args: I) -> StarterArgs
where
    I: IntoIterator<Item = OsString>,
{
    let mut parsed = StarterArgs::default();
    for arg in args {
        let bytes = arg.into_vec();
        if bytes.starts_with(b"--apk=") {
            parsed.apk_path = String::from_utf8_lossy(&bytes[6..]).into_owned();
        } else if let Some(user_bytes) = bytes.strip_prefix(b"--manager-user=") {
            parsed.requested_manager_user = Some(
                std::str::from_utf8(user_bytes)
                    .ok()
                    .and_then(|value| value.parse::<i32>().ok()),
            );
        } else if let Some(pid_bytes) = bytes.strip_prefix(b"--replace=") {
            if misc::is_num(pid_bytes) {
                parsed.replace_pid = std::str::from_utf8(pid_bytes)
                    .ok()
                    .and_then(|value| value.parse().ok())
                    .filter(|&pid| pid > 1);
            }
        }
    }
    parsed
}

pub(crate) fn dirname(path: &str) -> String {
    if !path.is_empty() && path.bytes().all(|byte| byte == b'/') {
        return "/".to_string();
    }
    let trimmed = path.trim_end_matches('/');
    match trimmed.rfind('/') {
        None => ".".to_string(),
        Some(0) => "/".to_string(),
        Some(index) => {
            let head = trimmed[..index].trim_end_matches('/');
            if head.is_empty() {
                "/".to_string()
            } else {
                head.to_string()
            }
        }
    }
}

pub(crate) fn access(path: &str, mode: c_int) -> c_int {
    let Ok(path) = CString::new(path) else {
        return -1;
    };
    unsafe { libc::access(path.as_ptr(), mode) }
}

pub(crate) fn derive_apk_candidate_from_exe_path(exe_str: &str) -> Option<String> {
    let abi_dir = dirname(exe_str);
    let lib_dir = dirname(&abi_dir);
    let app_dir = dirname(&lib_dir);
    if app_dir.is_empty() || app_dir == "." || app_dir == "/" {
        return None;
    }
    Some(format!("{app_dir}/base.apk"))
}

/// Extracts the package id from `/data/app/<pkg>-<hash>/base.apk` (or the legacy
/// `/data/app/<pkg>/base.apk`) so stealth builds do not depend on a compile-time id.
pub(crate) fn derive_package_from_apk_path(apk_path: &str) -> Option<String> {
    let parent = dirname(apk_path);
    let name = parent.rsplit('/').next()?;
    let package = name.split('-').next()?;
    if package.contains('.') && !package.is_empty() {
        Some(package.to_string())
    } else {
        None
    }
}

pub(crate) fn select_base_apk_path(pm_stdout: &str) -> Option<String> {
    let mut first_apk: Option<&str> = None;
    for line in pm_stdout.lines() {
        let trimmed = line.trim();
        let Some(path) = trimmed.strip_prefix("package:").map(str::trim) else {
            continue;
        };
        if !path.starts_with('/') || !path.ends_with(".apk") || path.chars().any(char::is_control) {
            continue;
        }
        if path.split('/').any(|segment| matches!(segment, "." | "..")) {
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

/// Attempts to derive `<app_dir>/base.apk` from `/proc/self/exe` (`<app_dir>/lib/<abi>/libshizuku.so`)
/// to avoid spawning a `pm path` shell process in the common extracted-native-libs layout.
pub(crate) fn derive_apk_from_self_exe() -> Option<String> {
    let exe_bytes = proc_scan::read_self_exe()?;
    let exe_str = std::str::from_utf8(&exe_bytes).ok()?;
    let candidate = derive_apk_candidate_from_exe_path(exe_str)?;
    if access(&candidate, libc::R_OK) == 0 {
        Some(candidate)
    } else {
        None
    }
}

/// Derives `<dirname(new_apk)>/lib/<abi>/<binary>` using the ABI and binary name from `self_exe`.
pub(crate) fn derive_starter_from_apk_and_self_exe(
    new_apk: &str,
    self_exe: Option<&[u8]>,
) -> Option<String> {
    let raw_exe = std::str::from_utf8(self_exe?).ok()?;
    let exe_str = raw_exe.strip_suffix(" (deleted)").unwrap_or(raw_exe);
    let lib_idx = exe_str.rfind("/lib/")?;
    let rel_lib_path = &exe_str[lib_idx..]; // e.g. "/lib/arm64/libshizuku.so"
    let apk_dir = dirname(new_apk);
    if apk_dir.is_empty() || apk_dir == "." || apk_dir == "/" {
        return None;
    }
    Some(format!("{apk_dir}{rel_lib_path}"))
}

pub(crate) fn build_handoff_args(
    new_starter: &str,
    new_apk: &str,
    manager_user: i32,
) -> Option<[CString; 3]> {
    let c_starter = CString::new(new_starter).ok()?;
    let c_apk_arg = CString::new(format!("--apk={new_apk}")).ok()?;
    let c_user_arg = CString::new(format!("--manager-user={manager_user}")).ok()?;
    Some([c_starter, c_apk_arg, c_user_arg])
}

pub(crate) fn resolve_current_apk_path(manager_user: i32) -> Option<String> {
    let output = Command::new("/system/bin/pm")
        .args([
            "path",
            "--user",
            &manager_user.to_string(),
            logging::manager_package(),
        ])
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
pub(crate) fn try_handoff_to_updated_apk(
    old_path: &str,
    manager_user: i32,
    self_exe: Option<&[u8]>,
) -> Option<String> {
    let Some(new_apk) = resolve_current_apk_path(manager_user) else {
        logging::logi("manager package uninstalled, stopping supervisor cleanly");
        std::process::exit(0);
    };

    if access(&new_apk, libc::R_OK) != 0 {
        return None;
    }

    if let Some(new_starter) = derive_starter_from_apk_and_self_exe(&new_apk, self_exe) {
        if access(&new_starter, libc::X_OK) == 0 {
            logging::logi(&format!(
                "manager APK updated ({old_path} -> {new_apk}); handing off via execv to {new_starter}"
            ));
            if let Some([c_starter, c_apk_arg, c_user_arg]) =
                build_handoff_args(&new_starter, &new_apk, manager_user)
            {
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dirname_variants() {
        assert_eq!(dirname("/"), "/");
        assert_eq!(dirname("///"), "/");
        assert_eq!(dirname("relative"), ".");
        assert_eq!(dirname("/system"), "/");
        assert_eq!(dirname("/system/bin/"), "/system");
        assert_eq!(
            dirname("/data/app/~~abc==/kerneldroid.nightzuku-xyz==/lib/arm64/libshizuku.so"),
            "/data/app/~~abc==/kerneldroid.nightzuku-xyz==/lib/arm64"
        );
    }

    #[test]
    fn derive_apk_candidate_from_exe_path_handles_valid_and_shallow_paths() {
        let exe = "/data/app/~~abc==/kerneldroid.nightzuku-xyz==/lib/arm64/libshizuku.so";
        assert_eq!(
            derive_apk_candidate_from_exe_path(exe),
            Some("/data/app/~~abc==/kerneldroid.nightzuku-xyz==/base.apk".to_string())
        );
        assert_eq!(derive_apk_candidate_from_exe_path("/bin/sh"), None);
        assert_eq!(derive_apk_candidate_from_exe_path("libshizuku.so"), None);
    }

    #[test]
    fn derive_package_from_apk_path_supports_modern_legacy_and_stealth_ids() {
        assert_eq!(
            derive_package_from_apk_path("/data/app/~~abc==/kerneldroid.nightzuku-xyz==/base.apk")
                .as_deref(),
            Some("kerneldroid.nightzuku")
        );
        assert_eq!(
            derive_package_from_apk_path("/data/app/io.stealth.clone/base.apk").as_deref(),
            Some("io.stealth.clone")
        );
        assert_eq!(
            derive_package_from_apk_path("/data/local/tmp/base.apk"),
            None
        );
    }

    #[test]
    fn select_base_apk_path_prefers_base_over_splits_and_ignores_noise() {
        let split_output = "\
noise line without prefix
package:
package:/data/app/~~abc==/kerneldroid.nightzuku-xyz==/split_config.arm64_v8a.apk
package:/data/app/~~abc==/kerneldroid.nightzuku-xyz==/base.apk
";
        assert_eq!(
            select_base_apk_path(split_output).as_deref(),
            Some("/data/app/~~abc==/kerneldroid.nightzuku-xyz==/base.apk")
        );

        let single_output = "package:/data/app/kerneldroid.nightzuku/app.apk\n";
        assert_eq!(
            select_base_apk_path(single_output).as_deref(),
            Some("/data/app/kerneldroid.nightzuku/app.apk")
        );

        assert_eq!(select_base_apk_path("package:relative/base.apk"), None);
        assert_eq!(select_base_apk_path("package:/data/../base.apk"), None);
        assert_eq!(select_base_apk_path("package:/not/an/apk"), None);
        assert_eq!(select_base_apk_path("   \npackage:   \n"), None);
    }

    #[test]
    fn derive_starter_from_apk_and_self_exe_handles_deleted_and_invalid_inputs() {
        let old_exe =
            b"/data/app/~~Old==/kerneldroid.nightzuku-old==/lib/x86_64/libshizuku.so (deleted)";
        let new_apk = "/data/app/~~New==/kerneldroid.nightzuku-new==/base.apk";
        assert_eq!(
            derive_starter_from_apk_and_self_exe(new_apk, Some(old_exe)),
            Some(
                "/data/app/~~New==/kerneldroid.nightzuku-new==/lib/x86_64/libshizuku.so"
                    .to_string()
            )
        );
        assert_eq!(derive_starter_from_apk_and_self_exe(new_apk, None), None);
        assert_eq!(
            derive_starter_from_apk_and_self_exe(new_apk, Some(b"/system/bin/sh")),
            None
        );
        assert_eq!(
            derive_starter_from_apk_and_self_exe("/base.apk", Some(old_exe)),
            None
        );
        assert_eq!(
            derive_starter_from_apk_and_self_exe("base.apk", Some(old_exe)),
            None
        );
    }

    #[test]
    fn build_handoff_args_formats_argv_and_rejects_interior_nuls() {
        let [starter, apk_arg, user_arg] = build_handoff_args(
            "/data/app/~~New==/pkg/lib/arm64/libshizuku.so",
            "/data/app/~~New==/pkg/base.apk",
            10,
        )
        .expect("valid paths should build execv args");

        assert_eq!(
            starter.to_str().unwrap(),
            "/data/app/~~New==/pkg/lib/arm64/libshizuku.so"
        );
        assert_eq!(
            apk_arg.to_str().unwrap(),
            "--apk=/data/app/~~New==/pkg/base.apk"
        );
        assert_eq!(user_arg.to_str().unwrap(), "--manager-user=10");

        assert!(build_handoff_args("/bad\0path", "/ok/base.apk", 0).is_none());
        assert!(build_handoff_args("/ok/starter", "/bad\0apk", 0).is_none());
    }

    #[test]
    fn parse_starter_args_extracts_apk_manager_user_and_replace_pid() {
        let args = [
            OsString::from("libshizuku.so"),
            OsString::from("--apk=/data/app/pkg/base.apk"),
            OsString::from("--manager-user=10"),
            OsString::from("--replace=4321"),
        ];
        let parsed = parse_starter_args(args);
        assert_eq!(parsed.apk_path, "/data/app/pkg/base.apk");
        assert_eq!(parsed.requested_manager_user, Some(Some(10)));
        assert_eq!(parsed.replace_pid, Some(4321));

        // Invalid or low replace PIDs (<= 1) are ignored; unparseable manager-user becomes Some(None).
        let bad_args = [
            OsString::from("libshizuku.so"),
            OsString::from("--manager-user=notanumber"),
            OsString::from("--replace=1"),
            OsString::from("--replace=abc"),
            OsString::from("--replace=4294967296"),
        ];
        let parsed_bad = parse_starter_args(bad_args);
        assert!(parsed_bad.apk_path.is_empty());
        assert_eq!(parsed_bad.requested_manager_user, Some(None));
        assert_eq!(parsed_bad.replace_pid, None);
    }
}

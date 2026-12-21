use std::ffi::c_int;
#[cfg(target_os = "android")]
use std::ffi::{CString, c_char};
use std::sync::atomic::{AtomicI32, Ordering};

use crate::misc::atoi;

#[cfg(target_os = "android")]
const PROP_VALUE_MAX: usize = 92;

#[cfg(target_os = "android")]
unsafe extern "C" {
    fn __system_property_get(name: *const c_char, value: *mut c_char) -> c_int;
}

#[cfg(target_os = "android")]
pub fn prop(name: &str) -> Option<String> {
    let name = CString::new(name).ok()?;
    let mut buf = [0u8; PROP_VALUE_MAX + 1];
    let len = unsafe { __system_property_get(name.as_ptr(), buf.as_mut_ptr().cast()) };
    if len <= 0 {
        return None;
    }
    let end = buf.iter().position(|byte| *byte == 0).unwrap_or(buf.len());
    Some(String::from_utf8_lossy(&buf[..end]).into_owned())
}

#[cfg(not(target_os = "android"))]
pub fn prop(_name: &str) -> Option<String> {
    None
}

static API_LEVEL: AtomicI32 = AtomicI32::new(0);

pub fn api_level() -> c_int {
    let cached = API_LEVEL.load(Ordering::Relaxed);
    if cached > 0 {
        return cached;
    }
    let level = prop("ro.build.version.sdk").map_or(0, |value| atoi(value.as_bytes()));
    API_LEVEL.store(level, Ordering::Relaxed);
    level
}

static PREVIEW_API_LEVEL: AtomicI32 = AtomicI32::new(0);

#[allow(dead_code)]
pub fn preview_api_level() -> c_int {
    let cached = PREVIEW_API_LEVEL.load(Ordering::Relaxed);
    if cached > 0 {
        return cached;
    }
    let level = prop("ro.build.version.preview_sdk").map_or(0, |value| atoi(value.as_bytes()));
    PREVIEW_API_LEVEL.store(level, Ordering::Relaxed);
    level
}

pub(crate) fn is_one_ui_props(oneui: Option<&str>, sep: Option<&str>, sem: Option<&str>) -> bool {
    [oneui, sep, sem]
        .into_iter()
        .flatten()
        .any(|value| atoi(value.trim().as_bytes()) > 0)
}

pub fn is_one_ui() -> bool {
    is_one_ui_props(
        prop("ro.build.version.oneui").as_deref(),
        prop("ro.build.version.sep").as_deref(),
        prop("ro.build.version.sem").as_deref(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn one_ui_detection_matches_samsung_framework_props_only() {
        assert!(!is_one_ui_props(None, None, None));
        assert!(!is_one_ui_props(Some(""), Some("0"), Some("abc")));
        assert!(is_one_ui_props(Some("60100"), None, None));
        assert!(is_one_ui_props(None, Some("120100"), None));
        assert!(is_one_ui_props(None, None, Some("3001")));
    }
}

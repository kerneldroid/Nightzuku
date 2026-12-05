mod cipher;
mod spake;

use std::collections::HashMap;
use std::ffi::c_void;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use jni::objects::{JByteArray, JClass, JObject};
use jni::sys::{JNI_ERR, JNI_FALSE, JNI_TRUE, JNI_VERSION_1_6, jboolean, jbyteArray, jint, jlong, jstring};
use jni::{JNIEnv, JavaVM, NativeMethod};
use log::error;
use rand::RngCore;
use rand::rngs::OsRng;

use crate::cipher::PairingCipher;
use crate::spake::{MESSAGE_SIZE, Spake2State, SpakeRole};

const PAIRING_CONTEXT_CLASS: &str = "moe/shizuku/manager/adb/PairingContext";
const MAX_DIAGNOSTIC_ENTRIES: usize = 32;

static PAIRING_DIAGNOSTICS: Mutex<Vec<String>> = Mutex::new(Vec::new());
static NEXT_CONTEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
static CONTEXT_REGISTRY: OnceLock<Mutex<HashMap<jlong, Arc<Mutex<PairingContext>>>>> =
    OnceLock::new();

fn current_epoch_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

pub(crate) fn record_pairing_diagnostic(stage: &str, detail: String) {
    error!("[{stage}] {detail}");
    let entry = format!(
        "[RUST-ADB-PAIRING][ts={}][stage={stage}] {detail}",
        current_epoch_ms()
    );
    if let Ok(mut guard) = PAIRING_DIAGNOSTICS.lock() {
        if guard.len() >= MAX_DIAGNOSTIC_ENTRIES {
            guard.remove(0);
        }
        guard.push(entry);
    }
}

pub(crate) fn drain_pairing_diagnostics() -> String {
    if let Ok(mut guard) = PAIRING_DIAGNOSTICS.lock() {
        if guard.is_empty() {
            return String::new();
        }
        let joined = guard.join("\n");
        guard.clear();
        joined
    } else {
        String::new()
    }
}

#[derive(Debug)]
pub(crate) enum PairingError {
    Protocol(String),
    Authentication,
}

impl std::fmt::Display for PairingError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            PairingError::Protocol(reason) => formatter.write_str(reason),
            PairingError::Authentication => formatter.write_str("peer info authentication failed"),
        }
    }
}

impl std::error::Error for PairingError {}

struct PairingContext {
    spake: Option<Spake2State>,
    message: [u8; MESSAGE_SIZE],
    cipher: Option<PairingCipher>,
}

fn context_registry() -> &'static Mutex<HashMap<jlong, Arc<Mutex<PairingContext>>>> {
    CONTEXT_REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

fn allocate_context_handle() -> Option<jlong> {
    let mut current = NEXT_CONTEXT_HANDLE.load(Ordering::Relaxed);
    loop {
        if current <= 0 {
            return None;
        }
        let next = current.checked_add(1)?;
        match NEXT_CONTEXT_HANDLE.compare_exchange_weak(
            current,
            next,
            Ordering::Relaxed,
            Ordering::Relaxed,
        ) {
            Ok(_) => return Some(current),
            Err(observed) => current = observed,
        }
    }
}

fn register_context(context: PairingContext) -> Option<jlong> {
    let handle = allocate_context_handle()?;
    let Ok(mut table) = context_registry().lock() else {
        record_pairing_diagnostic(
            "contextRegistry",
            "PairingContext registry mutex is poisoned".to_string(),
        );
        return None;
    };
    table.insert(handle, Arc::new(Mutex::new(context)));
    Some(handle)
}

fn lookup_context(handle: jlong) -> Option<Arc<Mutex<PairingContext>>> {
    if handle <= 0 {
        return None;
    }
    let Ok(table) = context_registry().lock() else {
        record_pairing_diagnostic(
            "contextRegistry",
            "PairingContext registry mutex is poisoned".to_string(),
        );
        return None;
    };
    table.get(&handle).cloned()
}

fn remove_context(handle: jlong) -> bool {
    if handle <= 0 {
        return false;
    }
    let Ok(mut table) = context_registry().lock() else {
        record_pairing_diagnostic(
            "contextRegistry",
            "PairingContext registry mutex is poisoned".to_string(),
        );
        return false;
    };
    table.remove(&handle).is_some()
}

fn init_logging() {
    #[cfg(target_os = "android")]
    {
        const LOG_TAG: &str = "AdbPairClient";

        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Debug)
                .with_tag(LOG_TAG),
        );
    }

    std::panic::set_hook(Box::new(|info| {
        let location = info
            .location()
            .map(|loc| format!("{}:{}:{}", loc.file(), loc.line(), loc.column()))
            .unwrap_or_else(|| "unknown".to_string());
        let payload = if let Some(s) = info.payload().downcast_ref::<&str>() {
            (*s).to_string()
        } else if let Some(s) = info.payload().downcast_ref::<String>() {
            s.clone()
        } else {
            "non-string panic".to_string()
        };
        record_pairing_diagnostic("rust_panic", format!("panic at {location}: {payload}"));
    }));
}

fn jni_catch_unwind<T>(default: T, f: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(default)
}

extern "system" fn native_constructor<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    is_client: jboolean,
    password: JByteArray<'local>,
) -> jlong {
    jni_catch_unwind(0, || {
        let password = match env.convert_byte_array(&password) {
            Ok(value) => value,
            Err(source) => {
                record_pairing_diagnostic(
                    "nativeConstructor",
                    format!("Unable to read the pairing password byte array: {source}"),
                );
                return 0;
            }
        };

        let role = if is_client != 0 {
            SpakeRole::Client
        } else {
            SpakeRole::Server
        };

        let mut random = [0_u8; 64];
        OsRng.fill_bytes(&mut random);

        match Spake2State::start(role, &password, random) {
            Ok((state, message)) => {
                let context = PairingContext {
                    spake: Some(state),
                    message,
                    cipher: None,
                };
                register_context(context).unwrap_or_else(|| {
                    record_pairing_diagnostic(
                        "nativeConstructor",
                        "Unable to register PairingContext handle".to_string(),
                    );
                    0
                })
            }
            Err(source) => {
                record_pairing_diagnostic(
                    "nativeConstructor",
                    format!(
                        "Unable to generate the SPAKE2 public key (pwd_bytes={}): {source}",
                        password.len()
                    ),
                );
                0
            }
        }
    })
}

extern "system" fn native_msg<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    ptr: jlong,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(context_lock) = lookup_context(ptr) else {
            record_pairing_diagnostic(
                "nativeMsg",
                format!("Invalid or destroyed PairingContext handle ({ptr})"),
            );
            return std::ptr::null_mut();
        };

        let message = {
            let Ok(context) = context_lock.lock() else {
                record_pairing_diagnostic(
                    "nativeMsg",
                    "PairingContext mutex is poisoned".to_string(),
                );
                return std::ptr::null_mut();
            };
            context.message
        };

        match env.byte_array_from_slice(&message) {
            Ok(array) => array.into_raw(),
            Err(source) => {
                record_pairing_diagnostic(
                    "nativeMsg",
                    format!("Unable to return the SPAKE2 message to JVM: {source}"),
                );
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

extern "system" fn native_init_cipher<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    ptr: jlong,
    their_msg: JByteArray<'local>,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(context_lock) = lookup_context(ptr) else {
            record_pairing_diagnostic(
                "nativeInitCipher",
                format!("Invalid or destroyed PairingContext handle ({ptr})"),
            );
            return JNI_FALSE;
        };

        let their_msg = match env.convert_byte_array(&their_msg) {
            Ok(value) => value,
            Err(source) => {
                record_pairing_diagnostic(
                    "nativeInitCipher",
                    format!("Unable to read peer SPAKE2 public key byte array: {source}"),
                );
                return JNI_FALSE;
            }
        };

        if their_msg.len() > MESSAGE_SIZE {
            record_pairing_diagnostic(
                "nativeInitCipher",
                format!(
                    "Peer SPAKE2 message size [{}] exceeds max allowed size [{}]",
                    their_msg.len(),
                    MESSAGE_SIZE
                ),
            );
            return JNI_FALSE;
        }

        let Ok(mut context) = context_lock.lock() else {
            record_pairing_diagnostic(
                "nativeInitCipher",
                "PairingContext mutex is poisoned".to_string(),
            );
            return JNI_FALSE;
        };

        let Some(state) = context.spake.take() else {
            record_pairing_diagnostic(
                "nativeInitCipher",
                "The SPAKE2 state was already consumed or is unavailable".to_string(),
            );
            return JNI_FALSE;
        };

        let key_material = match state.finish(&their_msg) {
            Ok(value) => value,
            Err(source) => {
                record_pairing_diagnostic(
                    "nativeInitCipher",
                    format!(
                        "SPAKE2 point exchange failed (peer_msg_len={}): {source}",
                        their_msg.len()
                    ),
                );
                return JNI_FALSE;
            }
        };

        match PairingCipher::new(&*key_material) {
            Ok(cipher) => {
                context.cipher = Some(cipher);
                JNI_TRUE
            }
            Err(source) => {
                record_pairing_diagnostic(
                    "nativeInitCipher",
                    format!("HKDF / AES-GCM key derivation failed: {source}"),
                );
                JNI_FALSE
            }
        }
    }))
    .unwrap_or(JNI_FALSE)
}

extern "system" fn native_encrypt<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    ptr: jlong,
    input: JByteArray<'local>,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(context_lock) = lookup_context(ptr) else {
            record_pairing_diagnostic(
                "nativeEncrypt",
                format!("Invalid or destroyed PairingContext handle ({ptr})"),
            );
            return std::ptr::null_mut();
        };

        let input = match env.convert_byte_array(&input) {
            Ok(value) => value,
            Err(source) => {
                record_pairing_diagnostic(
                    "nativeEncrypt",
                    format!("Unable to read plaintext byte array: {source}"),
                );
                return std::ptr::null_mut();
            }
        };

        let result = {
            let Ok(mut context) = context_lock.lock() else {
                record_pairing_diagnostic(
                    "nativeEncrypt",
                    "PairingContext mutex is poisoned".to_string(),
                );
                return std::ptr::null_mut();
            };

            let Some(cipher) = context.cipher.as_mut() else {
                record_pairing_diagnostic(
                    "nativeEncrypt",
                    "The AES-GCM cipher context is not initialized".to_string(),
                );
                return std::ptr::null_mut();
            };

            cipher.encrypt(&input)
        };

        match result {
            Ok(output) => match env.byte_array_from_slice(&output) {
                Ok(array) => array.into_raw(),
                Err(source) => {
                    record_pairing_diagnostic(
                        "nativeEncrypt",
                        format!("Unable to return ciphertext byte array to JVM: {source}"),
                    );
                    std::ptr::null_mut()
                }
            },
            Err(err) => {
                record_pairing_diagnostic(
                    "nativeEncrypt",
                    format!("AES-GCM encryption failed (in_len={}): {err}", input.len()),
                );
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

extern "system" fn native_decrypt<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    ptr: jlong,
    input: JByteArray<'local>,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(context_lock) = lookup_context(ptr) else {
            record_pairing_diagnostic(
                "nativeDecrypt",
                format!("Invalid or destroyed PairingContext handle ({ptr})"),
            );
            return std::ptr::null_mut();
        };

        let input = match env.convert_byte_array(&input) {
            Ok(value) => value,
            Err(source) => {
                record_pairing_diagnostic(
                    "nativeDecrypt",
                    format!("Unable to read ciphertext byte array: {source}"),
                );
                return std::ptr::null_mut();
            }
        };

        let result = {
            let Ok(mut context) = context_lock.lock() else {
                record_pairing_diagnostic(
                    "nativeDecrypt",
                    "PairingContext mutex is poisoned".to_string(),
                );
                return std::ptr::null_mut();
            };

            let Some(cipher) = context.cipher.as_mut() else {
                record_pairing_diagnostic(
                    "nativeDecrypt",
                    "The AES-GCM cipher context is not initialized".to_string(),
                );
                return std::ptr::null_mut();
            };

            cipher.decrypt(&input)
        };

        match result {
            Ok(output) => match env.byte_array_from_slice(&output) {
                Ok(array) => array.into_raw(),
                Err(source) => {
                    record_pairing_diagnostic(
                        "nativeDecrypt",
                        format!("Unable to return plaintext byte array to JVM: {source}"),
                    );
                    std::ptr::null_mut()
                }
            },
            Err(err) => {
                record_pairing_diagnostic(
                    "nativeDecrypt",
                    format!(
                        "AES-GCM peer info decryption failed (in_len={}, reason={err}) — likely invalid pairing code or TLS exporter mismatch",
                        input.len()
                    ),
                );
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

extern "system" fn native_destroy<'local>(_env: JNIEnv<'local>, _this: JObject<'local>, ptr: jlong) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let _ = remove_context(ptr);
    }));
}

extern "system" fn native_get_error_log<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let drained = drain_pairing_diagnostics();
        match env.new_string(drained) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(vm: JavaVM, _reserved: *mut c_void) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        init_logging();

        let Ok(mut env) = vm.get_env() else {
            return JNI_ERR;
        };

        let Ok(class) = env.find_class(PAIRING_CONTEXT_CLASS) else {
            error!("Unable to find {PAIRING_CONTEXT_CLASS}.");
            return JNI_ERR;
        };

        let methods = [
            NativeMethod {
                name: "nativeConstructor".into(),
                sig: "(Z[B)J".into(),
                fn_ptr: native_constructor as *mut c_void,
            },
            NativeMethod {
                name: "nativeMsg".into(),
                sig: "(J)[B".into(),
                fn_ptr: native_msg as *mut c_void,
            },
            NativeMethod {
                name: "nativeInitCipher".into(),
                sig: "(J[B)Z".into(),
                fn_ptr: native_init_cipher as *mut c_void,
            },
            NativeMethod {
                name: "nativeEncrypt".into(),
                sig: "(J[B)[B".into(),
                fn_ptr: native_encrypt as *mut c_void,
            },
            NativeMethod {
                name: "nativeDecrypt".into(),
                sig: "(J[B)[B".into(),
                fn_ptr: native_decrypt as *mut c_void,
            },
            NativeMethod {
                name: "nativeDestroy".into(),
                sig: "(J)V".into(),
                fn_ptr: native_destroy as *mut c_void,
            },
            NativeMethod {
                name: "nativeGetErrorLog".into(),
                sig: "()Ljava/lang/String;".into(),
                fn_ptr: native_get_error_log as *mut c_void,
            },
        ];

        if let Err(source) = env.register_native_methods(class, &methods) {
            error!("Unable to register the PairingContext native methods: {source}");
            return JNI_ERR;
        }

        JNI_VERSION_1_6
    }))
    .unwrap_or(JNI_ERR)
}

#[cfg(test)]
mod tests {
    use std::collections::HashSet;
    use std::sync::{Arc, Barrier};
    use std::thread;

    use jni::sys::{JNI_ERR, JNI_FALSE, jbyteArray, jint, jlong};

    use super::cipher::PairingCipher;
    use super::spake::{Spake2State, SpakeRole};
    use super::{
        PairingContext, PairingError, drain_pairing_diagnostics, jni_catch_unwind, lookup_context,
        record_pairing_diagnostic, register_context, remove_context,
    };

    fn vector_random(offset: u8) -> [u8; 64] {
        let mut random = [0_u8; 64];
        for (index, byte) in random.iter_mut().enumerate() {
            *byte = u8::try_from(index).expect("vector index fits").wrapping_add(offset);
        }
        random
    }

    fn make_test_context(role: SpakeRole, seed: u8) -> PairingContext {
        let (state, message) =
            Spake2State::start(role, b"123456 test exporter", [seed; 64]).expect("spake start");
        PairingContext {
            spake: Some(state),
            message,
            cipher: Some(PairingCipher::new(&[seed; 64]).expect("cipher init")),
        }
    }

    #[test]
    fn boringssl_pairing_matches_the_published_vector() {
        let mut password = Vec::from(b"123456".as_slice());
        password.extend_from_slice(&[0xa5; 64]);

        let (client, client_message) =
            Spake2State::start(SpakeRole::Client, &password, vector_random(0))
                .expect("client vector should start");
        let (server, server_message) =
            Spake2State::start(SpakeRole::Server, &password, vector_random(64))
                .expect("server vector should start");
        let key = client
            .finish(&server_message)
            .expect("client vector should finish");
        let server_key = server
            .finish(&client_message)
            .expect("server vector should finish");
        let mut cipher = PairingCipher::new(&*key).expect("vector cipher should derive");
        let ciphertext = cipher.encrypt(b"DroidDeck").expect("vector should encrypt");

        assert_eq!(
            client_message,
            [
                0x06, 0x5f, 0x7c, 0xb4, 0x26, 0x93, 0xcd, 0x91, 0xee, 0x88, 0xcc, 0x20, 0x71, 0x0b,
                0xd8, 0xdd, 0xa6, 0x80, 0xec, 0xf7, 0x27, 0xc1, 0xc6, 0x3a, 0x0d, 0x0b, 0x39, 0x25,
                0x33, 0x97, 0xf2, 0x7b,
            ]
        );
        assert_eq!(
            server_message,
            [
                0xa2, 0xba, 0xde, 0xe9, 0xf9, 0x20, 0x77, 0x3b, 0x29, 0x4b, 0x81, 0x22, 0xdc, 0x9d,
                0x71, 0x3f, 0x6c, 0x9e, 0xfe, 0x58, 0x34, 0x8e, 0x5b, 0xf1, 0x7c, 0xad, 0x75, 0x22,
                0x95, 0x5e, 0xaf, 0x19,
            ]
        );
        assert_eq!(
            &*key,
            &[
                0x02, 0xc2, 0xdd, 0x53, 0x2c, 0x0b, 0x3b, 0x36, 0x8c, 0xb7, 0x94, 0x94, 0x10, 0xef,
                0xc7, 0x1c, 0xe0, 0xeb, 0xa9, 0x8e, 0xa4, 0x4f, 0xc5, 0x31, 0x33, 0x71, 0x41, 0x81,
                0xea, 0xcc, 0x30, 0xe0, 0x8d, 0xa5, 0x06, 0x3a, 0xdf, 0x84, 0xa0, 0x67, 0x26, 0x56,
                0x8f, 0xa2, 0x7b, 0xc9, 0xc3, 0xc8, 0xfc, 0xa5, 0x0c, 0x4a, 0x27, 0x0a, 0x46, 0x84,
                0x0b, 0x74, 0xf4, 0x20, 0x59, 0x10, 0x89, 0x15,
            ]
        );
        assert_eq!(&*server_key, &*key);
        assert_eq!(
            ciphertext,
            [
                0x22, 0x99, 0x5d, 0xaa, 0xc0, 0xe8, 0x69, 0xe3, 0xc1, 0xed, 0xed, 0x3d, 0x16, 0x25,
                0x2b, 0xf6, 0xad, 0x7d, 0x29, 0xf7, 0x22, 0xee, 0x33, 0x89, 0xe2,
            ]
        );
    }

    #[test]
    fn both_roles_derive_the_same_key() {
        let password = b"123456 plus tls exporter";
        let (client, client_message) =
            Spake2State::start(SpakeRole::Client, password, [0x11; 64]).expect("client should start");
        let (server, server_message) =
            Spake2State::start(SpakeRole::Server, password, [0x22; 64]).expect("server should start");

        let client_key = client
            .finish(&server_message)
            .expect("client should finish");
        let server_key = server
            .finish(&client_message)
            .expect("server should finish");

        assert_eq!(&*client_key, &*server_key);
    }

    #[test]
    fn the_wrong_password_fails_authentication() {
        let (client, client_message) =
            Spake2State::start(SpakeRole::Client, b"123456 exporter", [0x33; 64])
                .expect("client should start");
        let (server, server_message) =
            Spake2State::start(SpakeRole::Server, b"654321 exporter", [0x44; 64])
                .expect("server should start");

        let client_key = client
            .finish(&server_message)
            .expect("client exchange should finish");
        let server_key = server
            .finish(&client_message)
            .expect("server exchange should finish");
        let mut client_cipher = PairingCipher::new(&*client_key).expect("cipher should derive");
        let mut server_cipher = PairingCipher::new(&*server_key).expect("cipher should derive");
        let encrypted = client_cipher
            .encrypt(b"peer info")
            .expect("encryption should succeed");

        assert!(matches!(
            server_cipher.decrypt(&encrypted),
            Err(PairingError::Authentication)
        ));
    }

    #[test]
    fn cipher_sequences_are_independent_per_direction() {
        let key_material = [0x42_u8; 64];
        let mut client = PairingCipher::new(&key_material).expect("cipher should derive");
        let mut server = PairingCipher::new(&key_material).expect("cipher should derive");

        let encrypted = client.encrypt(b"hello").expect("should encrypt");
        assert_eq!(
            server.decrypt(&encrypted).expect("should decrypt"),
            b"hello"
        );
    }

    #[test]
    fn pairing_diagnostics_ring_buffer_drains_cleanly() {
        let _ = drain_pairing_diagnostics();
        record_pairing_diagnostic("nativeDecrypt", "AES-GCM authentication failed".to_string());
        let log = drain_pairing_diagnostics();
        assert!(log.contains("[RUST-ADB-PAIRING]"));
        assert!(log.contains("AES-GCM authentication failed"));
        assert!(drain_pairing_diagnostics().is_empty());
    }

    #[test]
    fn handle_registry_rejects_invalid_and_forged_handles() {
        for invalid in [0_i64, -1, i64::MIN, 0x7fff_dead_beef_i64, i64::MAX] {
            assert!(
                lookup_context(invalid).is_none(),
                "handle {invalid} should be rejected on lookup"
            );
            assert!(
                !remove_context(invalid),
                "handle {invalid} should be rejected on destroy"
            );
        }
    }

    #[test]
    fn handle_registry_double_destroy_is_safe_and_idempotent() {
        let handle = register_context(make_test_context(SpakeRole::Client, 0x55))
            .expect("register should return a positive handle");
        assert!(handle >= 1);
        assert!(lookup_context(handle).is_some());

        assert!(remove_context(handle), "first destroy must remove handle");
        assert!(!remove_context(handle), "second destroy must be a safe no-op");
        assert!(
            lookup_context(handle).is_none(),
            "destroyed handle must not resolve"
        );
    }

    #[test]
    fn handle_registry_serializes_concurrent_access_and_destroy() {
        let shared_handle = register_context(make_test_context(SpakeRole::Client, 0x66))
            .expect("shared handle should register");
        let worker_count = 8;
        let barrier = Arc::new(Barrier::new(worker_count + 1));

        let mut workers = Vec::with_capacity(worker_count);
        for worker_idx in 0..worker_count {
            let barrier = Arc::clone(&barrier);
            workers.push(thread::spawn(move || {
                barrier.wait();
                for iter in 0..25 {
                    if let Some(ctx_lock) = lookup_context(shared_handle) {
                        let mut ctx = ctx_lock.lock().expect("context mutex should not poison");
                        let cipher = ctx.cipher.as_mut().expect("cipher should be initialized");
                        let payload = [worker_idx as u8, iter as u8];
                        let encrypted = cipher.encrypt(&payload).expect("encrypt should succeed");
                        assert!(encrypted.len() > payload.len());
                    }
                }
            }));
        }

        let destroyer_barrier = Arc::clone(&barrier);
        let destroyer = thread::spawn(move || {
            destroyer_barrier.wait();
            // Concurrent removal while workers hold cloned Arc handles must never UAF.
            remove_context(shared_handle)
        });

        for worker in workers {
            worker.join().expect("worker thread should not panic");
        }
        assert!(
            destroyer.join().expect("destroyer should not panic"),
            "handle should be removed exactly once"
        );
        assert!(lookup_context(shared_handle).is_none());

        // Concurrent registrations must allocate distinct positive handles.
        let reg_barrier = Arc::new(Barrier::new(4));
        let mut reg_threads = Vec::new();
        for t in 0..4_u8 {
            let reg_barrier = Arc::clone(&reg_barrier);
            reg_threads.push(thread::spawn(move || {
                reg_barrier.wait();
                (0..16)
                    .map(|i| {
                        register_context(make_test_context(SpakeRole::Server, t.wrapping_add(i)))
                            .expect("registration should succeed")
                    })
                    .collect::<Vec<_>>()
            }));
        }

        let mut all_handles = HashSet::new();
        for handle_thread in reg_threads {
            for handle in handle_thread.join().expect("registrar should not panic") {
                assert!(handle >= 1);
                assert!(all_handles.insert(handle), "duplicate handle allocated");
            }
        }
        for handle in all_handles {
            assert!(remove_context(handle));
        }
    }

    #[test]
    fn jni_panic_boundary_unwinds_and_returns_safe_sentinels_including_release_profile() {
        let handle: jlong = jni_catch_unwind(0, || -> jlong {
            panic!("simulated JNI constructor panic");
        });
        assert_eq!(handle, 0);

        let ok = jni_catch_unwind(JNI_FALSE, || -> u8 {
            panic!("simulated JNI initCipher panic");
        });
        assert_eq!(ok, JNI_FALSE);

        let arr: jbyteArray = jni_catch_unwind(std::ptr::null_mut(), || -> jbyteArray {
            panic!("simulated JNI encrypt panic");
        });
        assert!(arr.is_null());

        let load_status: jint = jni_catch_unwind(JNI_ERR, || -> jint {
            panic!("simulated JNI_OnLoad panic");
        });
        assert_eq!(load_status, JNI_ERR);

        // Non-panicking closures return their computed value untouched.
        assert_eq!(jni_catch_unwind(0_i64, || 42_i64), 42_i64);
    }
}

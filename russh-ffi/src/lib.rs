//! russh bridge for shared-communication's RusshTransport.
//!
//! Two entry surfaces share one connect/auth implementation:
//! - JNI (JVM/Android, `jni` feature, default): Kotlin side is
//!   `idv.neo.communication.russh.RusshNative` + `RusshNativeCallbacks`.
//! - C ABI (iOS, staticlib, `--no-default-features`): `cb_russh_*`
//!   functions declared in `include/cb_russh.h`, consumed via
//!   Kotlin/Native cinterop.
//! The native connect call blocks until SSH
//! authentication and shell channel setup finish; data/exit/close events
//! and auth/host-key callbacks cross back into Kotlin on tokio threads.
//! Kotlin callbacks are synchronous (the Kotlin layer bridges its suspend
//! SshCallbacks with runBlocking), so no private key material ever enters
//! Rust: publickey signing is delegated via `signRequest`.
//!
//! Scope (first milestone): connect + host-key verify + password /
//! publickey (external signer) / keyboard-interactive auth + PTY shell
//! channel + resize + close. Forwarding/X11/agent/SFTP are not exposed
//! here yet; the Kotlin layer reports them as UnsupportedSshFeature.

use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

#[cfg(feature = "jni")]
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JObjectArray, JString, JValue};
#[cfg(feature = "jni")]
use jni::sys::{jboolean, jint, jlong};
#[cfg(feature = "jni")]
use jni::{JNIEnv, JavaVM};
use russh::client::AuthResult;
use russh::client::{self, KeyboardInteractiveAuthResponse};
use russh::keys::{HashAlg, PublicKeyOrCertificate};
use russh::{ChannelMsg, Disconnect};

type BoxError = Box<dyn std::error::Error + Send + Sync>;

// ---------------------------------------------------------------------------
// Callbacks: one trait, JNI and C ABI implementations
// ---------------------------------------------------------------------------

/// Synchronous callbacks into the host (Kotlin). Implementations bridge
/// the suspend SshCallbacks with runBlocking on the calling tokio thread.
trait Callbacks: Send + Sync {
    fn on_data(&self, data: &[u8], stderr: bool);
    fn on_exit(&self, status: i32, signal: Option<&str>, core_dumped: bool, message: Option<&str>);
    fn on_closed(&self, error: Option<&str>);
    fn verify_host_key(
        &self,
        hostname: &str,
        port: u16,
        algorithm: &str,
        openssh_key: &str,
        fingerprint_sha256: &str,
        is_certificate: bool,
    ) -> bool;
    fn on_banner(&self, message: &str);
    fn on_auth_methods(&self, methods: &[String]);
    fn on_connection_info(&self, kex: &str, host_key: &str, cipher: &str, mac: &str, compression: &str);
    fn password_needed(&self, hostname: &str, username: &str) -> Option<String>;
    /// Each entry: "id\talgorithm\tbase64blob\tkind".
    fn public_keys_needed(&self, hostname: &str, username: &str) -> Vec<String>;
    fn sign_request(&self, key_id: &str, data: &[u8]) -> Option<Vec<u8>>;
    fn keyboard_interactive(
        &self,
        hostname: &str,
        name: &str,
        instruction: &str,
        prompts: &[String],
        echo: &[bool],
    ) -> Option<Vec<String>>;
}

#[cfg(feature = "jni")]
struct JavaCallbacks {
    vm: JavaVM,
    obj: GlobalRef,
}

#[cfg(feature = "jni")]
impl JavaCallbacks {
    fn with_env<R>(&self, f: impl FnOnce(&mut JNIEnv, &JObject) -> Option<R>) -> Option<R> {
        let mut env = self.vm.attach_current_thread().ok()?;
        let result = f(&mut env, self.obj.as_obj());
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
            return None;
        }
        result
    }

}

#[cfg(feature = "jni")]
impl Callbacks for JavaCallbacks {
    fn on_data(&self, data: &[u8], stderr: bool) {
        self.with_env(|env, obj| {
            let arr = env.byte_array_from_slice(data).ok()?;
            let name = if stderr { "onStderr" } else { "onData" };
            env.call_method(obj, name, "([B)V", &[JValue::Object(&arr)])
                .ok()?;
            Some(())
        });
    }

    fn on_exit(&self, status: i32, signal: Option<&str>, core_dumped: bool, message: Option<&str>) {
        self.with_env(|env, obj| {
            let sig = match signal {
                Some(s) => env.new_string(s).ok()?.into(),
                None => JObject::null(),
            };
            let msg = match message {
                Some(s) => env.new_string(s).ok()?.into(),
                None => JObject::null(),
            };
            env.call_method(
                obj,
                "onExit",
                "(ILjava/lang/String;ZLjava/lang/String;)V",
                &[
                    JValue::Int(status),
                    JValue::Object(&sig),
                    JValue::Bool(core_dumped as jboolean),
                    JValue::Object(&msg),
                ],
            )
            .ok()?;
            Some(())
        });
    }

    fn on_closed(&self, error: Option<&str>) {
        self.with_env(|env, obj| {
            let msg = match error {
                Some(s) => env.new_string(s).ok()?.into(),
                None => JObject::null(),
            };
            env.call_method(
                obj,
                "onClosed",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&msg)],
            )
            .ok()?;
            Some(())
        });
    }

    fn verify_host_key(
        &self,
        hostname: &str,
        port: u16,
        algorithm: &str,
        openssh_key: &str,
        fingerprint_sha256: &str,
        is_certificate: bool,
    ) -> bool {
        self.with_env(|env, obj| {
            let host = env.new_string(hostname).ok()?;
            let algo = env.new_string(algorithm).ok()?;
            let key = env.new_string(openssh_key).ok()?;
            let fp = env.new_string(fingerprint_sha256).ok()?;
            let v = env
                .call_method(
                    obj,
                    "verifyHostKey",
                    "(Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)Z",
                    &[
                        JValue::Object(&host),
                        JValue::Int(port as jint),
                        JValue::Object(&algo),
                        JValue::Object(&key),
                        JValue::Object(&fp),
                        JValue::Bool(is_certificate as jboolean),
                    ],
                )
                .ok()?;
            v.z().ok()
        })
        .unwrap_or(false)
    }

    fn on_banner(&self, message: &str) {
        self.with_env(|env, obj| {
            let msg = env.new_string(message).ok()?;
            env.call_method(obj, "onBanner", "(Ljava/lang/String;)V", &[JValue::Object(&msg)])
                .ok()?;
            Some(())
        });
    }

    fn on_auth_methods(&self, methods: &[String]) {
        self.with_env(|env, obj| {
            let arr = string_array(env, methods)?;
            env.call_method(
                obj,
                "onAuthMethods",
                "([Ljava/lang/String;)V",
                &[JValue::Object(&arr)],
            )
            .ok()?;
            Some(())
        });
    }

    fn on_connection_info(&self, kex: &str, host_key: &str, cipher: &str, mac: &str, compression: &str) {
        self.with_env(|env, obj| {
            let args: Vec<_> = [kex, host_key, cipher, mac, compression]
                .iter()
                .map(|s| env.new_string(s).ok())
                .collect::<Option<Vec<_>>>()?;
            let values: Vec<JValue> = args.iter().map(|a| JValue::Object(a)).collect();
            env.call_method(
                obj,
                "onConnectionInfo",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                &values,
            )
            .ok()?;
            Some(())
        });
    }

    fn password_needed(&self, hostname: &str, username: &str) -> Option<String> {
        self.with_env(|env, obj| {
            let host = env.new_string(hostname).ok()?;
            let user = env.new_string(username).ok()?;
            let v = env
                .call_method(
                    obj,
                    "passwordNeeded",
                    "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    &[JValue::Object(&host), JValue::Object(&user)],
                )
                .ok()?
                .l()
                .ok()?;
            if v.is_null() {
                return None;
            }
            let s: JString = v.into();
            env.get_string(&s).ok().map(|s| s.to_string_lossy().into_owned())
        })
    }

    /// Each entry: "id\talgorithm\tbase64blob\tkind".
    fn public_keys_needed(&self, hostname: &str, username: &str) -> Vec<String> {
        self.with_env(|env, obj| {
            let host = env.new_string(hostname).ok()?;
            let user = env.new_string(username).ok()?;
            let v = env
                .call_method(
                    obj,
                    "publicKeysNeeded",
                    "(Ljava/lang/String;Ljava/lang/String;)[Ljava/lang/String;",
                    &[JValue::Object(&host), JValue::Object(&user)],
                )
                .ok()?
                .l()
                .ok()?;
            if v.is_null() {
                return Some(Vec::new());
            }
            read_string_array(env, &JObjectArray::from(v))
        })
        .unwrap_or_default()
    }

    fn sign_request(&self, key_id: &str, data: &[u8]) -> Option<Vec<u8>> {
        self.with_env(|env, obj| {
            let id = env.new_string(key_id).ok()?;
            let arr = env.byte_array_from_slice(data).ok()?;
            let v = env
                .call_method(
                    obj,
                    "signRequest",
                    "(Ljava/lang/String;[B)[B",
                    &[JValue::Object(&id), JValue::Object(&arr)],
                )
                .ok()?
                .l()
                .ok()?;
            if v.is_null() {
                return None;
            }
            env.convert_byte_array(JByteArray::from(v)).ok()
        })
    }

    fn keyboard_interactive(
        &self,
        hostname: &str,
        name: &str,
        instruction: &str,
        prompts: &[String],
        echo: &[bool],
    ) -> Option<Vec<String>> {
        self.with_env(|env, obj| {
            let host = env.new_string(hostname).ok()?;
            let name_j = env.new_string(name).ok()?;
            let instr_j = env.new_string(instruction).ok()?;
            let prompts_arr = string_array(env, prompts)?;
            let echo_arr = env.new_boolean_array(echo.len() as jint).ok()?;
            let echo_bytes: Vec<jboolean> = echo.iter().map(|b| *b as jboolean).collect();
            env.set_boolean_array_region(&echo_arr, 0, &echo_bytes).ok()?;
            let v = env
                .call_method(
                    obj,
                    "keyboardInteractive",
                    "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;[Z)[Ljava/lang/String;",
                    &[
                        JValue::Object(&host),
                        JValue::Object(&name_j),
                        JValue::Object(&instr_j),
                        JValue::Object(&prompts_arr),
                        JValue::Object(&echo_arr),
                    ],
                )
                .ok()?
                .l()
                .ok()?;
            if v.is_null() {
                return None;
            }
            read_string_array(env, &JObjectArray::from(v))
        })
    }
}

#[cfg(feature = "jni")]
fn string_array<'a>(env: &mut JNIEnv<'a>, items: &[String]) -> Option<JObjectArray<'a>> {
    let class = env.find_class("java/lang/String").ok()?;
    let arr = env.new_object_array(items.len() as jint, class, JObject::null()).ok()?;
    for (i, item) in items.iter().enumerate() {
        let s = env.new_string(item).ok()?;
        env.set_object_array_element(&arr, i as jint, s).ok()?;
    }
    Some(arr)
}

#[cfg(feature = "jni")]
fn read_string_array(env: &mut JNIEnv, arr: &JObjectArray) -> Option<Vec<String>> {
    let len = env.get_array_length(arr).ok()?;
    let mut out = Vec::with_capacity(len as usize);
    for i in 0..len {
        let el = env.get_object_array_element(arr, i).ok()?;
        if el.is_null() {
            out.push(String::new());
        } else {
            let s: JString = el.into();
            out.push(env.get_string(&s).ok()?.to_string_lossy().into_owned());
        }
    }
    Some(out)
}

// ---------------------------------------------------------------------------
// russh handler + external signer
// ---------------------------------------------------------------------------

struct Handler {
    callbacks: Arc<dyn Callbacks>,
    hostname: String,
    port: u16,
}

impl client::Handler for Handler {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        server_public_key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        let key = server_public_key.public_key();
        let algorithm = key.algorithm().to_string();
        let openssh = key.to_openssh().unwrap_or_default();
        let fingerprint = format!("{}", key.fingerprint(HashAlg::Sha256));
        let is_cert = server_public_key.certificate().is_some();
        Ok(self.callbacks.verify_host_key(
            &self.hostname,
            self.port,
            &algorithm,
            &openssh,
            &fingerprint,
            is_cert,
        ))
    }

    async fn auth_banner(&mut self, banner: &str, _session: &mut client::Session) -> Result<(), Self::Error> {
        self.callbacks.on_banner(banner);
        Ok(())
    }

    async fn kex_done(
        &mut self,
        _shared_secret: Option<&[u8]>,
        names: &russh::Names,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        // Name 型別無 Display，用 Debug 形狀（演算法名）。
        self.callbacks.on_connection_info(
            &format!("{:?}", names.kex),
            &names.key.to_string(),
            &format!("{:?}", names.client_cipher),
            &format!("{:?}", names.client_mac),
            &format!("{:?}", names.client_compression),
        );
        Ok(())
    }
}

#[derive(Debug)]
struct SignError(String);

impl std::fmt::Display for SignError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.0)
    }
}
impl std::error::Error for SignError {}
impl From<russh::SendError> for SignError {
    fn from(_: russh::SendError) -> Self {
        SignError("send error".into())
    }
}

struct CallbackSigner {
    callbacks: Arc<dyn Callbacks>,
    key_id: String,
}

impl russh::Signer for CallbackSigner {
    type Error = SignError;

    fn auth_sign(
        &mut self,
        _key: &russh::keys::agent::AgentIdentity,
        _hash_alg: Option<HashAlg>,
        to_sign: Vec<u8>,
    ) -> impl std::future::Future<Output = Result<Vec<u8>, Self::Error>> + Send {
        let callbacks = self.callbacks.clone();
        let key_id = self.key_id.clone();
        async move {
            // russh Signer 契約：回傳完整 signed packet
            // （to_sign + string signature_blob），不是只有 signature。
            // Kotlin 回傳 signature blob（string algorithm + string sig）。
            let signature_blob = callbacks
                .sign_request(&key_id, &to_sign)
                .ok_or_else(|| SignError("signing declined or failed".into()))?;
            let mut signed = to_sign;
            signed.extend_from_slice(&(signature_blob.len() as u32).to_be_bytes());
            signed.extend_from_slice(&signature_blob);
            Ok(signed)
        }
    }
}

// ---------------------------------------------------------------------------
// Session registry
// ---------------------------------------------------------------------------

struct Session {
    runtime: tokio::runtime::Runtime,
    handle: Arc<client::Handle<Handler>>,
    writer: Arc<russh::ChannelWriteHalf<client::Msg>>,
}

fn sessions() -> &'static Mutex<HashMap<i64, Arc<Session>>> {
    static SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<Session>>>> = OnceLock::new();
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

static NEXT_ID: AtomicI64 = AtomicI64::new(1);

struct ConnectParams {
    host: String,
    port: u16,
    username: String,
    term: String,
    columns: u32,
    rows: u32,
    width_px: u32,
    height_px: u32,
    keepalive_ms: i64,
    compression: bool,
}

async fn connect_async(
    params: &ConnectParams,
    callbacks: Arc<dyn Callbacks>,
) -> Result<(client::Handle<Handler>, russh::Channel<client::Msg>), BoxError> {
    // russh 0.67 起 Config 為 non-exhaustive，不可用 struct expression。
    let mut config = client::Config::default();
    config.inactivity_timeout = None;
    if params.keepalive_ms > 0 {
        config.keepalive_interval = Some(Duration::from_millis(params.keepalive_ms as u64));
    }
    if params.compression {
        config.preferred.compression = std::borrow::Cow::Owned(vec![
            russh::compression::ZLIB_LEGACY,
            russh::compression::ZLIB,
            russh::compression::NONE,
        ]);
    }
    let handler = Handler {
        callbacks: callbacks.clone(),
        hostname: params.host.clone(),
        port: params.port,
    };
    let mut session = client::connect(
        Arc::new(config),
        (params.host.as_str(), params.port),
        handler,
    )
    .await?;

    // Auth: none probe -> publickey (external signer) -> password ->
    // keyboard-interactive. Remaining methods gate each attempt.
    let mut remaining: Vec<String> = Vec::new();
    let mut authed = false;
    match session.authenticate_none(&params.username).await? {
        AuthResult::Success => authed = true,
        AuthResult::Failure { remaining_methods, .. } => {
            remaining = remaining_methods.iter().map(String::from).collect();
        }
    }
    if !authed {
        callbacks.on_auth_methods(&remaining);
    }

    if !authed && (remaining.is_empty() || remaining.iter().any(|m| m == "publickey")) {
        for entry in callbacks.public_keys_needed(&params.host, &params.username) {
            let mut parts = entry.split('\t');
            let (Some(id), Some(algo), Some(blob), kind) = (
                parts.next(),
                parts.next(),
                parts.next(),
                parts.next().unwrap_or("PLAIN"),
            ) else {
                continue;
            };
            if kind == "CERTIFICATE" {
                // Certificate auth not exposed yet; Kotlin capability set
                // does not claim AUTH_CERTIFICATE.
                continue;
            }
            let openssh = format!("{algo} {blob}");
            let Ok(public_key) = russh::keys::PublicKey::from_openssh(&openssh) else {
                eprintln!("russh-ffi: public key parse failed for {algo}");
                continue;
            };
            let hash_alg = if algo.starts_with("ssh-rsa") || algo.starts_with("rsa-") {
                session.best_supported_rsa_hash().await.ok().flatten().flatten()
            } else {
                None
            };
            let mut signer = CallbackSigner {
                callbacks: callbacks.clone(),
                key_id: id.to_string(),
            };
            match session
                .authenticate_publickey_with(&params.username, public_key, hash_alg, &mut signer)
                .await
            {
                Ok(AuthResult::Success) => {
                    authed = true;
                    break;
                }
                Ok(AuthResult::Failure { remaining_methods, .. }) => {
                    remaining = remaining_methods.iter().map(String::from).collect();
                }
                Err(e) => {
                    eprintln!("russh-ffi: publickey auth signer error: {e}");
                    continue;
                }
            }
        }
    }

    if !authed && (remaining.is_empty() || remaining.iter().any(|m| m == "password")) {
        if let Some(password) = callbacks.password_needed(&params.host, &params.username) {
            match session
                .authenticate_password(&params.username, password)
                .await?
            {
                AuthResult::Success => authed = true,
                AuthResult::Failure { remaining_methods, .. } => {
                    remaining = remaining_methods.iter().map(String::from).collect();
                }
            }
        }
    }

    if !authed && (remaining.is_empty() || remaining.iter().any(|m| m == "keyboard-interactive")) {
        let Ok(mut response) = session
            .authenticate_keyboard_interactive_start(&params.username, None::<String>)
            .await
        else {
            return Err(format!(
                "SSH authentication failed (remaining methods: {})",
                remaining.join(",")
            )
            .into());
        };
        loop {
            match response {
                KeyboardInteractiveAuthResponse::Success => {
                    authed = true;
                    break;
                }
                KeyboardInteractiveAuthResponse::Failure { remaining_methods, .. } => {
                    remaining = remaining_methods.iter().map(String::from).collect();
                    break;
                }
                KeyboardInteractiveAuthResponse::InfoRequest {
                    name,
                    instructions,
                    prompts,
                } => {
                    let prompt_texts: Vec<String> = prompts.iter().map(|p| p.prompt.clone()).collect();
                    let echo: Vec<bool> = prompts.iter().map(|p| p.echo).collect();
                    let Some(answers) = callbacks.keyboard_interactive(
                        &params.host,
                        &name,
                        &instructions,
                        &prompt_texts,
                        &echo,
                    ) else {
                        break;
                    };
                    response = session
                        .authenticate_keyboard_interactive_respond(answers)
                        .await?;
                }
            }
        }
    }

    if !authed {
        return Err(format!(
            "SSH authentication failed (remaining methods: {})",
            remaining.join(",")
        )
        .into());
    }

    let channel = session.channel_open_session().await?;
    channel
        .request_pty(
            true,
            &params.term,
            params.columns,
            params.rows,
            params.width_px,
            params.height_px,
            &[],
        )
        .await?;
    channel.request_shell(true).await?;
    Ok((session, channel))
}

// ---------------------------------------------------------------------------
// JNI entry points
// ---------------------------------------------------------------------------

#[cfg(feature = "jni")]
fn jstring(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s)
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default()
}

#[cfg(feature = "jni")]
fn throw(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new("java/lang/RuntimeException", message);
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_connect(
    mut env: JNIEnv,
    _this: JObject,
    host: JString,
    port: jint,
    username: JString,
    term: JString,
    columns: jint,
    rows: jint,
    width_px: jint,
    height_px: jint,
    keepalive_ms: jlong,
    compression: jboolean,
    callbacks_obj: JObject,
) -> jlong {
    let params = ConnectParams {
        host: jstring(&mut env, &host),
        port: port as u16,
        username: jstring(&mut env, &username),
        term: jstring(&mut env, &term),
        columns: columns.max(1) as u32,
        rows: rows.max(1) as u32,
        width_px: width_px.max(0) as u32,
        height_px: height_px.max(0) as u32,
        keepalive_ms,
        compression: compression != 0,
    };
    let vm = match env.get_java_vm() {
        Ok(vm) => vm,
        Err(e) => {
            throw(&mut env, &format!("get_java_vm failed: {e}"));
            return -1;
        }
    };
    let global = match env.new_global_ref(&callbacks_obj) {
        Ok(g) => g,
        Err(e) => {
            throw(&mut env, &format!("new_global_ref failed: {e}"));
            return -1;
        }
    };
    let callbacks: Arc<dyn Callbacks> = Arc::new(JavaCallbacks { vm, obj: global });
    match start_session(&params, callbacks) {
        Ok(id) => id,
        Err(e) => {
            throw(&mut env, &e);
            -1
        }
    }
}

/// Shared by JNI and C ABI: build runtime, connect (blocking), spawn the
/// reader task, register the session, return its handle id.
fn start_session(params: &ConnectParams, callbacks: Arc<dyn Callbacks>) -> Result<i64, String> {
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .build()
        .map_err(|e| format!("tokio runtime failed: {e}"))?;

    let (handle, channel) = runtime
        .block_on(connect_async(params, callbacks.clone()))
        .map_err(|e| format!("russh connect failed: {e}"))?;

    let (mut read_half, write_half) = channel.split();
    let reader_callbacks = callbacks.clone();
    runtime.spawn(async move {
        let mut error: Option<String> = None;
        loop {
            match read_half.wait().await {
                Some(ChannelMsg::Data { data }) => reader_callbacks.on_data(&data, false),
                Some(ChannelMsg::ExtendedData { data, ext }) => {
                    reader_callbacks.on_data(&data, ext == 1)
                }
                Some(ChannelMsg::ExitStatus { exit_status }) => {
                    reader_callbacks.on_exit(exit_status as i32, None, false, None)
                }
                Some(ChannelMsg::ExitSignal {
                    signal_name,
                    core_dumped,
                    error_message,
                    ..
                }) => reader_callbacks.on_exit(
                    -1,
                    Some(&format!("{signal_name:?}")),
                    core_dumped,
                    Some(&error_message),
                ),
                Some(ChannelMsg::Eof) | Some(ChannelMsg::Close) => break,
                Some(ChannelMsg::OpenFailure(f)) => {
                    error = Some(format!("channel open failure: {f:?}"));
                    break;
                }
                Some(_) => {}
                None => break,
            }
        }
        reader_callbacks.on_closed(error.as_deref());
    });

    let session = Arc::new(Session {
        runtime,
        handle: Arc::new(handle),
        writer: Arc::new(write_half),
    });
    let id = NEXT_ID.fetch_add(1, Ordering::SeqCst);
    sessions().lock().unwrap().insert(id, session);
    Ok(id)
}

fn session_write(handle: i64, bytes: Vec<u8>) {
    let Some(session) = get_session(handle) else { return };
    let writer = session.writer.clone();
    session.runtime.spawn(async move {
        let _ = writer.data_bytes(bytes).await;
    });
}

fn session_resize(handle: i64, columns: i32, rows: i32, width_px: i32, height_px: i32) {
    let Some(session) = get_session(handle) else { return };
    let writer = session.writer.clone();
    session.runtime.spawn(async move {
        let _ = writer
            .window_change(
                columns.max(1) as u32,
                rows.max(1) as u32,
                width_px.max(0) as u32,
                height_px.max(0) as u32,
            )
            .await;
    });
}

fn session_close(handle: i64) {
    let session = sessions().lock().unwrap().remove(&handle);
    if let Some(session) = session {
        // Drop the runtime off the calling thread; shutdown may block.
        std::thread::spawn(move || {
            let writer = session.writer.clone();
            let handle = session.handle.clone();
            session.runtime.block_on(async move {
                let _ = writer.eof().await;
                let _ = writer.close().await;
                let _ = handle
                    .disconnect(Disconnect::ByApplication, "", "English")
                    .await;
            });
            drop(session);
        });
    }
}

fn get_session(handle: i64) -> Option<Arc<Session>> {
    sessions().lock().unwrap().get(&handle).cloned()
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_write(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    data: JByteArray,
) {
    let Ok(bytes) = env.convert_byte_array(&data) else { return };
    session_write(handle, bytes);
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_resize(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    columns: jint,
    rows: jint,
    width_px: jint,
    height_px: jint,
) {
    session_resize(handle, columns, rows, width_px, height_px);
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_close(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    session_close(handle);
}

// ---------------------------------------------------------------------------
// C ABI entry points (iOS cinterop; see include/cb_russh.h)
// ---------------------------------------------------------------------------

use std::ffi::{c_char, c_void, CStr, CString};

type COnData = unsafe extern "C" fn(*mut c_void, *const u8, i32, i32);
type COnExit = unsafe extern "C" fn(*mut c_void, i32, *const c_char, i32, *const c_char);
type COnClosed = unsafe extern "C" fn(*mut c_void, *const c_char);
type CVerifyHostKey =
    unsafe extern "C" fn(*mut c_void, *const c_char, i32, *const c_char, *const c_char, *const c_char, i32) -> i32;
type COnBanner = unsafe extern "C" fn(*mut c_void, *const c_char);
type COnAuthMethods = unsafe extern "C" fn(*mut c_void, *const c_char);
type COnConnectionInfo =
    unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char, *const c_char, *const c_char, *const c_char);
type CPasswordNeeded =
    unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char, *mut c_char, i32) -> i32;
type CPublicKeysNeeded =
    unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char, *mut c_char, i32) -> i32;
type CSignRequest =
    unsafe extern "C" fn(*mut c_void, *const c_char, *const u8, i32, *mut u8, i32) -> i32;
type CKeyboardInteractive = unsafe extern "C" fn(
    *mut c_void,
    *const c_char,
    *const c_char,
    *const c_char,
    *const c_char,
    *const c_char,
    *mut c_char,
    i32,
) -> i32;

/// Mirror of CbRusshCallbacks in include/cb_russh.h.
#[repr(C)]
pub struct CbRusshCallbacks {
    on_data: Option<COnData>,
    on_exit: Option<COnExit>,
    on_closed: Option<COnClosed>,
    verify_host_key: Option<CVerifyHostKey>,
    on_banner: Option<COnBanner>,
    on_auth_methods: Option<COnAuthMethods>,
    on_connection_info: Option<COnConnectionInfo>,
    password_needed: Option<CPasswordNeeded>,
    public_keys_needed: Option<CPublicKeysNeeded>,
    sign_request: Option<CSignRequest>,
    keyboard_interactive: Option<CKeyboardInteractive>,
}

struct CCallbacks {
    callbacks: CbRusshCallbacks,
    // Opaque host pointer (Kotlin StableRef). The host guarantees it stays
    // valid until close; callbacks only pass it back, never dereference.
    user: usize,
}

fn cstr(s: &str) -> CString {
    // Interior NULs cannot cross a C string; replace rather than fail.
    CString::new(s.replace('\0', " ")).unwrap_or_else(|_| CString::new("").unwrap())
}

fn read_out(buf: &[u8], len: i32) -> Option<Vec<u8>> {
    if len < 0 || len as usize > buf.len() {
        return None;
    }
    Some(buf[..len as usize].to_vec())
}

impl Callbacks for CCallbacks {
    fn on_data(&self, data: &[u8], stderr: bool) {
        if let Some(f) = self.callbacks.on_data {
            unsafe { f(self.user as *mut c_void, data.as_ptr(), data.len() as i32, stderr as i32) }
        }
    }

    fn on_exit(&self, status: i32, signal: Option<&str>, core_dumped: bool, message: Option<&str>) {
        if let Some(f) = self.callbacks.on_exit {
            let sig = signal.map(cstr);
            let msg = message.map(cstr);
            unsafe {
                f(
                    self.user as *mut c_void,
                    status,
                    sig.as_ref().map_or(std::ptr::null(), |s| s.as_ptr()),
                    core_dumped as i32,
                    msg.as_ref().map_or(std::ptr::null(), |s| s.as_ptr()),
                )
            }
        }
    }

    fn on_closed(&self, error: Option<&str>) {
        if let Some(f) = self.callbacks.on_closed {
            let err = error.map(cstr);
            unsafe {
                f(
                    self.user as *mut c_void,
                    err.as_ref().map_or(std::ptr::null(), |s| s.as_ptr()),
                )
            }
        }
    }

    fn verify_host_key(
        &self,
        hostname: &str,
        port: u16,
        algorithm: &str,
        openssh_key: &str,
        fingerprint_sha256: &str,
        is_certificate: bool,
    ) -> bool {
        let Some(f) = self.callbacks.verify_host_key else {
            return false;
        };
        let host = cstr(hostname);
        let algo = cstr(algorithm);
        let key = cstr(openssh_key);
        let fp = cstr(fingerprint_sha256);
        unsafe {
            f(
                self.user as *mut c_void,
                host.as_ptr(),
                port as i32,
                algo.as_ptr(),
                key.as_ptr(),
                fp.as_ptr(),
                is_certificate as i32,
            ) != 0
        }
    }

    fn on_banner(&self, message: &str) {
        if let Some(f) = self.callbacks.on_banner {
            let msg = cstr(message);
            unsafe { f(self.user as *mut c_void, msg.as_ptr()) }
        }
    }

    fn on_auth_methods(&self, methods: &[String]) {
        if let Some(f) = self.callbacks.on_auth_methods {
            let joined = cstr(&methods.join("\n"));
            unsafe { f(self.user as *mut c_void, joined.as_ptr()) }
        }
    }

    fn on_connection_info(&self, kex: &str, host_key: &str, cipher: &str, mac: &str, compression: &str) {
        if let Some(f) = self.callbacks.on_connection_info {
            let args: Vec<CString> = [kex, host_key, cipher, mac, compression]
                .iter()
                .map(|s| cstr(s))
                .collect();
            unsafe {
                f(
                    self.user as *mut c_void,
                    args[0].as_ptr(),
                    args[1].as_ptr(),
                    args[2].as_ptr(),
                    args[3].as_ptr(),
                    args[4].as_ptr(),
                )
            }
        }
    }

    fn password_needed(&self, hostname: &str, username: &str) -> Option<String> {
        let f = self.callbacks.password_needed?;
        let host = cstr(hostname);
        let user = cstr(username);
        let mut buf = vec![0u8; 4096];
        let len = unsafe {
            f(
                self.user as *mut c_void,
                host.as_ptr(),
                user.as_ptr(),
                buf.as_mut_ptr() as *mut c_char,
                buf.len() as i32,
            )
        };
        String::from_utf8(read_out(&buf, len)?).ok()
    }

    fn public_keys_needed(&self, hostname: &str, username: &str) -> Vec<String> {
        let Some(f) = self.callbacks.public_keys_needed else {
            return Vec::new();
        };
        let host = cstr(hostname);
        let user = cstr(username);
        let mut buf = vec![0u8; 65536];
        let len = unsafe {
            f(
                self.user as *mut c_void,
                host.as_ptr(),
                user.as_ptr(),
                buf.as_mut_ptr() as *mut c_char,
                buf.len() as i32,
            )
        };
        match read_out(&buf, len).and_then(|b| String::from_utf8(b).ok()) {
            Some(s) if !s.is_empty() => s.split('\n').map(|e| e.to_string()).collect(),
            _ => Vec::new(),
        }
    }

    fn sign_request(&self, key_id: &str, data: &[u8]) -> Option<Vec<u8>> {
        let f = self.callbacks.sign_request?;
        let id = cstr(key_id);
        let mut buf = vec![0u8; 16384];
        let len = unsafe {
            f(
                self.user as *mut c_void,
                id.as_ptr(),
                data.as_ptr(),
                data.len() as i32,
                buf.as_mut_ptr(),
                buf.len() as i32,
            )
        };
        read_out(&buf, len)
    }

    fn keyboard_interactive(
        &self,
        hostname: &str,
        name: &str,
        instruction: &str,
        prompts: &[String],
        echo: &[bool],
    ) -> Option<Vec<String>> {
        let f = self.callbacks.keyboard_interactive?;
        let host = cstr(hostname);
        let name_c = cstr(name);
        let instr_c = cstr(instruction);
        let prompts_c = cstr(&prompts.join("\u{1e}"));
        let echo_c = cstr(
            &echo
                .iter()
                .map(|b| if *b { '1' } else { '0' })
                .collect::<String>(),
        );
        let mut buf = vec![0u8; 65536];
        let len = unsafe {
            f(
                self.user as *mut c_void,
                host.as_ptr(),
                name_c.as_ptr(),
                instr_c.as_ptr(),
                prompts_c.as_ptr(),
                echo_c.as_ptr(),
                buf.as_mut_ptr() as *mut c_char,
                buf.len() as i32,
            )
        };
        let answers = String::from_utf8(read_out(&buf, len)?).ok()?;
        if prompts.is_empty() {
            return Some(Vec::new());
        }
        Some(answers.split('\u{1e}').map(|a| a.to_string()).collect())
    }
}

unsafe fn c_string(ptr: *const c_char) -> String {
    if ptr.is_null() {
        return String::new();
    }
    CStr::from_ptr(ptr).to_string_lossy().into_owned()
}

/// # Safety
/// All pointers must follow include/cb_russh.h: NUL-terminated strings,
/// callbacks/user valid for the session lifetime.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_connect(
    host: *const c_char,
    port: i32,
    username: *const c_char,
    term: *const c_char,
    columns: i32,
    rows: i32,
    width_px: i32,
    height_px: i32,
    keepalive_ms: i64,
    compression: i32,
    callbacks: *const CbRusshCallbacks,
    user: *mut c_void,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i64 {
    let params = ConnectParams {
        host: c_string(host),
        port: port.clamp(0, 65535) as u16,
        username: c_string(username),
        term: c_string(term),
        columns: columns.max(1) as u32,
        rows: rows.max(1) as u32,
        width_px: width_px.max(0) as u32,
        height_px: height_px.max(0) as u32,
        keepalive_ms,
        compression: compression != 0,
    };
    if callbacks.is_null() {
        write_err(err_buf, err_cap, "cb_russh_connect: callbacks is null");
        return -1;
    }
    // Copy the function-pointer table; the host struct itself may be a
    // stack temporary that only lives for this call.
    let table = CbRusshCallbacks {
        on_data: (*callbacks).on_data,
        on_exit: (*callbacks).on_exit,
        on_closed: (*callbacks).on_closed,
        verify_host_key: (*callbacks).verify_host_key,
        on_banner: (*callbacks).on_banner,
        on_auth_methods: (*callbacks).on_auth_methods,
        on_connection_info: (*callbacks).on_connection_info,
        password_needed: (*callbacks).password_needed,
        public_keys_needed: (*callbacks).public_keys_needed,
        sign_request: (*callbacks).sign_request,
        keyboard_interactive: (*callbacks).keyboard_interactive,
    };
    let callbacks: Arc<dyn Callbacks> = Arc::new(CCallbacks {
        callbacks: table,
        user: user as usize,
    });
    match start_session(&params, callbacks) {
        Ok(id) => id,
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

unsafe fn write_err(err_buf: *mut c_char, err_cap: i32, message: &str) {
    if err_buf.is_null() || err_cap <= 0 {
        return;
    }
    let bytes = message.as_bytes();
    let n = bytes.len().min(err_cap as usize - 1);
    std::ptr::copy_nonoverlapping(bytes.as_ptr(), err_buf as *mut u8, n);
    *err_buf.add(n) = 0;
}

/// # Safety
/// `data` must point to `len` readable bytes.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_write(handle: i64, data: *const u8, len: i32) {
    if data.is_null() || len <= 0 {
        return;
    }
    let bytes = std::slice::from_raw_parts(data, len as usize).to_vec();
    session_write(handle, bytes);
}

#[no_mangle]
pub extern "C" fn cb_russh_resize(handle: i64, columns: i32, rows: i32, width_px: i32, height_px: i32) {
    session_resize(handle, columns, rows, width_px, height_px);
}

#[no_mangle]
pub extern "C" fn cb_russh_close(handle: i64) {
    session_close(handle);
}

// Keep JClass referenced for future static entry points.
#[cfg(feature = "jni")]
#[allow(dead_code)]
fn _unused(_: JClass) {}

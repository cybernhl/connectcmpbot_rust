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
//! Scope: connect + host-key verify + password / publickey (external
//! signer) / keyboard-interactive auth + PTY shell channel + resize +
//! close, plus the session+channel model (批一地基): extra channels
//! with PTY/shell/exec/subsystem/env/signal requests. Channel requests
//! wait for the server's success/failure reply (russh only enqueues the
//! request; the reply arrives as ChannelMsg::Success/Failure on the
//! read half, correlated FIFO here) and report rejection as an error,
//! never fake success. Forwarding/X11/agent/SFTP are not exposed here
//! yet; the Kotlin layer reports them as UnsupportedSshFeature.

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

/// Per-channel events (main shell channel and every extra channel).
/// `on_closed` fires exactly once per channel.
trait ChannelCallbacks: Send + Sync {
    fn on_data(&self, data: &[u8], stderr: bool);
    fn on_exit(&self, status: i32, signal: Option<&str>, core_dumped: bool, message: Option<&str>);
    fn on_closed(&self, error: Option<&str>);
}

/// Synchronous callbacks into the host (Kotlin). Implementations bridge
/// the suspend SshCallbacks with runBlocking on the calling tokio thread.
trait Callbacks: ChannelCallbacks {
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
impl ChannelCallbacks for JavaCallbacks {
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
}

#[cfg(feature = "jni")]
impl Callbacks for JavaCallbacks {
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

    let (read_half, write_half) = channel.split();
    // Main shell channel: PTY/shell requests were sent without waiting
    // for replies during connect, so no pending-reply queue here.
    spawn_channel_reader(
        &runtime,
        read_half,
        callbacks.clone(),
        None,
        Arc::new(std::sync::atomic::AtomicBool::new(false)),
    );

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
    // Extra channels die with the session runtime; drop their registry
    // entries so stale channel ids cannot be reused after close. The
    // host is expected to close channels first (Kotlin transport does).
    channels()
        .lock()
        .unwrap()
        .retain(|_, channel| channel.session_id != handle);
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

// ---------------------------------------------------------------------------
// Channel model (批一地基): extra session channels on a connected session
// ---------------------------------------------------------------------------

use std::collections::VecDeque;
use std::sync::atomic::AtomicBool;
use tokio::sync::{mpsc, oneshot};

/// How long a channel request waits for the server's success/failure
/// reply before reporting an error instead of hanging forever.
const CHANNEL_REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
/// After close() asks the server to close, how long to wait for the
/// reader to end on its own before aborting it (callback cleanup).
const CHANNEL_CLOSE_GRACE: Duration = Duration::from_secs(5);

enum ChannelWriteMsg {
    Data(Vec<u8>),
    Resize(u32, u32, u32, u32),
    Eof,
    Close,
}

struct ChannelState {
    session_id: i64,
    writer: Arc<russh::ChannelWriteHalf<client::Msg>>,
    /// FIFO of outstanding want_reply requests. russh request methods
    /// only enqueue; ChannelMsg::Success/Failure on the read half are
    /// the replies, in request order (SSH channel requests reply in
    /// order). The reader resolves the front entry.
    pending: Arc<tokio::sync::Mutex<VecDeque<oneshot::Sender<bool>>>>,
    /// Serializes want_reply requests so at most one is outstanding:
    /// reply correlation stays unambiguous even if the host races calls.
    request_lock: tokio::sync::Mutex<()>,
    /// Ordered write queue: a single writer task drains it, so data /
    /// resize / eof / close reach the server in call order (spawn-per-
    /// write would race on the multi-thread runtime).
    write_tx: mpsc::UnboundedSender<ChannelWriteMsg>,
    callbacks: Arc<dyn ChannelCallbacks>,
    closed_fired: Arc<AtomicBool>,
    reader_abort: Mutex<Option<tokio::task::AbortHandle>>,
}

fn channels() -> &'static Mutex<HashMap<i64, Arc<ChannelState>>> {
    static CHANNELS: OnceLock<Mutex<HashMap<i64, Arc<ChannelState>>>> = OnceLock::new();
    CHANNELS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn get_channel(channel_id: i64) -> Option<Arc<ChannelState>> {
    channels().lock().unwrap().get(&channel_id).cloned()
}

/// Reader task shared by the main shell channel and extra channels.
/// Fires `on_closed` exactly once (guarded by `closed_fired`, shared
/// with the close-grace abort path).
fn spawn_channel_reader(
    runtime: &tokio::runtime::Runtime,
    mut read_half: russh::ChannelReadHalf,
    callbacks: Arc<dyn ChannelCallbacks>,
    pending: Option<Arc<tokio::sync::Mutex<VecDeque<oneshot::Sender<bool>>>>>,
    closed_fired: Arc<AtomicBool>,
) -> tokio::task::AbortHandle {
    let task = runtime.spawn(async move {
        let mut error: Option<String> = None;
        loop {
            match read_half.wait().await {
                Some(ChannelMsg::Data { data }) => callbacks.on_data(&data, false),
                Some(ChannelMsg::ExtendedData { data, ext }) => {
                    callbacks.on_data(&data, ext == 1)
                }
                Some(ChannelMsg::Success) => {
                    if let Some(pending) = &pending {
                        if let Some(tx) = pending.lock().await.pop_front() {
                            let _ = tx.send(true);
                        }
                    }
                }
                Some(ChannelMsg::Failure) => {
                    if let Some(pending) = &pending {
                        if let Some(tx) = pending.lock().await.pop_front() {
                            let _ = tx.send(false);
                        }
                    }
                }
                Some(ChannelMsg::ExitStatus { exit_status }) => {
                    callbacks.on_exit(exit_status as i32, None, false, None)
                }
                Some(ChannelMsg::ExitSignal {
                    signal_name,
                    core_dumped,
                    error_message,
                    ..
                }) => callbacks.on_exit(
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
        // Any request still waiting for a reply will never get one.
        if let Some(pending) = &pending {
            pending.lock().await.clear();
        }
        if !closed_fired.swap(true, Ordering::SeqCst) {
            callbacks.on_closed(error.as_deref());
        }
    });
    task.abort_handle()
}

/// Open an extra session channel. Blocks the calling thread until the
/// server accepts/rejects the channel open; must not be called from a
/// tokio worker thread of this session's runtime.
fn session_open_channel(
    session_id: i64,
    callbacks: Arc<dyn ChannelCallbacks>,
) -> Result<i64, String> {
    let session = get_session(session_id)
        .ok_or_else(|| format!("russh session {session_id} not found (closed?)"))?;
    let channel = session
        .runtime
        .block_on(session.handle.channel_open_session())
        .map_err(|e| format!("russh channel open failed: {e}"))?;
    let (read_half, write_half) = channel.split();
    let writer = Arc::new(write_half);
    let pending = Arc::new(tokio::sync::Mutex::new(VecDeque::new()));
    let closed_fired = Arc::new(AtomicBool::new(false));
    let reader_abort = spawn_channel_reader(
        &session.runtime,
        read_half,
        callbacks.clone(),
        Some(pending.clone()),
        closed_fired.clone(),
    );
    let (write_tx, mut write_rx) = mpsc::unbounded_channel::<ChannelWriteMsg>();
    let queue_writer = writer.clone();
    session.runtime.spawn(async move {
        while let Some(msg) = write_rx.recv().await {
            match msg {
                ChannelWriteMsg::Data(bytes) => {
                    let _ = queue_writer.data_bytes(bytes).await;
                }
                ChannelWriteMsg::Resize(cols, rows, width_px, height_px) => {
                    let _ = queue_writer
                        .window_change(cols, rows, width_px, height_px)
                        .await;
                }
                ChannelWriteMsg::Eof => {
                    let _ = queue_writer.eof().await;
                }
                ChannelWriteMsg::Close => {
                    let _ = queue_writer.close().await;
                    break;
                }
            }
        }
    });
    let state = Arc::new(ChannelState {
        session_id,
        writer,
        pending,
        request_lock: tokio::sync::Mutex::new(()),
        write_tx,
        callbacks,
        closed_fired,
        reader_abort: Mutex::new(Some(reader_abort)),
    });
    let id = NEXT_ID.fetch_add(1, Ordering::SeqCst);
    channels().lock().unwrap().insert(id, state);
    Ok(id)
}

enum ChannelRequest {
    Pty { term: String, columns: u32, rows: u32, width_px: u32, height_px: u32 },
    Shell,
    Exec(String),
    Subsystem(String),
    Env(String, String),
}

impl ChannelRequest {
    fn describe(&self) -> String {
        match self {
            ChannelRequest::Pty { .. } => "pty".into(),
            ChannelRequest::Shell => "shell".into(),
            ChannelRequest::Exec(cmd) => format!("exec '{cmd}'"),
            ChannelRequest::Subsystem(name) => format!("subsystem '{name}'"),
            ChannelRequest::Env(name, _) => format!("env '{name}'"),
        }
    }

    async fn send(&self, writer: &russh::ChannelWriteHalf<client::Msg>) -> Result<(), russh::Error> {
        match self {
            ChannelRequest::Pty { term, columns, rows, width_px, height_px } => {
                writer
                    .request_pty(true, term, *columns, *rows, *width_px, *height_px, &[])
                    .await
            }
            ChannelRequest::Shell => writer.request_shell(true).await,
            ChannelRequest::Exec(cmd) => writer.exec(true, cmd.clone()).await,
            ChannelRequest::Subsystem(name) => writer.request_subsystem(true, name.clone()).await,
            ChannelRequest::Env(name, value) => {
                writer.set_env(true, name.clone(), value.clone()).await
            }
        }
    }
}

/// Send a want_reply channel request and block until the server's
/// success/failure reply. Rejection and timeout are errors, never
/// reported as success.
fn channel_request(channel_id: i64, request: ChannelRequest) -> Result<(), String> {
    let channel = get_channel(channel_id)
        .ok_or_else(|| format!("russh channel {channel_id} not found (closed?)"))?;
    let session = get_session(channel.session_id)
        .ok_or_else(|| format!("russh session {} not found (closed?)", channel.session_id))?;
    let describe = request.describe();
    session.runtime.block_on(async {
        let _guard = channel.request_lock.lock().await;
        let (tx, rx) = oneshot::channel::<bool>();
        channel.pending.lock().await.push_back(tx);
        if let Err(e) = request.send(&channel.writer).await {
            channel.pending.lock().await.pop_back();
            return Err(format!("russh channel {describe} request send failed: {e}"));
        }
        match tokio::time::timeout(CHANNEL_REQUEST_TIMEOUT, rx).await {
            Ok(Ok(true)) => Ok(()),
            Ok(Ok(false)) => Err(format!(
                "russh channel {describe} request rejected by server"
            )),
            Ok(Err(_)) => Err(format!(
                "russh channel {describe} request failed: channel closed before reply"
            )),
            Err(_) => {
                channel.pending.lock().await.pop_front();
                Err(format!(
                    "russh channel {describe} request timed out waiting for server reply"
                ))
            }
        }
    })
}

/// Signal requests carry no reply (RFC 4254 want_reply is FALSE), so
/// this only proves the request was handed to the session, not that
/// the remote process acted on it.
fn channel_signal(channel_id: i64, signal_name: &str) -> Result<(), String> {
    let channel = get_channel(channel_id)
        .ok_or_else(|| format!("russh channel {channel_id} not found (closed?)"))?;
    let session = get_session(channel.session_id)
        .ok_or_else(|| format!("russh session {} not found (closed?)", channel.session_id))?;
    let signal = parse_signal(signal_name)?;
    let writer = channel.writer.clone();
    session
        .runtime
        .block_on(async move { writer.signal(signal).await })
        .map_err(|e| format!("russh channel signal '{signal_name}' send failed: {e}"))
}

fn parse_signal(name: &str) -> Result<russh::Sig, String> {
    let upper = name.trim().to_ascii_uppercase();
    let bare = upper.strip_prefix("SIG").unwrap_or(&upper);
    if bare.is_empty() {
        return Err("russh channel signal name is empty".into());
    }
    Ok(match bare {
        "ABRT" => russh::Sig::ABRT,
        "ALRM" => russh::Sig::ALRM,
        "FPE" => russh::Sig::FPE,
        "HUP" => russh::Sig::HUP,
        "ILL" => russh::Sig::ILL,
        "INT" => russh::Sig::INT,
        "KILL" => russh::Sig::KILL,
        "PIPE" => russh::Sig::PIPE,
        "QUIT" => russh::Sig::QUIT,
        "SEGV" => russh::Sig::SEGV,
        "TERM" => russh::Sig::TERM,
        "USR1" => russh::Sig::USR1,
        other => russh::Sig::Custom(other.to_string()),
    })
}

fn channel_write(channel_id: i64, bytes: Vec<u8>) {
    if let Some(channel) = get_channel(channel_id) {
        let _ = channel.write_tx.send(ChannelWriteMsg::Data(bytes));
    }
}

fn channel_resize(channel_id: i64, columns: i32, rows: i32, width_px: i32, height_px: i32) {
    if let Some(channel) = get_channel(channel_id) {
        let _ = channel.write_tx.send(ChannelWriteMsg::Resize(
            columns.max(1) as u32,
            rows.max(1) as u32,
            width_px.max(0) as u32,
            height_px.max(0) as u32,
        ));
    }
}

fn channel_eof(channel_id: i64) {
    if let Some(channel) = get_channel(channel_id) {
        let _ = channel.write_tx.send(ChannelWriteMsg::Eof);
    }
}

fn channel_close(channel_id: i64) {
    let Some(channel) = channels().lock().unwrap().remove(&channel_id) else {
        return;
    };
    let _ = channel.write_tx.send(ChannelWriteMsg::Eof);
    let _ = channel.write_tx.send(ChannelWriteMsg::Close);
    // If the server never closes its side, abort the reader after a
    // grace period so on_closed still fires (host callback cleanup).
    if let Some(session) = get_session(channel.session_id) {
        session.runtime.spawn(async move {
            tokio::time::sleep(CHANNEL_CLOSE_GRACE).await;
            if !channel.closed_fired.swap(true, Ordering::SeqCst) {
                if let Some(abort) = channel.reader_abort.lock().unwrap().take() {
                    abort.abort();
                }
                channel.callbacks.on_closed(None);
            }
        });
    } else if !channel.closed_fired.swap(true, Ordering::SeqCst) {
        channel.callbacks.on_closed(None);
    }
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

/// Open an extra session channel; callbacks object implements
/// RusshChannelCallbacks (onData/onStderr/onExit/onClosed).
#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_openChannel(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    callbacks_obj: JObject,
) -> jlong {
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
    let callbacks: Arc<dyn ChannelCallbacks> = Arc::new(JavaCallbacks { vm, obj: global });
    match session_open_channel(handle, callbacks) {
        Ok(id) => id,
        Err(e) => {
            throw(&mut env, &e);
            -1
        }
    }
}

#[cfg(feature = "jni")]
fn jni_channel_request(env: &mut JNIEnv, channel_id: jlong, request: ChannelRequest) {
    if let Err(e) = channel_request(channel_id, request) {
        throw(env, &e);
    }
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelRequestPty(
    mut env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
    term: JString,
    columns: jint,
    rows: jint,
    width_px: jint,
    height_px: jint,
) {
    let term = jstring(&mut env, &term);
    jni_channel_request(
        &mut env,
        channel_id,
        ChannelRequest::Pty {
            term,
            columns: columns.max(1) as u32,
            rows: rows.max(1) as u32,
            width_px: width_px.max(0) as u32,
            height_px: height_px.max(0) as u32,
        },
    );
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelRequestShell(
    mut env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
) {
    jni_channel_request(&mut env, channel_id, ChannelRequest::Shell);
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelExec(
    mut env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
    command: JString,
) {
    let command = jstring(&mut env, &command);
    jni_channel_request(&mut env, channel_id, ChannelRequest::Exec(command));
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelRequestSubsystem(
    mut env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
    name: JString,
) {
    let name = jstring(&mut env, &name);
    jni_channel_request(&mut env, channel_id, ChannelRequest::Subsystem(name));
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelSetEnv(
    mut env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
    name: JString,
    value: JString,
) {
    let name = jstring(&mut env, &name);
    let value = jstring(&mut env, &value);
    jni_channel_request(&mut env, channel_id, ChannelRequest::Env(name, value));
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelSignal(
    mut env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
    signal_name: JString,
) {
    let signal_name = jstring(&mut env, &signal_name);
    if let Err(e) = channel_signal(channel_id, &signal_name) {
        throw(&mut env, &e);
    }
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelWrite(
    env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
    data: JByteArray,
) {
    let Ok(bytes) = env.convert_byte_array(&data) else { return };
    channel_write(channel_id, bytes);
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelResize(
    _env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
    columns: jint,
    rows: jint,
    width_px: jint,
    height_px: jint,
) {
    channel_resize(channel_id, columns, rows, width_px, height_px);
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelEof(
    _env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
) {
    channel_eof(channel_id);
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_channelClose(
    _env: JNIEnv,
    _this: JObject,
    channel_id: jlong,
) {
    channel_close(channel_id);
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
    pub on_data: Option<COnData>,
    pub on_exit: Option<COnExit>,
    pub on_closed: Option<COnClosed>,
    pub verify_host_key: Option<CVerifyHostKey>,
    pub on_banner: Option<COnBanner>,
    pub on_auth_methods: Option<COnAuthMethods>,
    pub on_connection_info: Option<COnConnectionInfo>,
    pub password_needed: Option<CPasswordNeeded>,
    pub public_keys_needed: Option<CPublicKeysNeeded>,
    pub sign_request: Option<CSignRequest>,
    pub keyboard_interactive: Option<CKeyboardInteractive>,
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

impl ChannelCallbacks for CCallbacks {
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
}

impl Callbacks for CCallbacks {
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

/// Mirror of CbRusshChannelCallbacks in include/cb_russh.h.
#[repr(C)]
pub struct CbRusshChannelCallbacks {
    pub on_data: Option<COnData>,
    pub on_exit: Option<COnExit>,
    pub on_closed: Option<COnClosed>,
}

struct CChannelCallbacks {
    callbacks: CbRusshChannelCallbacks,
    user: usize,
}

impl ChannelCallbacks for CChannelCallbacks {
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
}

/// # Safety
/// All pointers must follow include/cb_russh.h: callbacks/user valid
/// until the channel's on_closed fires.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_open_channel(
    handle: i64,
    callbacks: *const CbRusshChannelCallbacks,
    user: *mut c_void,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i64 {
    if callbacks.is_null() {
        write_err(err_buf, err_cap, "cb_russh_open_channel: callbacks is null");
        return -1;
    }
    let table = CbRusshChannelCallbacks {
        on_data: (*callbacks).on_data,
        on_exit: (*callbacks).on_exit,
        on_closed: (*callbacks).on_closed,
    };
    let callbacks: Arc<dyn ChannelCallbacks> = Arc::new(CChannelCallbacks {
        callbacks: table,
        user: user as usize,
    });
    match session_open_channel(handle, callbacks) {
        Ok(id) => id,
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

unsafe fn c_channel_request(
    channel_id: i64,
    request: ChannelRequest,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    match channel_request(channel_id, request) {
        Ok(()) => 0,
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

/// # Safety
/// String pointers must be NUL-terminated; err_buf/err_cap as in header.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_channel_request_pty(
    channel_id: i64,
    term: *const c_char,
    columns: i32,
    rows: i32,
    width_px: i32,
    height_px: i32,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    c_channel_request(
        channel_id,
        ChannelRequest::Pty {
            term: c_string(term),
            columns: columns.max(1) as u32,
            rows: rows.max(1) as u32,
            width_px: width_px.max(0) as u32,
            height_px: height_px.max(0) as u32,
        },
        err_buf,
        err_cap,
    )
}

#[no_mangle]
pub unsafe extern "C" fn cb_russh_channel_request_shell(
    channel_id: i64,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    c_channel_request(channel_id, ChannelRequest::Shell, err_buf, err_cap)
}

/// # Safety
/// String pointers must be NUL-terminated; err_buf/err_cap as in header.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_channel_exec(
    channel_id: i64,
    command: *const c_char,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    c_channel_request(
        channel_id,
        ChannelRequest::Exec(c_string(command)),
        err_buf,
        err_cap,
    )
}

/// # Safety
/// String pointers must be NUL-terminated; err_buf/err_cap as in header.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_channel_request_subsystem(
    channel_id: i64,
    name: *const c_char,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    c_channel_request(
        channel_id,
        ChannelRequest::Subsystem(c_string(name)),
        err_buf,
        err_cap,
    )
}

/// # Safety
/// String pointers must be NUL-terminated; err_buf/err_cap as in header.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_channel_set_env(
    channel_id: i64,
    name: *const c_char,
    value: *const c_char,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    c_channel_request(
        channel_id,
        ChannelRequest::Env(c_string(name), c_string(value)),
        err_buf,
        err_cap,
    )
}

/// # Safety
/// String pointers must be NUL-terminated; err_buf/err_cap as in header.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_channel_signal(
    channel_id: i64,
    signal_name: *const c_char,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    match channel_signal(channel_id, &c_string(signal_name)) {
        Ok(()) => 0,
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

/// # Safety
/// `data` must point to `len` readable bytes.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_channel_write(channel_id: i64, data: *const u8, len: i32) {
    if data.is_null() || len <= 0 {
        return;
    }
    let bytes = std::slice::from_raw_parts(data, len as usize).to_vec();
    channel_write(channel_id, bytes);
}

#[no_mangle]
pub extern "C" fn cb_russh_channel_resize(
    channel_id: i64,
    columns: i32,
    rows: i32,
    width_px: i32,
    height_px: i32,
) {
    channel_resize(channel_id, columns, rows, width_px, height_px);
}

#[no_mangle]
pub extern "C" fn cb_russh_channel_eof(channel_id: i64) {
    channel_eof(channel_id);
}

#[no_mangle]
pub extern "C" fn cb_russh_channel_close(channel_id: i64) {
    channel_close(channel_id);
}

// Keep JClass referenced for future static entry points.
#[cfg(feature = "jni")]
#[allow(dead_code)]
fn _unused(_: JClass) {}

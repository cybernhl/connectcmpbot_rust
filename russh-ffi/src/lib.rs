//! russh JNI bridge for shared-communication's RusshTransport.
//!
//! Kotlin side: `idv.neo.communication.russh.RusshNative` +
//! `RusshNativeCallbacks`. The native connect call blocks until SSH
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

use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use jni::{JNIEnv, JavaVM};
use russh::client::AuthResult;
use russh::client::{self, KeyboardInteractiveAuthResponse};
use russh::keys::{HashAlg, PublicKeyOrCertificate};
use russh::{ChannelMsg, Disconnect};

type BoxError = Box<dyn std::error::Error + Send + Sync>;

// ---------------------------------------------------------------------------
// Java callbacks
// ---------------------------------------------------------------------------

struct JavaCallbacks {
    vm: JavaVM,
    obj: GlobalRef,
}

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

fn string_array<'a>(env: &mut JNIEnv<'a>, items: &[String]) -> Option<JObjectArray<'a>> {
    let class = env.find_class("java/lang/String").ok()?;
    let arr = env.new_object_array(items.len() as jint, class, JObject::null()).ok()?;
    for (i, item) in items.iter().enumerate() {
        let s = env.new_string(item).ok()?;
        env.set_object_array_element(&arr, i as jint, s).ok()?;
    }
    Some(arr)
}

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
    callbacks: Arc<JavaCallbacks>,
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
    callbacks: Arc<JavaCallbacks>,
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
    callbacks: Arc<JavaCallbacks>,
) -> Result<(client::Handle<Handler>, russh::Channel<client::Msg>), BoxError> {
    let mut config = client::Config {
        inactivity_timeout: None,
        ..Default::default()
    };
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

fn jstring(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s)
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default()
}

fn throw(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new("java/lang/RuntimeException", message);
}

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
    let callbacks = Arc::new(JavaCallbacks { vm, obj: global });

    let runtime = match tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => {
            throw(&mut env, &format!("tokio runtime failed: {e}"));
            return -1;
        }
    };

    let result = runtime.block_on(connect_async(&params, callbacks.clone()));
    let (handle, channel) = match result {
        Ok(v) => v,
        Err(e) => {
            throw(&mut env, &format!("russh connect failed: {e}"));
            return -1;
        }
    };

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
    id
}

fn get_session(handle: jlong) -> Option<Arc<Session>> {
    sessions().lock().unwrap().get(&handle).cloned()
}

#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_write(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    data: JByteArray,
) {
    let Some(session) = get_session(handle) else { return };
    let Ok(bytes) = env.convert_byte_array(&data) else { return };
    let writer = session.writer.clone();
    session.runtime.spawn(async move {
        let _ = writer.data_bytes(bytes).await;
    });
}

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

#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_close(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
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

// Keep JClass referenced for future static entry points.
#[allow(dead_code)]
fn _unused(_: JClass) {}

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
//! with PTY/shell/exec/subsystem/env/signal requests, plus 批二
//! connect options: crypto policy preset (cbssh preset names mapped to
//! russh `Preferred` lists; FIPS is algorithm-list conformance only,
//! not a validated FIPS module), per-category algorithm order, rekey
//! limits (`client::Config.limits`), and IP version selection
//! (resolve, filter by address family, `connect_stream`), plus 批三
//! forwarding + jump host: local forwarding (local TCP listener relayed
//! to direct-tcpip channels), remote forwarding (tcpip-forward request,
//! server-opened forwarded-tcpip channels relayed to a local dest),
//! dynamic SOCKS5 forwarding (hand-written SOCKS5 server, TCP CONNECT
//! only; UDP ASSOCIATE / BIND are refused with REP=7), and multi-hop
//! jump hosts (each hop is a full SSH session over the previous hop's
//! direct-tcpip channel via `connect_stream`, errors attributed to the
//! failing hop). Relay paths use `copy_bidirectional` over the channel
//! stream, so SSH window + TCP provide backpressure (no unbounded
//! relay queue); host writes (main shell + extra channels) go through
//! one bounded ordered writer queue per channel. Channel requests
//! wait for the server's success/failure reply (russh only enqueues the
//! request; the reply arrives as ChannelMsg::Success/Failure on the
//! read half, correlated FIFO here) and report rejection as an error,
//! never fake success. Plus 批四 auth completion: OpenSSH certificate
//! authentication (external signer, same callback as publickey),
//! host-key certificates (opt-in advertisement via
//! `Preferred::host_key_certificates`; the verify callback receives
//! the certificate blob and CA trust is the app's decision, russh
//! does not validate CA/principals for us), hostkeys-00 learning
//! (announced keys are only reported after a successful
//! hostkeys-prove round trip, as added/removed diffs), external
//! ssh-agent authentication (AgentClient over UDS on unix / Pageant
//! or named pipe on Windows; the Kotlin layer only enables it on
//! Desktop, Android/iOS report it unsupported), and agent forwarding
//! (auth-agent-req on the main channel; server-opened agent channels
//! are relayed to the Kotlin SshAgentProvider with a hand-written
//! agent protocol: identities + sign, everything else failure),
//! plus 批五 SFTP: russh-sftp RawSftpSession behind a 3-entry ffi
//! surface (open/request/close) with a binary op codec shared with
//! Kotlin RusshSftpCodec; server status replies keep their status
//! code in the error prefix for Kotlin SftpResult classification,
//! plus 批六 long tail: X11 forwarding (x11-req on the main channel
//! with a generated fake MIT-MAGIC-COOKIE-1; server-opened x11
//! channels relay to the local X server -- unix socket first, then
//! TCP 6000+display -- swapping the fake cookie for the real one in
//! the X11 setup packet when the app supplies it; Desktop only at
//! the Kotlin layer), Unix socket forwarding (local listener ->
//! direct-streamlocal, streamlocal-forward -> forwarded-streamlocal
//! -> local socket; unix only, Windows reports an error), and proxy
//! egress (SOCKS5 / HTTP CONNECT handshake before connect_stream,
//! first hop only, target resolved by the proxy). GSSAPI is NOT
//! wired: russh has only the gssapi-with-mic protocol layer plus a
//! GssapiAuthenticator trait, no bundled platform GSS mechanism
//! (libgssapi_krb5 / SSPI / JGSS), so the Kotlin layer reports
//! AUTH_GSSAPI unsupported with that reason instead of pretending.
//! FIDO2/PIV keys are likewise reported, never faked; ed448 host
//! keys are not in russh at all (unknown-algorithm error).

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
    fn on_connection_info(
        &self,
        kex: &str,
        host_key: &str,
        cipher: &str,
        mac: &str,
        compression: &str,
    );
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
    /// hostkeys-00 learning (批四): keys the server announced and
    /// proved ownership of, diffed against the previous announcement.
    /// Each entry: "algorithm\tbase64blob\tfingerprintSha256\tisCert".
    fn on_host_keys_updated(&self, added: &[String], removed: &[String]);
}

/// Agent-forwarding provider callbacks (批四): the Kotlin
/// SshAgentProvider behind the relay. Identities use the same entry
/// encoding as public_keys_needed plus a comment field:
/// "id\talgorithm\tbase64blob\tkind\tcomment".
trait AgentProviderCallbacks: Send + Sync {
    fn agent_identities(&self) -> Vec<String>;
    /// Return the SSH signature blob, or None to refuse signing.
    fn agent_sign(&self, key_id: &str, data: &[u8]) -> Option<Vec<u8>>;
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
            env.call_method(
                obj,
                "onBanner",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&msg)],
            )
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

    fn on_connection_info(
        &self,
        kex: &str,
        host_key: &str,
        cipher: &str,
        mac: &str,
        compression: &str,
    ) {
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
            env.get_string(&s)
                .ok()
                .map(|s| s.to_string_lossy().into_owned())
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

    fn on_host_keys_updated(&self, added: &[String], removed: &[String]) {
        self.with_env(|env, obj| {
            let added_arr = string_array(env, added)?;
            let removed_arr = string_array(env, removed)?;
            env.call_method(
                obj,
                "onHostKeysUpdated",
                "([Ljava/lang/String;[Ljava/lang/String;)V",
                &[
                    JValue::Object(&added_arr),
                    JValue::Object(&removed_arr),
                ],
            )
            .ok()?;
            Some(())
        });
    }
}

/// The provider object passed to requestAgentForwarding implements
/// RusshAgentCallbacks (agentIdentities/agentSign); the same
/// JavaCallbacks wrapper carries it.
#[cfg(feature = "jni")]
impl AgentProviderCallbacks for JavaCallbacks {
    fn agent_identities(&self) -> Vec<String> {
        self.with_env(|env, obj| {
            let v = env
                .call_method(obj, "agentIdentities", "()[Ljava/lang/String;", &[])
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

    fn agent_sign(&self, key_id: &str, data: &[u8]) -> Option<Vec<u8>> {
        self.with_env(|env, obj| {
            let id = env.new_string(key_id).ok()?;
            let arr = env.byte_array_from_slice(data).ok()?;
            let v = env
                .call_method(
                    obj,
                    "agentSign",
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
}

#[cfg(feature = "jni")]
fn string_array<'a>(env: &mut JNIEnv<'a>, items: &[String]) -> Option<JObjectArray<'a>> {
    let class = env.find_class("java/lang/String").ok()?;
    let arr = env
        .new_object_array(items.len() as jint, class, JObject::null())
        .ok()?;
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

/// One remote-forward route: server-opened forwarded-tcpip channels for
/// `bound_port` relay to `dest_host:dest_port` (connected locally).
/// Routes live in the final hop's Handler (shared with the Session so
/// forward_remote/close can insert/remove); intermediate jump handlers
/// get their own empty table, so a jump server cannot inject forwarded
/// channels into the final session's routes.
#[derive(Clone)]
struct RemoteRoute {
    bind_address: String,
    bound_port: u32,
    dest_host: String,
    dest_port: u16,
}

type RemoteRoutes = Arc<Mutex<Vec<RemoteRoute>>>;

fn find_remote_route(
    routes: &RemoteRoutes,
    connected_address: &str,
    connected_port: u32,
) -> Option<RemoteRoute> {
    routes
        .lock()
        .unwrap()
        .iter()
        .find(|route| {
            route.bound_port == connected_port
                && (route.bind_address.is_empty()
                    || route.bind_address == "0.0.0.0"
                    || route.bind_address == "::"
                    || route.bind_address == connected_address)
        })
        .cloned()
}

/// Combined read+write stream for X11 relay (unix socket or TCP).
trait AsyncReadWriteUnpin:
    tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send
{
}
impl<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send> AsyncReadWriteUnpin for T {}

/// Agent-forwarding provider slot shared between the final hop's
/// Handler (server-opened agent channels) and the Session
/// (request_agent_forwarding installs the provider). Intermediate
/// jump handlers get their own empty slot, so a jump server cannot
/// reach the provider.
type AgentProviderSlot = Arc<Mutex<Option<Arc<dyn AgentProviderCallbacks>>>>;

/// X11 forwarding target (批六): installed by request_x11 on the
/// final hop only; server-opened x11 channels relay here. The fake
/// cookie is what x11-req told the server; the real cookie (app
/// supplied, hex) replaces it in the X11 setup packet.
#[derive(Clone)]
struct X11Target {
    /// None = local display (unix socket, then TCP loopback).
    display_host: Option<String>,
    display_number: u32,
    fake_cookie: String,
    real_cookie: Option<String>,
    single_connection: bool,
}

type X11Slot = Arc<Mutex<Option<X11Target>>>;

/// One remote streamlocal route (批六): server-opened
/// forwarded-streamlocal channels for `remote_path` relay to the
/// local Unix socket at `local_path`.
#[derive(Clone)]
struct StreamLocalRoute {
    remote_path: String,
    local_path: String,
}

type StreamLocalRoutes = Arc<Mutex<Vec<StreamLocalRoute>>>;

/// OpenSSH-style SHA256 fingerprint ("SHA256:<base64-nopad>") over a
/// key/certificate blob. Plain keys could use PublicKey::fingerprint,
/// but a certificate's fingerprint here is over the certificate blob
/// itself (cbssh KeyFingerprint over the encoded blob, same shape).
fn blob_fingerprint_sha256(blob: &[u8]) -> String {
    use sha2::Digest;
    let digest = sha2::Sha256::digest(blob);
    format!("SHA256:{}", base64_nopad(&digest))
}

fn base64_nopad(data: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b = [
            chunk[0] as u32,
            *chunk.get(1).unwrap_or(&0) as u32,
            *chunk.get(2).unwrap_or(&0) as u32,
        ];
        let n = (b[0] << 16) | (b[1] << 8) | b[2];
        out.push(TABLE[(n >> 18) as usize & 63] as char);
        out.push(TABLE[(n >> 12) as usize & 63] as char);
        if chunk.len() > 1 {
            out.push(TABLE[(n >> 6) as usize & 63] as char);
        }
        if chunk.len() > 2 {
            out.push(TABLE[n as usize & 63] as char);
        }
    }
    out
}

/// Encode one host key for on_host_keys_updated:
/// "algorithm\tbase64blob\tfingerprintSha256\tisCert".
fn host_key_entry(key: &russh::keys::PublicKey) -> String {
    let blob = key.to_bytes().unwrap_or_default();
    format!(
        "{}\t{}\t{}\t0",
        key.algorithm(),
        base64_nopad(&blob),
        blob_fingerprint_sha256(&blob)
    )
}

/// Diff a proven hostkeys announcement against the previous one.
/// Returns (added, removed) encoded entries; comparison is by key
/// blob, so comment changes do not count as updates.
fn host_keys_diff(
    previous: &[russh::keys::PublicKey],
    announced: &[russh::keys::PublicKey],
) -> (Vec<String>, Vec<String>) {
    let blob_of = |key: &russh::keys::PublicKey| key.to_bytes().unwrap_or_default();
    let previous_blobs: Vec<Vec<u8>> = previous.iter().map(blob_of).collect();
    let announced_blobs: Vec<Vec<u8>> = announced.iter().map(blob_of).collect();
    let added = announced
        .iter()
        .zip(&announced_blobs)
        .filter(|(_, blob)| !previous_blobs.contains(blob))
        .map(|(key, _)| host_key_entry(key))
        .collect();
    let removed = previous
        .iter()
        .zip(&previous_blobs)
        .filter(|(_, blob)| !announced_blobs.contains(blob))
        .map(|(key, _)| host_key_entry(key))
        .collect();
    (added, removed)
}

struct Handler {
    callbacks: Arc<dyn Callbacks>,
    hostname: String,
    port: u16,
    remote_routes: RemoteRoutes,
    agent_provider: AgentProviderSlot,
    /// X11 target slot (批六); only the final hop's handler ever
    /// gets one installed, jump servers cannot reach the X server.
    x11: X11Slot,
    /// Remote streamlocal routes (批六), final hop only.
    streamlocal_routes: StreamLocalRoutes,
    /// Previously announced+proven host keys (hostkeys-00 learning);
    /// only the final hop's handler ever sees announcements in
    /// practice, but each hop tracks its own.
    announced_host_keys: Arc<Mutex<Vec<russh::keys::PublicKey>>>,
    /// Whether the negotiated host key was a certificate, remembered
    /// from check_server_key so kex_done can report the certificate
    /// algorithm name (russh Names.key is always the plain algorithm).
    host_key_is_certificate: bool,
}

impl client::Handler for Handler {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        server_public_key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        // Certificate (批四 HOSTKEY_CERTIFICATE): the callback gets
        // the certificate algorithm name and the full certificate
        // blob (OpenSSH line), is_certificate=true. russh does not
        // validate the CA signature, validity or principals for the
        // app; trust judgment is the callback's (cbssh same shape).
        let (algorithm, openssh, fingerprint, is_cert) =
            if let Some(cert) = server_public_key.certificate() {
                let blob = cert.to_bytes().unwrap_or_default();
                (
                    cert.algorithm().to_certificate_type(),
                    cert.to_openssh().unwrap_or_default(),
                    blob_fingerprint_sha256(&blob),
                    true,
                )
            } else {
                let key = server_public_key.public_key();
                (
                    key.algorithm().to_string(),
                    key.to_openssh().unwrap_or_default(),
                    format!("{}", key.fingerprint(HashAlg::Sha256)),
                    false,
                )
            };
        self.host_key_is_certificate = is_cert;
        Ok(self.callbacks.verify_host_key(
            &self.hostname,
            self.port,
            &algorithm,
            &openssh,
            &fingerprint,
            is_cert,
        ))
    }

    async fn auth_banner(
        &mut self,
        banner: &str,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        self.callbacks.on_banner(banner);
        Ok(())
    }

    async fn kex_done(
        &mut self,
        _shared_secret: Option<&[u8]>,
        names: &russh::Names,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        // 回報乾淨的演算法名（SSH name-list 形狀），讓 Kotlin 側能斷言
        // preset / algorithm order 的協商結果。
        let compression = match names.client_compression {
            russh::compression::Compression::None => "none",
            russh::compression::Compression::Zlib => "zlib",
            russh::compression::Compression::ZlibOpenSSH => "zlib@openssh.com",
        };
        // Negotiated as a certificate: report the certificate
        // algorithm name so the Kotlin side can assert it (Names.key
        // alone is always the plain algorithm).
        let host_key = if self.host_key_is_certificate {
            names.key.to_certificate_type()
        } else {
            names.key.to_string()
        };
        self.callbacks.on_connection_info(
            names.kex.as_ref(),
            &host_key,
            names.client_cipher.as_ref(),
            names.client_mac.as_ref(),
            compression,
        );
        Ok(())
    }

    /// hostkeys-00@openssh.com learning (批四): the server announced
    /// its host keys. They are not trusted yet: ask the server to
    /// prove ownership (hostkeys-prove) and only then report the
    /// added/removed diff to the app. Proof failure reports nothing.
    async fn openssh_ext_host_keys_announced(
        &mut self,
        keys: Vec<russh::keys::PublicKey>,
        session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        let (reply_tx, reply_rx) = tokio::sync::oneshot::channel();
        session.request_hostkeys_prove(reply_tx, keys.clone())?;
        let callbacks = self.callbacks.clone();
        let announced = self.announced_host_keys.clone();
        // Do not await the proof inside this callback (russh docs);
        // the reply arrives on the session loop we are part of.
        tokio::spawn(async move {
            match reply_rx.await {
                Ok(Ok(())) => {
                    let (added, removed) = {
                        let mut previous = announced.lock().unwrap();
                        let diff = host_keys_diff(&previous, &keys);
                        *previous = keys;
                        diff
                    };
                    if !added.is_empty() || !removed.is_empty() {
                        callbacks.on_host_keys_updated(&added, &removed);
                    }
                }
                Ok(Err(e)) => {
                    eprintln!("russh-ffi: hostkeys-prove failed, keys not learned: {e}");
                }
                Err(_) => {
                    eprintln!("russh-ffi: hostkeys-prove reply channel closed");
                }
            }
        });
        Ok(())
    }

    /// Agent forwarding (批四): the server opened an
    /// auth-agent@openssh.com channel. Only accepted when a provider
    /// was installed via request_agent_forwarding; relayed to the
    /// Kotlin SshAgentProvider (identities/sign only).
    async fn server_channel_open_agent_forward(
        &mut self,
        channel: russh::Channel<client::Msg>,
        reply: client::ChannelOpenHandle,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        let provider = self.agent_provider.lock().unwrap().clone();
        let Some(provider) = provider else {
            eprintln!("russh-ffi: rejecting agent channel (no provider installed)");
            reply
                .reject(russh::ChannelOpenFailure::AdministrativelyProhibited)
                .await;
            return Ok(());
        };
        reply.accept().await;
        tokio::spawn(relay_agent_channel(channel.into_stream(), provider));
        Ok(())
    }

    /// Remote forwarding: the server opened a forwarded-tcpip channel
    /// for a port we asked it to listen on. Only ports with a live
    /// route (forward_remote) are accepted; anything else is rejected
    /// (russh 0.67 default also rejects server-opened channels).
    async fn server_channel_open_forwarded_tcpip(
        &mut self,
        channel: russh::Channel<client::Msg>,
        connected_address: &str,
        connected_port: u32,
        _originator_address: &str,
        _originator_port: u32,
        reply: client::ChannelOpenHandle,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        let Some(route) = find_remote_route(&self.remote_routes, connected_address, connected_port)
        else {
            eprintln!(
                "russh-ffi: rejecting forwarded-tcpip for {connected_address}:{connected_port} (no route)"
            );
            reply.reject(russh::ChannelOpenFailure::ConnectFailed).await;
            return Ok(());
        };
        match tokio::net::TcpStream::connect((route.dest_host.as_str(), route.dest_port)).await {
            Ok(mut stream) => {
                reply.accept().await;
                tokio::spawn(async move {
                    let mut channel_stream = channel.into_stream();
                    let _ = tokio::io::copy_bidirectional(&mut stream, &mut channel_stream).await;
                });
            }
            Err(e) => {
                eprintln!(
                    "russh-ffi: remote forward dest {}:{} connect failed: {e}",
                    route.dest_host, route.dest_port
                );
                reply.reject(russh::ChannelOpenFailure::ConnectFailed).await;
            }
        }
        Ok(())
    }

    /// X11 forwarding (批六): the server opened an x11 channel.
    /// Only accepted when request_x11 installed a target; relayed
    /// to the local X server with fake->real cookie swap when the
    /// app supplied the real cookie.
    async fn server_channel_open_x11(
        &mut self,
        channel: russh::Channel<client::Msg>,
        _originator_address: &str,
        _originator_port: u32,
        reply: client::ChannelOpenHandle,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        let target = {
            let mut slot = self.x11.lock().unwrap();
            match slot.clone() {
                Some(target) => {
                    if target.single_connection {
                        *slot = None;
                    }
                    Some(target)
                }
                None => None,
            }
        };
        let Some(target) = target else {
            eprintln!("russh-ffi: rejecting x11 channel (no X11 forwarding requested)");
            reply
                .reject(russh::ChannelOpenFailure::AdministrativelyProhibited)
                .await;
            return Ok(());
        };
        match connect_x_server(&target).await {
            Ok(stream) => {
                reply.accept().await;
                tokio::spawn(relay_x11(channel.into_stream(), stream, target));
            }
            Err(e) => {
                eprintln!("russh-ffi: x11 local X server connect failed: {e}");
                reply.reject(russh::ChannelOpenFailure::ConnectFailed).await;
            }
        }
        Ok(())
    }

    /// Remote Unix socket forwarding (批六): the server opened a
    /// forwarded-streamlocal channel. Only paths with a live route
    /// (forward_unix_remote) are accepted; relayed to the local
    /// Unix socket.
    async fn server_channel_open_forwarded_streamlocal(
        &mut self,
        channel: russh::Channel<client::Msg>,
        socket_path: &str,
        reply: client::ChannelOpenHandle,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        let route = self
            .streamlocal_routes
            .lock()
            .unwrap()
            .iter()
            .find(|route| route.remote_path == socket_path)
            .cloned();
        let Some(route) = route else {
            eprintln!(
                "russh-ffi: rejecting forwarded-streamlocal for {socket_path} (no route)"
            );
            reply.reject(russh::ChannelOpenFailure::ConnectFailed).await;
            return Ok(());
        };
        #[cfg(unix)]
        {
            match tokio::net::UnixStream::connect(&route.local_path).await {
                Ok(mut stream) => {
                    reply.accept().await;
                    tokio::spawn(async move {
                        let mut channel_stream = channel.into_stream();
                        let _ =
                            tokio::io::copy_bidirectional(&mut stream, &mut channel_stream).await;
                    });
                }
                Err(e) => {
                    eprintln!(
                        "russh-ffi: streamlocal dest {} connect failed: {e}",
                        route.local_path
                    );
                    reply.reject(russh::ChannelOpenFailure::ConnectFailed).await;
                }
            }
        }
        #[cfg(not(unix))]
        {
            let _ = route;
            eprintln!("russh-ffi: unix socket forwarding is not supported on this platform");
            reply.reject(russh::ChannelOpenFailure::ConnectFailed).await;
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// Agent forwarding relay (批四): hand-written SSH agent protocol
// (draft-miller-ssh-agent) between the server-opened agent channel
// and the Kotlin SshAgentProvider. Only REQUEST_IDENTITIES and
// SIGN_REQUEST are served; add/remove/lock/extension (including
// session-bind) get SSH_AGENT_FAILURE, matching the cbssh provider
// shape where those operations are undefined. Frames are
// uint32 length + payload, capped like russh's own agent client.
// ---------------------------------------------------------------------------

mod agent_msg {
    pub const FAILURE: u8 = 5;
    pub const IDENTITIES_ANSWER: u8 = 12;
    pub const SIGN_RESPONSE: u8 = 14;
    pub const REQUEST_IDENTITIES: u8 = 11;
    pub const SIGN_REQUEST: u8 = 13;
}

const MAX_AGENT_FRAME_LEN: usize = 256 * 1024;

fn ssh_string(out: &mut Vec<u8>, bytes: &[u8]) {
    out.extend_from_slice(&(bytes.len() as u32).to_be_bytes());
    out.extend_from_slice(bytes);
}

/// Read one SSH string from `buf` at `pos`; None on truncation.
fn read_ssh_string<'a>(buf: &'a [u8], pos: &mut usize) -> Option<&'a [u8]> {
    let len_bytes = buf.get(*pos..*pos + 4)?;
    let len = u32::from_be_bytes(len_bytes.try_into().ok()?) as usize;
    *pos += 4;
    let bytes = buf.get(*pos..*pos + len)?;
    *pos += len;
    Some(bytes)
}

fn base64_decode(input: &str) -> Option<Vec<u8>> {
    fn value(byte: u8) -> Option<u32> {
        match byte {
            b'A'..=b'Z' => Some((byte - b'A') as u32),
            b'a'..=b'z' => Some((byte - b'a' + 26) as u32),
            b'0'..=b'9' => Some((byte - b'0' + 52) as u32),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let bytes: Vec<u8> = input.bytes().filter(|b| *b != b'=').collect();
    let mut out = Vec::with_capacity(bytes.len() * 3 / 4);
    for chunk in bytes.chunks(4) {
        if chunk.len() == 1 {
            return None;
        }
        let mut n: u32 = 0;
        for (i, byte) in chunk.iter().enumerate() {
            n |= value(*byte)? << (18 - 6 * i);
        }
        out.push((n >> 16) as u8);
        if chunk.len() > 2 {
            out.push((n >> 8) as u8);
        }
        if chunk.len() > 3 {
            out.push(n as u8);
        }
    }
    Some(out)
}

/// One provider identity entry:
/// "id\talgorithm\tbase64blob\tkind\tcomment" (comment optional).
struct AgentIdentityEntry {
    id: String,
    blob: Vec<u8>,
    comment: String,
}

fn parse_agent_identities(entries: &[String]) -> Vec<AgentIdentityEntry> {
    let mut out = Vec::new();
    for entry in entries {
        let mut parts = entry.split('\t');
        let (Some(id), Some(_algo), Some(blob_b64)) = (parts.next(), parts.next(), parts.next())
        else {
            continue;
        };
        let _kind = parts.next();
        let comment = parts.next().unwrap_or(id);
        let Some(blob) = base64_decode(blob_b64) else {
            eprintln!("russh-ffi: agent identity {id} blob is not base64, skipped");
            continue;
        };
        out.push(AgentIdentityEntry {
            id: id.to_string(),
            blob,
            comment: comment.to_string(),
        });
    }
    out
}

/// Build one agent reply payload for a request payload. Pure
/// function over the provider so it is unit-testable without a
/// channel. `known` caches the last identities list for sign lookup
/// (the sign request only carries the key blob).
fn agent_reply(
    provider: &dyn AgentProviderCallbacks,
    known: &mut Vec<AgentIdentityEntry>,
    request: &[u8],
) -> Vec<u8> {
    let failure = vec![agent_msg::FAILURE];
    let Some((&msg_type, body)) = request.split_first() else {
        return failure;
    };
    match msg_type {
        agent_msg::REQUEST_IDENTITIES => {
            *known = parse_agent_identities(&provider.agent_identities());
            let mut out = vec![agent_msg::IDENTITIES_ANSWER];
            out.extend_from_slice(&(known.len() as u32).to_be_bytes());
            for identity in known.iter() {
                ssh_string(&mut out, &identity.blob);
                ssh_string(&mut out, identity.comment.as_bytes());
            }
            out
        }
        agent_msg::SIGN_REQUEST => {
            let mut pos = 0;
            let Some(key_blob) = read_ssh_string(body, &mut pos) else {
                return failure;
            };
            let Some(data) = read_ssh_string(body, &mut pos) else {
                return failure;
            };
            // Flags (RSA hash selection) follow; the provider signer
            // receives the data as-is, same as cbssh AgentBridge.
            if !known.iter().any(|identity| identity.blob == key_blob) {
                *known = parse_agent_identities(&provider.agent_identities());
            }
            let Some(identity) = known.iter().find(|identity| identity.blob == key_blob) else {
                eprintln!("russh-ffi: agent sign request for unknown key blob");
                return failure;
            };
            let Some(signature_blob) = provider.agent_sign(&identity.id, data) else {
                return failure;
            };
            let mut out = vec![agent_msg::SIGN_RESPONSE];
            ssh_string(&mut out, &signature_blob);
            out
        }
        _ => failure,
    }
}

async fn relay_agent_channel(
    mut stream: russh::ChannelStream<client::Msg>,
    provider: Arc<dyn AgentProviderCallbacks>,
) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let mut known: Vec<AgentIdentityEntry> = Vec::new();
    loop {
        let mut len_bytes = [0u8; 4];
        if stream.read_exact(&mut len_bytes).await.is_err() {
            return;
        }
        let len = u32::from_be_bytes(len_bytes) as usize;
        if len == 0 || len > MAX_AGENT_FRAME_LEN {
            eprintln!("russh-ffi: agent frame length {len} out of range, closing relay");
            return;
        }
        let mut request = vec![0u8; len];
        if stream.read_exact(&mut request).await.is_err() {
            return;
        }
        let reply = agent_reply(provider.as_ref(), &mut known, &request);
        let mut frame = Vec::with_capacity(4 + reply.len());
        frame.extend_from_slice(&(reply.len() as u32).to_be_bytes());
        frame.extend_from_slice(&reply);
        if stream.write_all(&frame).await.is_err() || stream.flush().await.is_err() {
            return;
        }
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
    /// Final hop handle (shell channel + forwarding live here).
    handle: Arc<client::Handle<Handler>>,
    /// Intermediate jump hop handles, in connect order; kept alive for
    /// the session lifetime and disconnected in reverse on close.
    jump_handles: Vec<Arc<client::Handle<Handler>>>,
    /// Main shell channel ordered bounded write queue (批三: unified
    /// with extra channels, replacing spawn-per-write).
    queue: WriterQueue,
    /// Remote-forward routes shared with the final hop's Handler.
    remote_routes: RemoteRoutes,
    /// Agent-forwarding provider slot shared with the final hop's
    /// Handler (批四).
    agent_provider: AgentProviderSlot,
    /// X11 target slot shared with the final hop's Handler (批六).
    x11: X11Slot,
    /// Remote streamlocal routes shared with the final hop's
    /// Handler (批六).
    streamlocal_routes: StreamLocalRoutes,
    /// Main shell channel write half, retained so agent forwarding
    /// can send auth-agent-req on it after connect (批四).
    main_writer: Arc<russh::ChannelWriteHalf<client::Msg>>,
    /// FIFO of outstanding want_reply requests on the main channel,
    /// pre-seeded with the PTY + shell replies from connect so the
    /// agent-forward reply correlates correctly.
    main_pending: Arc<tokio::sync::Mutex<VecDeque<oneshot::Sender<bool>>>>,
    main_request_lock: tokio::sync::Mutex<()>,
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
    /// 批二：cbssh preset 名稱（"" = 不用 preset，DEFAULT/FUTURE/FIPS/LEGACY）。
    crypto_preset: String,
    /// 批二：使用者指定演算法順序，逗號分隔；"" = 該類不指定
    /// （用 preset 或 russh 預設）。非空時整類取代 preset 該類清單。
    kex_order: String,
    host_key_order: String,
    cipher_order: String,
    mac_order: String,
    compression_order: String,
    /// 批二 rekey：-1 = russh 預設（3600s / 1GiB），0 = 停用該門檻
    /// （時間用極大值、資料量用 russh 上限 1GiB 近似，russh 無真停用）。
    rekey_after_ms: i64,
    rekey_after_bytes: i64,
    /// 批二 IP version：0 = AUTO，1 = IPv4 only，2 = IPv6 only。
    /// Jump 時只套第一跳（後續跳由前一跳 server 解析，cbssh 同形狀）。
    ip_version: i32,
    /// 批三 jump host 鏈（依序連，最後一跳才是 host/port/username）。
    jump_hosts: Vec<JumpHop>,
    /// 批四：廣告 host key certificate 演算法（opt-in，對齊 cbssh
    /// hostKeyCertificates；algorithm order 含 cert 名稱時也開啟）。
    host_key_certificates: bool,
    /// 批四：外部 ssh-agent 認證（Desktop only，Kotlin 層把關）。
    external_agent: bool,
    /// 批四：agent socket 路徑（unix UDS / Windows named pipe）；
    /// "" = 平台預設（SSH_AUTH_SOCK / Pageant）。
    external_agent_socket: String,
    /// 批六 proxy 連出：0 = 無，1 = SOCKS5，2 = HTTP CONNECT。
    /// 只套第一跳；目標 hostname 交 proxy 解析，ip_version 只篩
    /// proxy 本身的位址族。
    proxy_kind: i32,
    proxy_host: String,
    proxy_port: i32,
    /// "" = 不送認證（SOCKS5 no-auth / HTTP 無 Proxy-Authorization）。
    proxy_username: String,
    proxy_password: String,
}

/// Jump host 一跳（對齊 Kotlin JumpHost / cbssh Hop 形狀）。
#[derive(Clone)]
struct JumpHop {
    host: String,
    port: u16,
    username: String,
}

/// Jump chain 上限（對齊 cbssh MAX_JUMP_HOSTS）。
const MAX_JUMP_HOSTS: usize = 32;

/// 解析跨 FFI 的 jump 編碼：每跳 "host\tport\tusername"，跳與跳以
/// '\n' 分隔，"" = 無 jump。host/username 含 tab/newline 在 Kotlin
/// 層先擋，這裡解析失敗明確報錯不默默略過。
fn parse_jump_hosts(encoded: &str) -> Result<Vec<JumpHop>, String> {
    if encoded.is_empty() {
        return Ok(Vec::new());
    }
    let mut hops = Vec::new();
    for line in encoded.split('\n') {
        let mut parts = line.split('\t');
        let (Some(host), Some(port), Some(username), None) =
            (parts.next(), parts.next(), parts.next(), parts.next())
        else {
            return Err(format!("russh jump host entry malformed: {line:?}"));
        };
        if host.is_empty() {
            return Err("russh jump host hostname is empty".into());
        }
        let port: u16 = port
            .parse()
            .map_err(|_| format!("russh jump host port invalid: {port:?}"))?;
        if port == 0 {
            return Err("russh jump host port must be 1..=65535".into());
        }
        hops.push(JumpHop {
            host: host.to_string(),
            port,
            username: username.to_string(),
        });
    }
    if hops.len() > MAX_JUMP_HOSTS {
        return Err(format!(
            "russh jump chain too long: {} > {MAX_JUMP_HOSTS}",
            hops.len()
        ));
    }
    Ok(hops)
}

// ---------------------------------------------------------------------------
// 批二：crypto preset 對照表 + algorithm order + rekey
//
// preset 名稱對齊 cbssh（DEFAULT/FUTURE/FIPS/LEGACY），清單是 russh
// Preferred 形狀的對照映射，只列本 crate 編入的演算法（Cargo.toml
// features：mlkem/mlkem-nistp/dh/ecdh/aes-ctr/aes-gcm/hash-sha1；
// 無 sntrup、3des、aes-cbc、ed448，LEGACY 也變不出來，文件註明）。
// FIPS 只是演算法清單符合 FIPS 核准名單（ML-KEM 為 FIPS 203、
// Ed25519 為 FIPS 186-5），不是 FIPS 認證模組，不宣稱認證。
// ---------------------------------------------------------------------------

struct PresetLists {
    kex: &'static [&'static str],
    host_key: &'static [&'static str],
    cipher: &'static [&'static str],
    mac: &'static [&'static str],
}

const PRESET_DEFAULT: PresetLists = PresetLists {
    kex: &[
        "mlkem768x25519-sha256",
        "mlkem768nistp256-sha256",
        "mlkem1024nistp384-sha384",
        "curve25519-sha256",
        "curve25519-sha256@libssh.org",
        "ecdh-sha2-nistp256",
        "ecdh-sha2-nistp384",
        "ecdh-sha2-nistp521",
        "diffie-hellman-group-exchange-sha256",
        "diffie-hellman-group14-sha256",
        "diffie-hellman-group16-sha512",
        "diffie-hellman-group18-sha512",
    ],
    host_key: &[
        "ssh-mldsa44-ed25519",
        "ssh-mldsa87-p384",
        "ssh-ed25519",
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "rsa-sha2-512",
        "rsa-sha2-256",
    ],
    cipher: &[
        "chacha20-poly1305@openssh.com",
        "aes256-gcm@openssh.com",
        "aes128-gcm@openssh.com",
        "aes256-ctr",
        "aes192-ctr",
        "aes128-ctr",
    ],
    mac: &[
        "hmac-sha2-512-etm@openssh.com",
        "hmac-sha2-256-etm@openssh.com",
        "hmac-sha2-512",
        "hmac-sha2-256",
    ],
};

/// FUTURE：只收後量子混合 kex + 256-bit cipher（對齊 cbssh 語意：
/// 要求 PQ hybrid、較強金鑰；古典 host key 仍可接受）。
const PRESET_FUTURE: PresetLists = PresetLists {
    kex: &[
        "mlkem768x25519-sha256",
        "mlkem768nistp256-sha256",
        "mlkem1024nistp384-sha384",
    ],
    host_key: &[
        "ssh-mldsa44-ed25519",
        "ssh-mldsa87-p384",
        "ssh-ed25519",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "rsa-sha2-512",
    ],
    cipher: &[
        "chacha20-poly1305@openssh.com",
        "aes256-gcm@openssh.com",
        "aes256-ctr",
    ],
    mac: &[
        "hmac-sha2-512-etm@openssh.com",
        "hmac-sha2-256-etm@openssh.com",
    ],
};

/// FIPS：只列 FIPS 核准演算法名（清單符合，非認證模組）；
/// curve25519/chacha20 不在名單內。
const PRESET_FIPS: PresetLists = PresetLists {
    kex: &[
        "mlkem768nistp256-sha256",
        "mlkem1024nistp384-sha384",
        "ecdh-sha2-nistp256",
        "ecdh-sha2-nistp384",
        "ecdh-sha2-nistp521",
        "diffie-hellman-group14-sha256",
        "diffie-hellman-group16-sha512",
        "diffie-hellman-group18-sha512",
        "diffie-hellman-group-exchange-sha256",
    ],
    host_key: &[
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "rsa-sha2-512",
        "rsa-sha2-256",
        "ssh-ed25519",
    ],
    cipher: &[
        "aes256-gcm@openssh.com",
        "aes128-gcm@openssh.com",
        "aes256-ctr",
        "aes192-ctr",
        "aes128-ctr",
    ],
    mac: &[
        "hmac-sha2-512-etm@openssh.com",
        "hmac-sha2-256-etm@openssh.com",
        "hmac-sha2-512",
        "hmac-sha2-256",
    ],
};

/// LEGACY：DEFAULT 之外加回 SHA-1 kex/host key/MAC（本 crate 編入
/// 範圍內；3des/aes-cbc 未編入，不在清單）。Kotlin 側發 policy warning。
const PRESET_LEGACY: PresetLists = PresetLists {
    kex: &[
        "mlkem768x25519-sha256",
        "mlkem768nistp256-sha256",
        "mlkem1024nistp384-sha384",
        "curve25519-sha256",
        "curve25519-sha256@libssh.org",
        "ecdh-sha2-nistp256",
        "ecdh-sha2-nistp384",
        "ecdh-sha2-nistp521",
        "diffie-hellman-group-exchange-sha256",
        "diffie-hellman-group14-sha256",
        "diffie-hellman-group16-sha512",
        "diffie-hellman-group18-sha512",
        "diffie-hellman-group14-sha1",
        "diffie-hellman-group-exchange-sha1",
        "diffie-hellman-group1-sha1",
    ],
    host_key: &[
        "ssh-mldsa44-ed25519",
        "ssh-mldsa87-p384",
        "ssh-ed25519",
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "rsa-sha2-512",
        "rsa-sha2-256",
        "ssh-rsa",
    ],
    cipher: PRESET_DEFAULT.cipher,
    mac: &[
        "hmac-sha2-512-etm@openssh.com",
        "hmac-sha2-256-etm@openssh.com",
        "hmac-sha2-512",
        "hmac-sha2-256",
        "hmac-sha1-etm@openssh.com",
        "hmac-sha1",
    ],
};

fn preset_lists(name: &str) -> Result<Option<&'static PresetLists>, BoxError> {
    match name {
        "" => Ok(None),
        "DEFAULT" => Ok(Some(&PRESET_DEFAULT)),
        "FUTURE" => Ok(Some(&PRESET_FUTURE)),
        "FIPS" => Ok(Some(&PRESET_FIPS)),
        "LEGACY" => Ok(Some(&PRESET_LEGACY)),
        other => Err(format!(
            "russh crypto preset: unknown preset '{other}' (expected DEFAULT/FUTURE/FIPS/LEGACY)"
        )
        .into()),
    }
}

/// 逗號分隔清單解析：trim、去空、去重保序。
fn parse_name_list(csv: &str) -> Vec<&str> {
    let mut out: Vec<&str> = Vec::new();
    for name in csv.split(',').map(|s| s.trim()).filter(|s| !s.is_empty()) {
        if !out.contains(&name) {
            out.push(name);
        }
    }
    out
}

fn unknown_algo(category: &str, name: &str) -> BoxError {
    format!(
        "russh algorithm order: unknown {category} algorithm '{name}' \
         (not supported or not compiled into russh-ffi)"
    )
    .into()
}

fn parse_kex(names: &[&str]) -> Result<Vec<russh::kex::Name>, BoxError> {
    let mut out = Vec::new();
    for name in names {
        if *name == "none" {
            return Err("russh algorithm order: kex 'none' is not allowed".into());
        }
        out.push(russh::kex::Name::try_from(*name).map_err(|_| unknown_algo("kex", name))?);
    }
    // ext-info / strict-kex 擴充名不是真 kex，但拿掉會失去
    // server-sig-algs 與 strict kex 保護；使用者清單後自動補上。
    for ext in [
        russh::kex::EXTENSION_SUPPORT_AS_CLIENT,
        russh::kex::EXTENSION_OPENSSH_STRICT_KEX_AS_CLIENT,
    ] {
        if !out.contains(&ext) {
            out.push(ext);
        }
    }
    Ok(out)
}

/// host key 白名單：Algorithm::from_str 對未知名稱回 Other，
/// 不先擋會變成協商默默失敗；cert 名稱分流見 parse_host_key。
const KNOWN_HOST_KEY_ALGOS: &[&str] = &[
    "ssh-ed25519",
    "ecdsa-sha2-nistp256",
    "ecdsa-sha2-nistp384",
    "ecdsa-sha2-nistp521",
    "rsa-sha2-256",
    "rsa-sha2-512",
    "ssh-rsa",
    "ssh-mldsa44-ed25519",
    "ssh-mldsa87-p384",
    "sk-ssh-ed25519@openssh.com",
    "sk-ecdsa-sha2-nistp256@openssh.com",
];

/// 批四：host key 名稱分流 plain / certificate 兩清單。russh
/// Preferred 把 cert 廣告放在獨立的 host_key_certificates 清單
/// （存 plain Algorithm，廣告時衍生 *-cert-v01@openssh.com 名稱，
/// 且排在 plain 之前）。cert 名稱的 base 必須在白名單內。
fn parse_host_key(
    names: &[&str],
) -> Result<(Vec<russh::keys::Algorithm>, Vec<russh::keys::Algorithm>), BoxError> {
    use std::str::FromStr;
    let mut plain = Vec::new();
    let mut cert = Vec::new();
    for name in names {
        if let Some(base) = name.strip_suffix("-cert-v01@openssh.com") {
            if !KNOWN_HOST_KEY_ALGOS.contains(&base) {
                return Err(unknown_algo("host key", name));
            }
            let algo = russh::keys::Algorithm::from_str(base)
                .map_err(|_| unknown_algo("host key", name))?;
            if !cert.contains(&algo) {
                cert.push(algo);
            }
            continue;
        }
        if !KNOWN_HOST_KEY_ALGOS.contains(name) {
            return Err(unknown_algo("host key", name));
        }
        let algo =
            russh::keys::Algorithm::from_str(name).map_err(|_| unknown_algo("host key", name))?;
        if !plain.contains(&algo) {
            plain.push(algo);
        }
    }
    Ok((plain, cert))
}

fn parse_cipher(names: &[&str]) -> Result<Vec<russh::cipher::Name>, BoxError> {
    let mut out = Vec::new();
    for name in names {
        if *name == "none" || *name == "clear" {
            return Err(format!(
                "russh algorithm order: cipher '{name}' (no encryption) is not allowed"
            )
            .into());
        }
        out.push(russh::cipher::Name::try_from(*name).map_err(|_| unknown_algo("cipher", name))?);
    }
    Ok(out)
}

fn parse_mac(names: &[&str]) -> Result<Vec<russh::mac::Name>, BoxError> {
    let mut out = Vec::new();
    for name in names {
        if *name == "none" {
            return Err("russh algorithm order: mac 'none' is not allowed".into());
        }
        out.push(russh::mac::Name::try_from(*name).map_err(|_| unknown_algo("mac", name))?);
    }
    Ok(out)
}

fn parse_compression(names: &[&str]) -> Result<Vec<russh::compression::Name>, BoxError> {
    let mut out = Vec::new();
    for name in names {
        out.push(
            russh::compression::Name::try_from(*name)
                .map_err(|_| unknown_algo("compression", name))?,
        );
    }
    Ok(out)
}

/// 把 preset + algorithm order + compression 開關 + rekey 套進
/// russh client Config。優先序：preset 先鋪底，使用者 order
/// 非空的類別整類取代；compression order 非空時壓過 compression
/// 布林開關（true = zlib@openssh.com,zlib,none；false = none only）。
fn apply_connect_options(
    config: &mut client::Config,
    params: &ConnectParams,
) -> Result<(), BoxError> {
    use std::borrow::Cow;
    if let Some(preset) = preset_lists(&params.crypto_preset)? {
        config.preferred.kex = Cow::Owned(parse_kex(preset.kex)?);
        config.preferred.key = Cow::Owned(parse_host_key(preset.host_key)?.0);
        config.preferred.cipher = Cow::Owned(parse_cipher(preset.cipher)?);
        config.preferred.mac = Cow::Owned(parse_mac(preset.mac)?);
    }
    let kex = parse_name_list(&params.kex_order);
    if !kex.is_empty() {
        config.preferred.kex = Cow::Owned(parse_kex(&kex)?);
    }
    // 批四 host key certificate 廣告（opt-in）：order 內的 cert 名稱
    // 直接指定 cert 清單；host_key_certificates 開關則把最終 plain
    // 清單整份衍生 cert 變體。兩者皆無時不廣告 cert（對齊 cbssh
    // 預設不廣告，避免只 pin plain key 的 app 被 cert 協商卡住）。
    // order 只給 cert 名稱時 plain 清單用 cert 的 base 演算法
    // （cert 優先、plain 同演算法 fallback，文件註明）。
    let host_key = parse_name_list(&params.host_key_order);
    let mut cert_algos: Vec<russh::keys::Algorithm> = Vec::new();
    if !host_key.is_empty() {
        let (plain, cert) = parse_host_key(&host_key)?;
        cert_algos = cert;
        config.preferred.key = Cow::Owned(if plain.is_empty() {
            cert_algos.clone()
        } else {
            plain
        });
    }
    if cert_algos.is_empty() && params.host_key_certificates {
        cert_algos = config.preferred.key.iter().cloned().collect();
    }
    if !cert_algos.is_empty() {
        config.preferred.host_key_certificates = Cow::Owned(cert_algos);
    }
    let cipher = parse_name_list(&params.cipher_order);
    if !cipher.is_empty() {
        config.preferred.cipher = Cow::Owned(parse_cipher(&cipher)?);
    }
    let mac = parse_name_list(&params.mac_order);
    if !mac.is_empty() {
        config.preferred.mac = Cow::Owned(parse_mac(&mac)?);
    }
    let compression = parse_name_list(&params.compression_order);
    if !compression.is_empty() {
        config.preferred.compression = Cow::Owned(parse_compression(&compression)?);
    } else if params.compression {
        config.preferred.compression = Cow::Owned(vec![
            russh::compression::ZLIB_LEGACY,
            russh::compression::ZLIB,
            russh::compression::NONE,
        ]);
    } else {
        config.preferred.compression = Cow::Owned(vec![russh::compression::NONE]);
    }

    // Rekey（russh Limits）：直接寫欄位，不走 Limits::new 的 assert
    // （跨 FFI 不可 panic）；資料量 clamp 到 russh 上限 1GiB，
    // Kotlin 層已先擋超過上限的值並拋錯，這裡是防禦性 clamp。
    if params.rekey_after_ms >= 0 {
        config.limits.rekey_time_limit = if params.rekey_after_ms == 0 {
            // 停用近似：russh 無「永不 rekey」，用約 10 年。
            Duration::from_secs(10 * 365 * 24 * 3600)
        } else {
            Duration::from_millis(params.rekey_after_ms as u64)
        };
    }
    if params.rekey_after_bytes >= 0 {
        let limit = if params.rekey_after_bytes == 0 {
            1usize << 30
        } else {
            (params.rekey_after_bytes as usize).min(1usize << 30)
        };
        config.limits.rekey_read_limit = limit;
        config.limits.rekey_write_limit = limit;
    }
    Ok(())
}

/// IP version 選擇：解析 host、依位址族篩選、逐一試 TCP 連線，
/// 成功後交 connect_stream。篩完沒位址明確報錯，不默默改族。
/// Jump 時只用在第一跳（後續跳走前一跳的 direct-tcpip channel，
/// 位址由前一跳 server 解析，ipVersion 不套用，cbssh 同形狀）。
async fn connect_tcp(
    host: &str,
    port: u16,
    ip_version: i32,
) -> Result<tokio::net::TcpStream, BoxError> {
    let resolved: Vec<std::net::SocketAddr> = tokio::net::lookup_host((host, port))
        .await
        .map_err(|e| format!("russh resolve {host}:{port} failed: {e}"))?
        .collect();
    let mut addrs: Vec<std::net::SocketAddr> = Vec::new();
    for addr in resolved {
        let keep = match ip_version {
            1 => addr.is_ipv4(),
            2 => addr.is_ipv6(),
            _ => true,
        };
        if keep && !addrs.contains(&addr) {
            addrs.push(addr);
        }
    }
    if addrs.is_empty() {
        let family = match ip_version {
            1 => "IPv4",
            2 => "IPv6",
            _ => "IP",
        };
        return Err(format!(
            "russh connect {host}:{port}: no {family} address for host (ipVersion filter)"
        )
        .into());
    }
    let mut last_err: Option<std::io::Error> = None;
    for addr in &addrs {
        match tokio::net::TcpStream::connect(addr).await {
            Ok(stream) => return Ok(stream),
            Err(e) => last_err = Some(e),
        }
    }
    Err(format!(
        "russh connect {host}:{port} failed for all {} address(es): {}",
        addrs.len(),
        last_err.map(|e| e.to_string()).unwrap_or_default()
    )
    .into())
}

/// 一跳的底層 stream：第一跳是真 TCP，後續跳是前一跳 session 的
/// direct-tcpip channel stream。兩者都餵 connect_stream。
enum HopStream {
    Tcp(tokio::net::TcpStream),
    Channel(russh::ChannelStream<client::Msg>),
    /// Proxy egress (批六): TCP stream after SOCKS5 / HTTP CONNECT
    /// handshake; `leftover` holds bytes read past the proxy reply
    /// (HTTP headers can share a segment with the SSH banner) and
    /// must be served before the socket.
    Proxy {
        stream: tokio::net::TcpStream,
        leftover: std::collections::VecDeque<u8>,
    },
}

impl tokio::io::AsyncRead for HopStream {
    fn poll_read(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        buf: &mut tokio::io::ReadBuf<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        match &mut *self {
            HopStream::Tcp(stream) => std::pin::Pin::new(stream).poll_read(cx, buf),
            HopStream::Channel(stream) => std::pin::Pin::new(stream).poll_read(cx, buf),
            HopStream::Proxy { stream, leftover } => {
                if !leftover.is_empty() {
                    let n = leftover.len().min(buf.remaining());
                    let (head, _) = leftover.as_slices();
                    let take = head.len().min(n);
                    buf.put_slice(&head[..take]);
                    if take < n {
                        // VecDeque wrapped: serve the second slice too.
                        let (_, tail) = leftover.as_slices();
                        buf.put_slice(&tail[..n - take]);
                    }
                    leftover.drain(..n);
                    return std::task::Poll::Ready(Ok(()));
                }
                std::pin::Pin::new(stream).poll_read(cx, buf)
            }
        }
    }
}

impl tokio::io::AsyncWrite for HopStream {
    fn poll_write(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        buf: &[u8],
    ) -> std::task::Poll<std::io::Result<usize>> {
        match &mut *self {
            HopStream::Tcp(stream) => std::pin::Pin::new(stream).poll_write(cx, buf),
            HopStream::Channel(stream) => std::pin::Pin::new(stream).poll_write(cx, buf),
            HopStream::Proxy { stream, .. } => std::pin::Pin::new(stream).poll_write(cx, buf),
        }
    }

    fn poll_flush(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        match &mut *self {
            HopStream::Tcp(stream) => std::pin::Pin::new(stream).poll_flush(cx),
            HopStream::Channel(stream) => std::pin::Pin::new(stream).poll_flush(cx),
            HopStream::Proxy { stream, .. } => std::pin::Pin::new(stream).poll_flush(cx),
        }
    }

    fn poll_shutdown(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        match &mut *self {
            HopStream::Tcp(stream) => std::pin::Pin::new(stream).poll_shutdown(cx),
            HopStream::Channel(stream) => std::pin::Pin::new(stream).poll_shutdown(cx),
            HopStream::Proxy { stream, .. } => std::pin::Pin::new(stream).poll_shutdown(cx),
        }
    }
}

/// 單跳認證（none probe -> publickey 外包簽名 -> password ->
/// keyboard-interactive）。每跳獨立認證與 host key 驗證，回呼以
/// 該跳 hostname/username 區分（cbssh jump chain 同形狀）。
// ---------------------------------------------------------------------------
// Proxy egress (批六 PROXY_SOCKS / PROXY_HTTP): hand-written SOCKS5 and
// HTTP CONNECT clients. First hop only; the target hostname is handed
// to the proxy for resolution (SOCKS5 domain ATYP / CONNECT authority),
// never resolved locally. ip_version filters the proxy's own addresses.
// ---------------------------------------------------------------------------

const PROXY_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(30);

/// SOCKS5 client handshake (RFC 1928 + RFC 1929 username/password):
/// CONNECT to host:port. Domain targets stay domains; IP literals use
/// their ATYP. Reply bound address is consumed exactly, so no leftover.
async fn socks5_connect(
    stream: &mut tokio::net::TcpStream,
    username: &str,
    password: &str,
    host: &str,
    port: u16,
) -> Result<(), BoxError> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let use_auth = !username.is_empty();
    let greeting: &[u8] = if use_auth {
        &[0x05, 0x02, 0x00, 0x02]
    } else {
        &[0x05, 0x01, 0x00]
    };
    stream.write_all(greeting).await?;
    let mut method = [0u8; 2];
    stream.read_exact(&mut method).await?;
    if method[0] != 0x05 {
        return Err(format!("socks5 proxy bad version {}", method[0]).into());
    }
    match method[1] {
        0x00 => {}
        0x02 if use_auth => {
            if username.len() > 255 || password.len() > 255 {
                return Err("socks5 proxy username/password too long".into());
            }
            let mut auth = vec![0x01, username.len() as u8];
            auth.extend_from_slice(username.as_bytes());
            auth.push(password.len() as u8);
            auth.extend_from_slice(password.as_bytes());
            stream.write_all(&auth).await?;
            let mut reply = [0u8; 2];
            stream.read_exact(&mut reply).await?;
            if reply[1] != 0x00 {
                return Err("socks5 proxy username/password rejected".into());
            }
        }
        0xFF => return Err("socks5 proxy: no acceptable authentication method".into()),
        other => {
            return Err(format!("socks5 proxy selected unsupported method {other}").into());
        }
    }
    let mut request = vec![0x05, 0x01, 0x00];
    if let Ok(ip) = host.parse::<std::net::Ipv4Addr>() {
        request.push(0x01);
        request.extend_from_slice(&ip.octets());
    } else if let Ok(ip) = host.parse::<std::net::Ipv6Addr>() {
        request.push(0x04);
        request.extend_from_slice(&ip.octets());
    } else {
        if host.len() > 255 {
            return Err("socks5 proxy target hostname too long".into());
        }
        request.push(0x03);
        request.push(host.len() as u8);
        request.extend_from_slice(host.as_bytes());
    }
    request.extend_from_slice(&port.to_be_bytes());
    stream.write_all(&request).await?;
    stream.flush().await?;
    let mut header = [0u8; 4];
    stream.read_exact(&mut header).await?;
    if header[0] != 0x05 {
        return Err(format!("socks5 proxy bad reply version {}", header[0]).into());
    }
    // Consume the bound address before judging REP, so a failure reply
    // is fully read (same RST lesson as the SOCKS5 server side).
    match header[3] {
        0x01 => {
            let mut addr = [0u8; 6];
            stream.read_exact(&mut addr).await?;
        }
        0x03 => {
            let mut len = [0u8; 1];
            stream.read_exact(&mut len).await?;
            let mut addr = vec![0u8; len[0] as usize + 2];
            stream.read_exact(&mut addr).await?;
        }
        0x04 => {
            let mut addr = [0u8; 18];
            stream.read_exact(&mut addr).await?;
        }
        atyp => {
            return Err(format!("socks5 proxy reply address type {atyp} not supported").into());
        }
    }
    if header[1] != 0x00 {
        return Err(format!(
            "socks5 proxy CONNECT {host}:{port} refused (REP={})",
            header[1]
        )
        .into());
    }
    Ok(())
}

/// HTTP CONNECT client handshake: authority-form target, optional
/// Basic Proxy-Authorization. Returns bytes read past the header block
/// (the SSH banner may share the segment) as leftover for HopStream.
async fn http_connect(
    stream: &mut tokio::net::TcpStream,
    username: &str,
    password: &str,
    host: &str,
    port: u16,
) -> Result<Vec<u8>, BoxError> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    // IPv6 literal authority needs brackets.
    let authority = if host.contains(':') && !host.starts_with('[') {
        format!("[{host}]:{port}")
    } else {
        format!("{host}:{port}")
    };
    let mut request = format!(
        "CONNECT {authority} HTTP/1.1\r\nHost: {authority}\r\nProxy-Connection: keep-alive\r\n"
    );
    if !username.is_empty() {
        let credentials = format!("{username}:{password}");
        request.push_str(&format!(
            "Proxy-Authorization: Basic {}\r\n",
            base64_padded(credentials.as_bytes())
        ));
    }
    request.push_str("\r\n");
    stream.write_all(request.as_bytes()).await?;
    stream.flush().await?;
    // Read until the header terminator, capping the header block.
    let mut buffer: Vec<u8> = Vec::new();
    let mut chunk = [0u8; 1024];
    let header_end = loop {
        if let Some(pos) = buffer
            .windows(4)
            .position(|window| window == b"\r\n\r\n")
        {
            break pos + 4;
        }
        if buffer.len() > 64 * 1024 {
            return Err("http proxy CONNECT response headers too large".into());
        }
        let n = stream.read(&mut chunk).await?;
        if n == 0 {
            return Err("http proxy CONNECT closed before response headers".into());
        }
        buffer.extend_from_slice(&chunk[..n]);
    };
    let headers = String::from_utf8_lossy(&buffer[..header_end]).into_owned();
    let status_line = headers.lines().next().unwrap_or_default();
    let status: u32 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|code| code.parse().ok())
        .ok_or_else(|| format!("http proxy CONNECT bad status line: {status_line:?}"))?;
    if status != 200 {
        return Err(format!(
            "http proxy CONNECT {authority} refused (status {status})"
        )
        .into());
    }
    Ok(buffer[header_end..].to_vec())
}

/// Standard base64 with padding (Proxy-Authorization Basic).
fn base64_padded(data: &[u8]) -> String {
    let mut out = base64_nopad(data);
    while out.len() % 4 != 0 {
        out.push('=');
    }
    out
}

/// Connect the first hop through the configured proxy (批六).
/// ip_version filters the proxy's addresses; the target is resolved
/// by the proxy.
async fn connect_via_proxy(
    params: &ConnectParams,
    host: &str,
    port: u16,
) -> Result<HopStream, BoxError> {
    if params.proxy_host.is_empty() {
        return Err("proxy host is empty".into());
    }
    if !(1..=65535).contains(&params.proxy_port) {
        return Err(format!("proxy port out of range: {}", params.proxy_port).into());
    }
    let mut stream = connect_tcp(&params.proxy_host, params.proxy_port as u16, params.ip_version)
        .await
        .map_err(|e| format!("proxy connect {}:{} failed: {e}", params.proxy_host, params.proxy_port))?;
    let handshake = async {
        match params.proxy_kind {
            1 => {
                socks5_connect(
                    &mut stream,
                    &params.proxy_username,
                    &params.proxy_password,
                    host,
                    port,
                )
                .await?;
                Ok::<Vec<u8>, BoxError>(Vec::new())
            }
            2 => {
                http_connect(
                    &mut stream,
                    &params.proxy_username,
                    &params.proxy_password,
                    host,
                    port,
                )
                .await
            }
            other => Err(format!("unknown proxy kind {other}").into()),
        }
    };
    let leftover = tokio::time::timeout(PROXY_HANDSHAKE_TIMEOUT, handshake)
        .await
        .map_err(|_| -> BoxError { "proxy handshake timed out".into() })??;
    Ok(HopStream::Proxy {
        stream,
        leftover: leftover.into(),
    })
}

/// 連外部 ssh-agent（批四 AUTH_EXTERNAL_AGENT）：unix 走 UDS
/// （socket 空 = SSH_AUTH_SOCK），Windows 走 named pipe（socket
/// 非空）或 Pageant（socket 空）。Android/iOS 同為 unix cfg 能編，
/// 但 Kotlin 層只在 Desktop 開啟（無外部 agent 的平台明確不支援）。
async fn connect_external_agent(
    socket: &str,
) -> Result<
    russh::keys::agent::client::AgentClient<
        Box<dyn russh::keys::agent::client::AgentStream + Send + Unpin>,
    >,
    String,
> {
    use russh::keys::agent::client::AgentClient;
    #[cfg(windows)]
    {
        if socket.is_empty() {
            AgentClient::connect_pageant()
                .await
                .map(|client| client.dynamic())
                .map_err(|e| format!("external agent (Pageant) connect failed: {e}"))
        } else {
            AgentClient::connect_named_pipe(socket)
                .await
                .map(|client| client.dynamic())
                .map_err(|e| format!("external agent (named pipe {socket}) connect failed: {e}"))
        }
    }
    #[cfg(not(windows))]
    {
        if socket.is_empty() {
            AgentClient::connect_env()
                .await
                .map(|client| client.dynamic())
                .map_err(|e| format!("external agent (SSH_AUTH_SOCK) connect failed: {e}"))
        } else {
            AgentClient::connect_uds(socket)
                .await
                .map(|client| client.dynamic())
                .map_err(|e| format!("external agent (socket {socket}) connect failed: {e}"))
        }
    }
}

/// 外部 agent 認證：列 identities（含 cert identity）逐一試，
/// 簽名由 agent 本人做（AgentClient 實作 russh Signer）。
/// 回傳 Ok(true) 認證成功；Ok(false) agent 可用但全被拒；
/// Err 附原因（連不上/列不出 identities），呼叫端併入最終錯誤。
async fn authenticate_external_agent(
    session: &mut client::Handle<Handler>,
    hop: &JumpHop,
    socket: &str,
    remaining: &mut Vec<String>,
) -> Result<bool, String> {
    use russh::keys::agent::AgentIdentity;
    let mut agent = connect_external_agent(socket).await?;
    // Destination-constrained identities need session-bind; plain
    // identities work without it. Bind best-effort when russh has
    // the binding context, never fail auth just for the bind.
    if let Some(binding) = session.agent_session_binding() {
        if let Err(e) = agent.bind_session(binding, false).await {
            eprintln!("russh-ffi: agent session-bind failed (continuing): {e}");
        }
    }
    let identities = agent
        .request_identities()
        .await
        .map_err(|e| format!("external agent identities failed: {e}"))?;
    if identities.is_empty() {
        return Err("external agent has no identities".into());
    }
    for identity in identities {
        let result = match &identity {
            AgentIdentity::PublicKey { key, .. } => {
                let hash_alg = if key.algorithm().is_rsa() {
                    session
                        .best_supported_rsa_hash()
                        .await
                        .ok()
                        .flatten()
                        .flatten()
                } else {
                    None
                };
                session
                    .authenticate_publickey_with(&hop.username, key.clone(), hash_alg, &mut agent)
                    .await
                    .map_err(|e| e.to_string())
            }
            AgentIdentity::Certificate { certificate, .. } => {
                let hash_alg = if certificate.algorithm().is_rsa() {
                    session
                        .best_supported_rsa_hash()
                        .await
                        .ok()
                        .flatten()
                        .flatten()
                } else {
                    None
                };
                session
                    .authenticate_certificate_with(
                        &hop.username,
                        certificate.clone(),
                        hash_alg,
                        &mut agent,
                    )
                    .await
                    .map_err(|e| e.to_string())
            }
        };
        match result {
            Ok(AuthResult::Success) => return Ok(true),
            Ok(AuthResult::Failure {
                remaining_methods, ..
            }) => {
                *remaining = remaining_methods.iter().map(String::from).collect();
            }
            Err(e) => {
                eprintln!("russh-ffi: external agent sign/auth error: {e}");
            }
        }
    }
    Ok(false)
}

async fn authenticate_hop(
    session: &mut client::Handle<Handler>,
    hop: &JumpHop,
    callbacks: &Arc<dyn Callbacks>,
    params: &ConnectParams,
) -> Result<(), BoxError> {
    let mut remaining: Vec<String> = Vec::new();
    let mut authed = false;
    // 明確啟用的認證方式失敗原因，併入最終錯誤訊息不默默吞掉。
    let mut auth_detail: Vec<String> = Vec::new();
    match session.authenticate_none(&hop.username).await? {
        AuthResult::Success => authed = true,
        AuthResult::Failure {
            remaining_methods, ..
        } => {
            remaining = remaining_methods.iter().map(String::from).collect();
        }
    }
    if !authed {
        callbacks.on_auth_methods(&remaining);
    }

    if !authed && (remaining.is_empty() || remaining.iter().any(|m| m == "publickey")) {
        for entry in callbacks.public_keys_needed(&hop.host, &hop.username) {
            let mut parts = entry.split('\t');
            let (Some(id), Some(algo), Some(blob), kind) = (
                parts.next(),
                parts.next(),
                parts.next(),
                parts.next().unwrap_or("PLAIN"),
            ) else {
                continue;
            };
            // 批六誠實標示：FIDO2 sk- / PIV 金鑰需實體金鑰流程
            // （sk flags/counter、PIV 簽名格式），russh 側簽名外包
            // 形狀不含，明確跳過並記入錯誤詳情，不假裝嘗試。
            if kind == "FIDO2_SK" || kind == "PIV" {
                auth_detail.push(format!(
                    "{kind} key {id} not supported by russh engine (needs hardware key flow)"
                ));
                continue;
            }
            let openssh = format!("{algo} {blob}");
            let mut signer = CallbackSigner {
                callbacks: callbacks.clone(),
                key_id: id.to_string(),
            };
            // 批四 AUTH_CERTIFICATE：blob 是 OpenSSH certificate，
            // 簽名同樣外包給 app（CallbackSigner），私鑰不進 Rust。
            if kind == "CERTIFICATE" {
                let Ok(cert) = russh::keys::Certificate::from_openssh(&openssh) else {
                    eprintln!("russh-ffi: certificate parse failed for {algo}");
                    auth_detail.push(format!("certificate {id} parse failed"));
                    continue;
                };
                let hash_alg = if cert.algorithm().is_rsa() {
                    session
                        .best_supported_rsa_hash()
                        .await
                        .ok()
                        .flatten()
                        .flatten()
                } else {
                    None
                };
                match session
                    .authenticate_certificate_with(&hop.username, cert, hash_alg, &mut signer)
                    .await
                {
                    Ok(AuthResult::Success) => {
                        authed = true;
                        break;
                    }
                    Ok(AuthResult::Failure {
                        remaining_methods, ..
                    }) => {
                        remaining = remaining_methods.iter().map(String::from).collect();
                    }
                    Err(e) => {
                        eprintln!("russh-ffi: certificate auth signer error: {e}");
                        continue;
                    }
                }
                continue;
            }
            let Ok(public_key) = russh::keys::PublicKey::from_openssh(&openssh) else {
                eprintln!("russh-ffi: public key parse failed for {algo}");
                continue;
            };
            let hash_alg = if algo.starts_with("ssh-rsa") || algo.starts_with("rsa-") {
                session
                    .best_supported_rsa_hash()
                    .await
                    .ok()
                    .flatten()
                    .flatten()
            } else {
                None
            };
            match session
                .authenticate_publickey_with(&hop.username, public_key, hash_alg, &mut signer)
                .await
            {
                Ok(AuthResult::Success) => {
                    authed = true;
                    break;
                }
                Ok(AuthResult::Failure {
                    remaining_methods, ..
                }) => {
                    remaining = remaining_methods.iter().map(String::from).collect();
                }
                Err(e) => {
                    eprintln!("russh-ffi: publickey auth signer error: {e}");
                    continue;
                }
            }
        }
    }

    // 批四外部 ssh-agent：app 金鑰之後、password 之前（OpenSSH
    // 順序相近）。連不上不直接失敗（password 可能還能過），
    // 但原因記下來併入最終錯誤。
    if !authed
        && params.external_agent
        && (remaining.is_empty() || remaining.iter().any(|m| m == "publickey"))
    {
        match authenticate_external_agent(
            session,
            hop,
            &params.external_agent_socket,
            &mut remaining,
        )
        .await
        {
            Ok(true) => authed = true,
            Ok(false) => auth_detail.push("external agent identities all rejected".into()),
            Err(e) => auth_detail.push(e),
        }
    }

    if !authed && (remaining.is_empty() || remaining.iter().any(|m| m == "password")) {
        if let Some(password) = callbacks.password_needed(&hop.host, &hop.username) {
            match session
                .authenticate_password(&hop.username, password)
                .await?
            {
                AuthResult::Success => authed = true,
                AuthResult::Failure {
                    remaining_methods, ..
                } => {
                    remaining = remaining_methods.iter().map(String::from).collect();
                }
            }
        }
    }

    if !authed && (remaining.is_empty() || remaining.iter().any(|m| m == "keyboard-interactive")) {
        let Ok(mut response) = session
            .authenticate_keyboard_interactive_start(&hop.username, None::<String>)
            .await
        else {
            return Err(auth_failure_message(&remaining, &auth_detail).into());
        };
        loop {
            match response {
                KeyboardInteractiveAuthResponse::Success => {
                    authed = true;
                    break;
                }
                KeyboardInteractiveAuthResponse::Failure {
                    remaining_methods, ..
                } => {
                    remaining = remaining_methods.iter().map(String::from).collect();
                    break;
                }
                KeyboardInteractiveAuthResponse::InfoRequest {
                    name,
                    instructions,
                    prompts,
                } => {
                    let prompt_texts: Vec<String> =
                        prompts.iter().map(|p| p.prompt.clone()).collect();
                    let echo: Vec<bool> = prompts.iter().map(|p| p.echo).collect();
                    let Some(answers) = callbacks.keyboard_interactive(
                        &hop.host,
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
        return Err(auth_failure_message(&remaining, &auth_detail).into());
    }
    Ok(())
}

fn auth_failure_message(remaining: &[String], detail: &[String]) -> String {
    let mut message = format!(
        "SSH authentication failed (remaining methods: {})",
        remaining.join(",")
    );
    if !detail.is_empty() {
        message.push_str(&format!("; {}", detail.join("; ")));
    }
    message
}

/// 連線（批三 jump 多跳）：hops = jump_hosts + 最終目標，逐跳
/// connect_stream + 認證；第 i>0 跳的 stream 是前一跳 session 開的
/// direct-tcpip channel。失敗時錯誤歸因第幾跳（jump hop k/N，
/// 含該跳 host:port 與角色 jump/target）；無 jump 時維持原訊息。
/// 回傳（最終 handle、中間跳 handles、主 shell channel、最終跳
/// remote-forward routes 表）。
async fn connect_async(
    params: &ConnectParams,
    callbacks: Arc<dyn Callbacks>,
) -> Result<
    (
        client::Handle<Handler>,
        Vec<Arc<client::Handle<Handler>>>,
        russh::Channel<client::Msg>,
        RemoteRoutes,
        AgentProviderSlot,
        X11Slot,
        StreamLocalRoutes,
    ),
    BoxError,
> {
    if params.jump_hosts.len() > MAX_JUMP_HOSTS {
        return Err(format!(
            "russh jump chain too long: {} > {MAX_JUMP_HOSTS}",
            params.jump_hosts.len()
        )
        .into());
    }
    let mut hops: Vec<JumpHop> = params.jump_hosts.clone();
    hops.push(JumpHop {
        host: params.host.clone(),
        port: params.port,
        username: params.username.clone(),
    });
    let total = hops.len();

    let mut jump_handles: Vec<Arc<client::Handle<Handler>>> = Vec::new();
    let mut prev: Option<Arc<client::Handle<Handler>>> = None;

    for (index, hop) in hops.iter().enumerate() {
        let is_final = index + 1 == total;
        let hop_result: Result<
            (
                client::Handle<Handler>,
                RemoteRoutes,
                AgentProviderSlot,
                X11Slot,
                StreamLocalRoutes,
            ),
            BoxError,
        > = async {
            // russh 0.67 起 Config 為 non-exhaustive，不可用 struct expression。
            let mut config = client::Config::default();
            config.inactivity_timeout = None;
            if params.keepalive_ms > 0 {
                config.keepalive_interval = Some(Duration::from_millis(params.keepalive_ms as u64));
            }
            // 批二：preset / algorithm order / compression / rekey（每跳同設定）。
            apply_connect_options(&mut config, params)?;
            let remote_routes: RemoteRoutes = Arc::new(Mutex::new(Vec::new()));
            let agent_provider: AgentProviderSlot = Arc::new(Mutex::new(None));
            let x11: X11Slot = Arc::new(Mutex::new(None));
            let streamlocal_routes: StreamLocalRoutes = Arc::new(Mutex::new(Vec::new()));
            let handler = Handler {
                callbacks: callbacks.clone(),
                hostname: hop.host.clone(),
                port: hop.port,
                remote_routes: remote_routes.clone(),
                agent_provider: agent_provider.clone(),
                x11: x11.clone(),
                streamlocal_routes: streamlocal_routes.clone(),
                announced_host_keys: Arc::new(Mutex::new(Vec::new())),
                host_key_is_certificate: false,
            };
            let stream = match &prev {
                None => {
                    // 第一跳：自行解析+篩位址族後 connect_stream；
                    // host key 驗證仍用原始 hostname（handler 內）。
                    // 批六 proxy 只套第一跳，目標交 proxy 解析。
                    if params.proxy_kind != 0 {
                        connect_via_proxy(params, &hop.host, hop.port).await?
                    } else {
                        HopStream::Tcp(connect_tcp(&hop.host, hop.port, params.ip_version).await?)
                    }
                }
                Some(prev_handle) => {
                    let channel = prev_handle
                        .channel_open_direct_tcpip(
                            hop.host.clone(),
                            hop.port as u32,
                            "127.0.0.1",
                            0,
                        )
                        .await
                        .map_err(|e| {
                            format!(
                                "direct-tcpip via previous hop to {}:{} failed: {e}",
                                hop.host, hop.port
                            )
                        })?;
                    HopStream::Channel(channel.into_stream())
                }
            };
            let mut session = client::connect_stream(Arc::new(config), stream, handler).await?;
            authenticate_hop(&mut session, hop, &callbacks, params).await?;
            Ok((
                session,
                remote_routes,
                agent_provider,
                x11,
                streamlocal_routes,
            ))
        }
        .await;

        let (session, remote_routes, agent_provider, x11, streamlocal_routes) = match hop_result {
            Ok(pair) => pair,
            Err(e) => {
                if total > 1 {
                    let role = if is_final { "target" } else { "jump" };
                    return Err(format!(
                        "russh jump hop {}/{total} ({role} {}:{}): {e}",
                        index + 1,
                        hop.host,
                        hop.port
                    )
                    .into());
                }
                return Err(e);
            }
        };

        if is_final {
            let shell_result: Result<russh::Channel<client::Msg>, BoxError> = async {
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
                Ok(channel)
            }
            .await;
            let channel = match shell_result {
                Ok(channel) => channel,
                Err(e) => {
                    if total > 1 {
                        return Err(format!(
                            "russh jump hop {total}/{total} (target {}:{}): {e}",
                            hop.host, hop.port
                        )
                        .into());
                    }
                    return Err(e);
                }
            };
            return Ok((
                session,
                jump_handles,
                channel,
                remote_routes,
                agent_provider,
                x11,
                streamlocal_routes,
            ));
        }

        let handle = Arc::new(session);
        jump_handles.push(handle.clone());
        prev = Some(handle);
    }
    unreachable!("hops always ends with the final target")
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
    crypto_preset: JString,
    kex_order: JString,
    host_key_order: JString,
    cipher_order: JString,
    mac_order: JString,
    compression_order: JString,
    rekey_after_ms: jlong,
    rekey_after_bytes: jlong,
    ip_version: jint,
    jump_hosts: JString,
    host_key_certificates: jboolean,
    external_agent: jboolean,
    external_agent_socket: JString,
    proxy_kind: jint,
    proxy_host: JString,
    proxy_port: jint,
    proxy_username: JString,
    proxy_password: JString,
    callbacks_obj: JObject,
) -> jlong {
    let jump_hosts = match parse_jump_hosts(&jstring(&mut env, &jump_hosts)) {
        Ok(hops) => hops,
        Err(e) => {
            throw(&mut env, &e);
            return -1;
        }
    };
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
        crypto_preset: jstring(&mut env, &crypto_preset),
        kex_order: jstring(&mut env, &kex_order),
        host_key_order: jstring(&mut env, &host_key_order),
        cipher_order: jstring(&mut env, &cipher_order),
        mac_order: jstring(&mut env, &mac_order),
        compression_order: jstring(&mut env, &compression_order),
        rekey_after_ms,
        rekey_after_bytes,
        ip_version,
        jump_hosts,
        host_key_certificates: host_key_certificates != 0,
        external_agent: external_agent != 0,
        external_agent_socket: jstring(&mut env, &external_agent_socket),
        proxy_kind,
        proxy_host: jstring(&mut env, &proxy_host),
        proxy_port,
        proxy_username: jstring(&mut env, &proxy_username),
        proxy_password: jstring(&mut env, &proxy_password),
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

/// Ordered bounded write queue for one channel (main shell and extra
/// channels share this, 批三 unified): a single writer task drains it,
/// so data / resize / eof reach the server in call order. Bounded
/// (64 messages): host callers block when full instead of growing
/// memory without limit (backpressure to the caller thread; terminal
/// input is small, forwarding relays do not use this queue at all --
/// they copy_bidirectional over the channel stream). Close travels on
/// a side channel so it is never stuck behind a full data queue.
enum ChannelWriteMsg {
    Data(Vec<u8>),
    Resize(u32, u32, u32, u32),
    Eof,
}

struct WriterQueue {
    tx: mpsc::Sender<ChannelWriteMsg>,
    close_tx: Mutex<Option<oneshot::Sender<Option<oneshot::Sender<()>>>>>,
}

impl WriterQueue {
    fn send(&self, msg: ChannelWriteMsg) {
        // blocking_send panics inside a tokio runtime; host calls come
        // from Kotlin threads, but guard anyway (drop rather than panic
        // across FFI if ever called from a callback on a worker).
        if tokio::runtime::Handle::try_current().is_ok() {
            let _ = self.tx.try_send(msg);
        } else {
            let _ = self.tx.blocking_send(msg);
        }
    }

    /// Ask the writer task to eof+close the channel (dropping queued
    /// data). With ack, the receiver resolves after eof/close are sent.
    fn close(&self, ack: Option<oneshot::Sender<()>>) {
        if let Some(tx) = self.close_tx.lock().unwrap().take() {
            let _ = tx.send(ack);
        } else if let Some(ack) = ack {
            let _ = ack.send(());
        }
    }
}

fn spawn_writer_queue(
    runtime: &tokio::runtime::Runtime,
    writer: Arc<russh::ChannelWriteHalf<client::Msg>>,
) -> WriterQueue {
    let (tx, mut rx) = mpsc::channel::<ChannelWriteMsg>(64);
    let (close_tx, mut close_rx) = oneshot::channel::<Option<oneshot::Sender<()>>>();
    runtime.spawn(async move {
        loop {
            tokio::select! {
                biased;
                close = &mut close_rx => {
                    let _ = writer.eof().await;
                    let _ = writer.close().await;
                    if let Ok(Some(ack)) = close {
                        let _ = ack.send(());
                    }
                    break;
                }
                msg = rx.recv() => {
                    match msg {
                        Some(ChannelWriteMsg::Data(bytes)) => {
                            let _ = writer.data_bytes(bytes).await;
                        }
                        Some(ChannelWriteMsg::Resize(cols, rows, width_px, height_px)) => {
                            let _ = writer.window_change(cols, rows, width_px, height_px).await;
                        }
                        Some(ChannelWriteMsg::Eof) => {
                            let _ = writer.eof().await;
                        }
                        None => break,
                    }
                }
            }
        }
    });
    WriterQueue {
        tx,
        close_tx: Mutex::new(Some(close_tx)),
    }
}

/// Shared by JNI and C ABI: build runtime, connect (blocking, incl.
/// jump chain), spawn the reader + writer queue, register the session,
/// return its handle id.
fn start_session(params: &ConnectParams, callbacks: Arc<dyn Callbacks>) -> Result<i64, String> {
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .build()
        .map_err(|e| format!("tokio runtime failed: {e}"))?;

    let (handle, jump_handles, channel, remote_routes, agent_provider, x11, streamlocal_routes) =
        runtime
        .block_on(connect_async(params, callbacks.clone()))
        .map_err(|e| format!("russh connect failed: {e}"))?;

    let (read_half, write_half) = channel.split();
    let main_writer = Arc::new(write_half);
    // Main shell channel pending-reply queue, pre-seeded with two
    // dummy entries for the PTY + shell replies sent during connect
    // (replies arrive FIFO), so a later auth-agent-req reply
    // correlates to its own entry instead of a stale shell reply.
    let mut seeded = VecDeque::new();
    for _ in 0..2 {
        let (tx, _rx) = oneshot::channel::<bool>();
        seeded.push_back(tx);
    }
    let main_pending = Arc::new(tokio::sync::Mutex::new(seeded));
    spawn_channel_reader(
        &runtime,
        read_half,
        callbacks.clone(),
        Some(main_pending.clone()),
        Arc::new(std::sync::atomic::AtomicBool::new(false)),
    );
    let queue = spawn_writer_queue(&runtime, main_writer.clone());

    let session = Arc::new(Session {
        runtime,
        handle: Arc::new(handle),
        jump_handles,
        queue,
        remote_routes,
        agent_provider,
        x11,
        streamlocal_routes,
        main_writer,
        main_pending,
        main_request_lock: tokio::sync::Mutex::new(()),
    });
    let id = NEXT_ID.fetch_add(1, Ordering::SeqCst);
    sessions().lock().unwrap().insert(id, session);
    Ok(id)
}

fn session_write(handle: i64, bytes: Vec<u8>) {
    if let Some(session) = get_session(handle) {
        session.queue.send(ChannelWriteMsg::Data(bytes));
    }
}

fn session_resize(handle: i64, columns: i32, rows: i32, width_px: i32, height_px: i32) {
    if let Some(session) = get_session(handle) {
        session.queue.send(ChannelWriteMsg::Resize(
            columns.max(1) as u32,
            rows.max(1) as u32,
            width_px.max(0) as u32,
            height_px.max(0) as u32,
        ));
    }
}

fn session_close(handle: i64) {
    // Extra channels and forwards die with the session; drop their
    // registry entries so stale ids cannot be reused after close. The
    // host is expected to close channels/forwards first (Kotlin does).
    channels()
        .lock()
        .unwrap()
        .retain(|_, channel| channel.session_id != handle);
    stop_session_forwards(handle);
    stop_session_sftp(handle);
    let session = sessions().lock().unwrap().remove(&handle);
    if let Some(session) = session {
        session.remote_routes.lock().unwrap().clear();
        *session.agent_provider.lock().unwrap() = None;
        *session.x11.lock().unwrap() = None;
        session.streamlocal_routes.lock().unwrap().clear();
        // Drop the runtime off the calling thread; shutdown may block.
        std::thread::spawn(move || {
            let (ack_tx, ack_rx) = oneshot::channel::<()>();
            session.queue.close(Some(ack_tx));
            let handle = session.handle.clone();
            let jump_handles = session.jump_handles.clone();
            session.runtime.block_on(async move {
                let _ = tokio::time::timeout(CHANNEL_CLOSE_GRACE, ack_rx).await;
                let _ = handle
                    .disconnect(Disconnect::ByApplication, "", "English")
                    .await;
                // Jump hops disconnect in reverse connect order.
                for jump in jump_handles.iter().rev() {
                    let _ = jump
                        .disconnect(Disconnect::ByApplication, "", "English")
                        .await;
                }
            });
            drop(session);
        });
    }
}

fn get_session(handle: i64) -> Option<Arc<Session>> {
    sessions().lock().unwrap().get(&handle).cloned()
}

/// Agent forwarding (批四): install the provider, then send
/// auth-agent-req@openssh.com on the main shell channel and block
/// until the server replies. The provider is installed first so a
/// server that opens an agent channel immediately finds it; on
/// rejection/timeout the slot is cleared again. Re-calling replaces
/// the provider (cbssh enableAgentForwarding shape). Blocks the
/// calling thread; must not be called from a tokio worker.
fn request_agent_forwarding(
    session_id: i64,
    provider: Arc<dyn AgentProviderCallbacks>,
) -> Result<(), String> {
    let session = get_session(session_id)
        .ok_or_else(|| format!("russh session {session_id} not found (closed?)"))?;
    *session.agent_provider.lock().unwrap() = Some(provider);
    let result = session.runtime.block_on(async {
        let _guard = session.main_request_lock.lock().await;
        let (tx, rx) = oneshot::channel::<bool>();
        session.main_pending.lock().await.push_back(tx);
        if let Err(e) = session.main_writer.agent_forward(true).await {
            session.main_pending.lock().await.pop_back();
            return Err(format!("russh agent forwarding request send failed: {e}"));
        }
        match tokio::time::timeout(CHANNEL_REQUEST_TIMEOUT, rx).await {
            Ok(Ok(true)) => Ok(()),
            Ok(Ok(false)) => Err("russh agent forwarding request rejected by server".into()),
            Ok(Err(_)) => Err(
                "russh agent forwarding request failed: channel closed before reply".into(),
            ),
            Err(_) => {
                session.main_pending.lock().await.pop_front();
                Err("russh agent forwarding request timed out waiting for server reply".into())
            }
        }
    });
    if result.is_err() {
        *session.agent_provider.lock().unwrap() = None;
    }
    result
}

// ---------------------------------------------------------------------------
// X11 forwarding (批六): x11-req on the main channel + relay of
// server-opened x11 channels to the local X server.
// ---------------------------------------------------------------------------

/// Parse an X display string: ":0", ":0.1", "host:0", "host:0.1",
/// "unix/:0", "hostname/unix:0". Returns (host, display, screen);
/// host None = local. Empty display falls back to $DISPLAY.
fn parse_display(display: &str) -> Result<(Option<String>, u32, u32), String> {
    let display = if display.is_empty() {
        std::env::var("DISPLAY").map_err(|_| {
            "russh X11 forwarding: no display given and DISPLAY is not set".to_string()
        })?
    } else {
        display.to_string()
    };
    let (host_part, rest) = match display.rsplit_once(':') {
        Some((host, rest)) => (host, rest),
        None => {
            return Err(format!(
                "russh X11 forwarding: display {display:?} has no ':' (expected [host]:display[.screen])"
            ));
        }
    };
    let (display_number, screen) = match rest.split_once('.') {
        Some((number, screen)) => (
            number
                .parse::<u32>()
                .map_err(|_| format!("russh X11 forwarding: bad display number in {display:?}"))?,
            screen
                .parse::<u32>()
                .map_err(|_| format!("russh X11 forwarding: bad screen number in {display:?}"))?,
        ),
        None => (
            rest.parse::<u32>()
                .map_err(|_| format!("russh X11 forwarding: bad display number in {display:?}"))?,
            0,
        ),
    };
    // "unix" / "hostname/unix" / "" / "localhost" are local displays.
    let host = match host_part.trim_end_matches('/') {
        "" | "unix" | "localhost" => None,
        other if other.ends_with("/unix") => None,
        other => Some(other.to_string()),
    };
    Ok((host, display_number, screen))
}

fn hex_decode(input: &str) -> Option<Vec<u8>> {
    if input.len() % 2 != 0 {
        return None;
    }
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(input.len() / 2);
    for pair in bytes.chunks(2) {
        let hi = (pair[0] as char).to_digit(16)?;
        let lo = (pair[1] as char).to_digit(16)?;
        out.push((hi * 16 + lo) as u8);
    }
    Some(out)
}

fn hex_encode(data: &[u8]) -> String {
    data.iter().map(|byte| format!("{byte:02x}")).collect()
}

/// Connect to the local X server for an X11 target: local displays
/// try the unix socket first, then TCP loopback 6000+display (the
/// Windows X server shape); remote hosts use TCP only. Returns a
/// boxed stream so both transports share the relay.
async fn connect_x_server(
    target: &X11Target,
) -> Result<Box<dyn AsyncReadWriteUnpin>, String> {
    let tcp_port = 6000u32
        .checked_add(target.display_number)
        .filter(|port| *port <= 65535)
        .ok_or_else(|| format!("x11 display {} out of range", target.display_number))?
        as u16;
    match &target.display_host {
        None => {
            #[cfg(unix)]
            {
                let socket_path = format!("/tmp/.X11-unix/X{}", target.display_number);
                if let Ok(stream) = tokio::net::UnixStream::connect(&socket_path).await {
                    return Ok(Box::new(stream));
                }
            }
            tokio::net::TcpStream::connect(("127.0.0.1", tcp_port))
                .await
                .map(|stream| Box::new(stream) as Box<dyn AsyncReadWriteUnpin>)
                .map_err(|e| format!("connect X server 127.0.0.1:{tcp_port} failed: {e}"))
        }
        Some(host) => tokio::net::TcpStream::connect((host.as_str(), tcp_port))
            .await
            .map(|stream| Box::new(stream) as Box<dyn AsyncReadWriteUnpin>)
            .map_err(|e| format!("connect X server {host}:{tcp_port} failed: {e}")),
    }
}

/// Swap the fake cookie for the real one in an X11 setup packet
/// (client -> X server first packet): byte order, protocol version,
/// auth name + auth data, each padded to 4 bytes. Only swaps when
/// the packet parses as MIT-MAGIC-COOKIE-1 carrying our fake cookie;
/// anything else passes through unchanged. Returns None when more
/// bytes are needed to decide.
fn swap_x11_cookie(packet: &[u8], fake: &[u8], real: &[u8]) -> Option<Vec<u8>> {
    if packet.len() < 12 {
        return None;
    }
    let little_endian = match packet[0] {
        0x6c => true,  // 'l'
        0x42 => false, // 'B'
        _ => return Some(packet.to_vec()),
    };
    let read_u16 = |offset: usize| -> u16 {
        let bytes = [packet[offset], packet[offset + 1]];
        if little_endian {
            u16::from_le_bytes(bytes)
        } else {
            u16::from_be_bytes(bytes)
        }
    };
    let name_len = read_u16(6) as usize;
    let data_len = read_u16(8) as usize;
    let padded = |len: usize| (len + 3) & !3;
    let total = 12 + padded(name_len) + padded(data_len);
    if packet.len() < total {
        return None;
    }
    let name = &packet[12..12 + name_len];
    let data_start = 12 + padded(name_len);
    let data = &packet[data_start..data_start + data_len];
    if name != b"MIT-MAGIC-COOKIE-1" || data != fake || real.len() != data_len {
        return Some(packet.to_vec());
    }
    let mut out = packet.to_vec();
    out[data_start..data_start + data_len].copy_from_slice(real);
    Some(out)
}

/// Relay one x11 channel to the local X server. With a real cookie,
/// the first client packet gets the fake->real swap; without one
/// this is a plain bidirectional copy.
async fn relay_x11(
    channel_stream: russh::ChannelStream<client::Msg>,
    x_stream: Box<dyn AsyncReadWriteUnpin>,
    target: X11Target,
) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let (Some(fake), Some(real)) = (
        hex_decode(&target.fake_cookie),
        target.real_cookie.as_deref().and_then(hex_decode),
    ) else {
        let mut channel_stream = channel_stream;
        let mut x_stream = x_stream;
        let _ = tokio::io::copy_bidirectional(&mut channel_stream, &mut x_stream).await;
        return;
    };
    let (mut channel_read, mut channel_write) = tokio::io::split(channel_stream);
    let (mut x_read, mut x_write) = tokio::io::split(x_stream);
    let to_channel = tokio::spawn(async move {
        let _ = tokio::io::copy(&mut x_read, &mut channel_write).await;
        let _ = channel_write.shutdown().await;
    });
    // Buffer until the setup packet is complete (or EOF / cap), swap,
    // then stream the rest.
    let mut buffer: Vec<u8> = Vec::new();
    let mut chunk = [0u8; 4096];
    loop {
        match swap_x11_cookie(&buffer, &fake, &real) {
            Some(swapped) => {
                if x_write.write_all(&swapped).await.is_err() {
                    break;
                }
                let _ = tokio::io::copy(&mut channel_read, &mut x_write).await;
                break;
            }
            None => {
                if buffer.len() > 64 * 1024 {
                    // Not a plausible setup packet; pass through.
                    if x_write.write_all(&buffer).await.is_err() {
                        break;
                    }
                    let _ = tokio::io::copy(&mut channel_read, &mut x_write).await;
                    break;
                }
                match channel_read.read(&mut chunk).await {
                    Ok(0) => {
                        let _ = x_write.write_all(&buffer).await;
                        break;
                    }
                    Ok(n) => buffer.extend_from_slice(&chunk[..n]),
                    Err(_) => break,
                }
            }
        }
    }
    let _ = x_write.shutdown().await;
    to_channel.abort();
}

/// X11 forwarding (批六): install the target, then send x11-req on
/// the main shell channel and block until the server replies (same
/// pending-reply correlation as agent forwarding). The fake cookie
/// is generated here; `auth_cookie` is the real local cookie (hex,
/// 16 bytes) or "" for no swap. `display` "" = $DISPLAY. Blocks the
/// calling thread; must not be called from a tokio worker.
fn request_x11(
    session_id: i64,
    single_connection: bool,
    display: &str,
    auth_cookie: &str,
) -> Result<(), String> {
    let session = get_session(session_id)
        .ok_or_else(|| format!("russh session {session_id} not found (closed?)"))?;
    let (display_host, display_number, screen) = parse_display(display)?;
    let real_cookie = if auth_cookie.is_empty() {
        None
    } else {
        match hex_decode(auth_cookie) {
            Some(bytes) if bytes.len() == 16 => Some(auth_cookie.to_ascii_lowercase()),
            _ => {
                return Err(
                    "russh X11 forwarding: auth cookie must be 32 hex characters (16 bytes)"
                        .into(),
                );
            }
        }
    };
    let mut fake_bytes = [0u8; 16];
    {
        use rand::Rng;
        rand::rng().fill_bytes(&mut fake_bytes);
    }
    let target = X11Target {
        display_host,
        display_number,
        fake_cookie: hex_encode(&fake_bytes),
        real_cookie,
        single_connection,
    };
    // Install first so a server opening an x11 channel immediately
    // after accepting finds the target; cleared again on rejection.
    *session.x11.lock().unwrap() = Some(target.clone());
    let result = session.runtime.block_on(async {
        let _guard = session.main_request_lock.lock().await;
        let (tx, rx) = oneshot::channel::<bool>();
        session.main_pending.lock().await.push_back(tx);
        if let Err(e) = session
            .main_writer
            .request_x11(
                true,
                single_connection,
                "MIT-MAGIC-COOKIE-1",
                target.fake_cookie.clone(),
                screen,
            )
            .await
        {
            session.main_pending.lock().await.pop_back();
            return Err(format!("russh X11 forwarding request send failed: {e}"));
        }
        match tokio::time::timeout(CHANNEL_REQUEST_TIMEOUT, rx).await {
            Ok(Ok(true)) => Ok(()),
            Ok(Ok(false)) => Err("russh X11 forwarding request rejected by server".into()),
            Ok(Err(_)) => Err(
                "russh X11 forwarding request failed: channel closed before reply".into(),
            ),
            Err(_) => {
                session.main_pending.lock().await.pop_front();
                Err("russh X11 forwarding request timed out waiting for server reply".into())
            }
        }
    });
    if result.is_err() {
        *session.x11.lock().unwrap() = None;
    }
    result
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
    /// Ordered bounded write queue (shared WriterQueue with the main
    /// shell channel): data / resize / eof in call order, close on a
    /// side channel.
    queue: WriterQueue,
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
                Some(ChannelMsg::ExtendedData { data, ext }) => callbacks.on_data(&data, ext == 1),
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
    let queue = spawn_writer_queue(&session.runtime, writer.clone());
    let state = Arc::new(ChannelState {
        session_id,
        writer,
        pending,
        request_lock: tokio::sync::Mutex::new(()),
        queue,
        callbacks,
        closed_fired,
        reader_abort: Mutex::new(Some(reader_abort)),
    });
    let id = NEXT_ID.fetch_add(1, Ordering::SeqCst);
    channels().lock().unwrap().insert(id, state);
    Ok(id)
}

enum ChannelRequest {
    Pty {
        term: String,
        columns: u32,
        rows: u32,
        width_px: u32,
        height_px: u32,
    },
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

    async fn send(
        &self,
        writer: &russh::ChannelWriteHalf<client::Msg>,
    ) -> Result<(), russh::Error> {
        match self {
            ChannelRequest::Pty {
                term,
                columns,
                rows,
                width_px,
                height_px,
            } => {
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
        channel.queue.send(ChannelWriteMsg::Data(bytes));
    }
}

fn channel_resize(channel_id: i64, columns: i32, rows: i32, width_px: i32, height_px: i32) {
    if let Some(channel) = get_channel(channel_id) {
        channel.queue.send(ChannelWriteMsg::Resize(
            columns.max(1) as u32,
            rows.max(1) as u32,
            width_px.max(0) as u32,
            height_px.max(0) as u32,
        ));
    }
}

fn channel_eof(channel_id: i64) {
    if let Some(channel) = get_channel(channel_id) {
        channel.queue.send(ChannelWriteMsg::Eof);
    }
}

fn channel_close(channel_id: i64) {
    let Some(channel) = channels().lock().unwrap().remove(&channel_id) else {
        return;
    };
    channel.queue.close(None);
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

// ---------------------------------------------------------------------------
// Forwarding (批三): local / remote / dynamic SOCKS5
//
// Local + dynamic: a local TCP listener; each accepted connection opens
// a direct-tcpip channel on the final hop and relays with
// copy_bidirectional (SSH window + TCP backpressure, bounded buffers).
// Remote: tcpip-forward global request; server-opened forwarded-tcpip
// channels are matched to routes in the Handler and relayed to the
// local dest. Closing a forward stops new connections (listener abort
// / route removal + cancel-tcpip-forward); in-flight relays finish on
// their own. SOCKS5 is hand-written: TCP CONNECT with IPv4/domain/IPv6
// targets, no-auth only; BIND and UDP ASSOCIATE are refused REP=7
// (command not supported), documented in the Kotlin capability notes.
// ---------------------------------------------------------------------------

enum ForwardKind {
    /// Local listener task (local + dynamic share the shape).
    Listener(tokio::task::AbortHandle),
    /// Remote: bind address as requested (for cancel-tcpip-forward).
    Remote { bind_address: String },
    /// Unix local (批六): listener task + socket file we created
    /// (removed on close; never an existing file -- bind fails
    /// first if the path is taken).
    UnixLocal {
        abort: tokio::task::AbortHandle,
        socket_path: String,
    },
    /// Unix remote (批六): remote socket path (for
    /// cancel-streamlocal-forward + route removal).
    UnixRemote { remote_path: String },
}

struct ForwardState {
    session_id: i64,
    bound_port: u32,
    kind: ForwardKind,
}

fn forwards() -> &'static Mutex<HashMap<i64, Arc<ForwardState>>> {
    static FORWARDS: OnceLock<Mutex<HashMap<i64, Arc<ForwardState>>>> = OnceLock::new();
    FORWARDS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn register_forward(session_id: i64, bound_port: u32, kind: ForwardKind) -> i64 {
    let id = NEXT_ID.fetch_add(1, Ordering::SeqCst);
    forwards().lock().unwrap().insert(
        id,
        Arc::new(ForwardState {
            session_id,
            bound_port,
            kind,
        }),
    );
    id
}

/// Stop every forward belonging to a session (session close path).
fn stop_session_forwards(session_id: i64) {
    let mut table = forwards().lock().unwrap();
    let ids: Vec<i64> = table
        .iter()
        .filter(|(_, forward)| forward.session_id == session_id)
        .map(|(id, _)| *id)
        .collect();
    for id in ids {
        if let Some(forward) = table.remove(&id) {
            match &forward.kind {
                ForwardKind::Listener(abort) => abort.abort(),
                ForwardKind::UnixLocal { abort, socket_path } => {
                    abort.abort();
                    let _ = std::fs::remove_file(socket_path);
                }
                _ => {}
            }
        }
    }
}

fn forward_close(forward_id: i64) {
    let Some(forward) = forwards().lock().unwrap().remove(&forward_id) else {
        return;
    };
    match &forward.kind {
        ForwardKind::Listener(abort) => abort.abort(),
        ForwardKind::UnixLocal { abort, socket_path } => {
            abort.abort();
            let _ = std::fs::remove_file(socket_path);
        }
        ForwardKind::UnixRemote { remote_path } => {
            if let Some(session) = get_session(forward.session_id) {
                session
                    .streamlocal_routes
                    .lock()
                    .unwrap()
                    .retain(|route| route.remote_path != *remote_path);
                let handle = session.handle.clone();
                let remote_path = remote_path.clone();
                session.runtime.spawn(async move {
                    let _ = tokio::time::timeout(
                        CHANNEL_REQUEST_TIMEOUT,
                        handle.cancel_streamlocal_forward(remote_path),
                    )
                    .await;
                });
            }
        }
        ForwardKind::Remote { bind_address } => {
            if let Some(session) = get_session(forward.session_id) {
                // Remove the route first so new forwarded channels are
                // rejected even before the server processes the cancel.
                session
                    .remote_routes
                    .lock()
                    .unwrap()
                    .retain(|route| route.bound_port != forward.bound_port);
                let handle = session.handle.clone();
                let bind_address = bind_address.clone();
                let bound_port = forward.bound_port;
                session.runtime.spawn(async move {
                    let _ = tokio::time::timeout(
                        CHANNEL_REQUEST_TIMEOUT,
                        handle.cancel_tcpip_forward(bind_address, bound_port),
                    )
                    .await;
                });
            }
        }
    }
}

fn validate_forward_ports(bind_port: i32, dest_port: i32) -> Result<(u16, u16), String> {
    if !(0..=65535).contains(&bind_port) {
        return Err(format!("russh forward bind port out of range: {bind_port}"));
    }
    if !(1..=65535).contains(&dest_port) {
        return Err(format!("russh forward dest port out of range: {dest_port}"));
    }
    Ok((bind_port as u16, dest_port as u16))
}

/// Relay one accepted local connection to a direct-tcpip channel.
async fn relay_to_direct_tcpip(
    handle: Arc<client::Handle<Handler>>,
    mut stream: tokio::net::TcpStream,
    dest_host: String,
    dest_port: u16,
    originator: std::net::SocketAddr,
) {
    match handle
        .channel_open_direct_tcpip(
            dest_host.clone(),
            dest_port as u32,
            originator.ip().to_string(),
            originator.port() as u32,
        )
        .await
    {
        Ok(channel) => {
            let mut channel_stream = channel.into_stream();
            let _ = tokio::io::copy_bidirectional(&mut stream, &mut channel_stream).await;
        }
        Err(e) => {
            eprintln!("russh-ffi: direct-tcpip to {dest_host}:{dest_port} failed: {e}");
        }
    }
}

fn forward_local(
    session_id: i64,
    bind_address: &str,
    bind_port: i32,
    dest_host: &str,
    dest_port: i32,
) -> Result<(i64, u32), String> {
    let (bind_port, dest_port) = validate_forward_ports(bind_port, dest_port)?;
    if dest_host.is_empty() {
        return Err("russh local forward dest host is empty".into());
    }
    let session = get_session(session_id)
        .ok_or_else(|| format!("russh session {session_id} not found (closed?)"))?;
    // Empty bind address = loopback only (interface default is
    // 127.0.0.1; never silently listen on all interfaces).
    let bind_address = if bind_address.is_empty() {
        "127.0.0.1"
    } else {
        bind_address
    };
    let listener = session
        .runtime
        .block_on(tokio::net::TcpListener::bind((bind_address, bind_port)))
        .map_err(|e| format!("russh local forward bind {bind_address}:{bind_port} failed: {e}"))?;
    let bound_port = listener
        .local_addr()
        .map_err(|e| format!("russh local forward local_addr failed: {e}"))?
        .port() as u32;
    let handle = session.handle.clone();
    let dest_host = dest_host.to_string();
    let task = session.runtime.spawn(async move {
        loop {
            match listener.accept().await {
                Ok((stream, originator)) => {
                    tokio::spawn(relay_to_direct_tcpip(
                        handle.clone(),
                        stream,
                        dest_host.clone(),
                        dest_port,
                        originator,
                    ));
                }
                Err(e) => {
                    eprintln!("russh-ffi: local forward accept failed: {e}");
                    break;
                }
            }
        }
    });
    let id = register_forward(
        session_id,
        bound_port,
        ForwardKind::Listener(task.abort_handle()),
    );
    Ok((id, bound_port))
}

fn forward_remote(
    session_id: i64,
    bind_address: &str,
    bind_port: i32,
    dest_host: &str,
    dest_port: i32,
) -> Result<(i64, u32), String> {
    let (bind_port, dest_port) = validate_forward_ports(bind_port, dest_port)?;
    if dest_host.is_empty() {
        return Err("russh remote forward dest host is empty".into());
    }
    let session = get_session(session_id)
        .ok_or_else(|| format!("russh session {session_id} not found (closed?)"))?;
    if bind_port != 0
        && session
            .remote_routes
            .lock()
            .unwrap()
            .iter()
            .any(|route| route.bound_port == bind_port as u32)
    {
        return Err(format!(
            "russh remote forward port {bind_port} already forwarded on this session"
        ));
    }
    // Insert the route before the request when the port is known, so a
    // forwarded channel arriving immediately after success finds it.
    // Port 0: the server allocates, route inserted with the reply
    // (a connection in that tiny window would be rejected, not
    // misrouted).
    if bind_port != 0 {
        session.remote_routes.lock().unwrap().push(RemoteRoute {
            bind_address: bind_address.to_string(),
            bound_port: bind_port as u32,
            dest_host: dest_host.to_string(),
            dest_port,
        });
    }
    let handle = session.handle.clone();
    let bind_owned = bind_address.to_string();
    let reply = session.runtime.block_on(async move {
        tokio::time::timeout(
            CHANNEL_REQUEST_TIMEOUT,
            handle.tcpip_forward(bind_owned, bind_port as u32),
        )
        .await
    });
    let bound_port = match reply {
        Ok(Ok(allocated)) => {
            if bind_port == 0 {
                allocated
            } else {
                bind_port as u32
            }
        }
        Ok(Err(e)) => {
            session
                .remote_routes
                .lock()
                .unwrap()
                .retain(|route| route.bound_port != bind_port as u32);
            return Err(format!(
                "russh remote forward {bind_address}:{bind_port} rejected by server: {e}"
            ));
        }
        Err(_) => {
            session
                .remote_routes
                .lock()
                .unwrap()
                .retain(|route| route.bound_port != bind_port as u32);
            return Err(format!(
                "russh remote forward {bind_address}:{bind_port} timed out waiting for server reply"
            ));
        }
    };
    if bind_port == 0 {
        session.remote_routes.lock().unwrap().push(RemoteRoute {
            bind_address: bind_address.to_string(),
            bound_port,
            dest_host: dest_host.to_string(),
            dest_port,
        });
    }
    let id = register_forward(
        session_id,
        bound_port,
        ForwardKind::Remote {
            bind_address: bind_address.to_string(),
        },
    );
    Ok((id, bound_port))
}

// --- SOCKS5 (dynamic forwarding): CONNECT only, no-auth ---

/// SOCKS5 reply codes used here (RFC 1928 REP field).
mod socks_rep {
    pub const SUCCESS: u8 = 0x00;
    pub const HOST_UNREACHABLE: u8 = 0x04;
    pub const CONNECTION_REFUSED: u8 = 0x05;
    pub const COMMAND_NOT_SUPPORTED: u8 = 0x07;
    pub const ADDRESS_TYPE_NOT_SUPPORTED: u8 = 0x08;
}

async fn socks5_reply<S>(stream: &mut S, rep: u8)
where
    S: tokio::io::AsyncWrite + Unpin,
{
    use tokio::io::AsyncWriteExt;
    // VER, REP, RSV, ATYP=IPv4, BND.ADDR=0.0.0.0, BND.PORT=0.
    let _ = stream
        .write_all(&[0x05, rep, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
        .await;
    let _ = stream.flush().await;
}

/// SOCKS5 greeting + CONNECT request. On success returns the target;
/// the caller opens direct-tcpip, then replies SUCCESS (or an error
/// REP) itself. Errors here carry the REP to send (0 = just close,
/// e.g. malformed greeting / no acceptable method already replied).
async fn socks5_handshake<S>(stream: &mut S) -> Result<(String, u16), (u8, String)>
where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
{
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let mut greeting = [0u8; 2];
    stream
        .read_exact(&mut greeting)
        .await
        .map_err(|e| (0, format!("socks5 greeting read failed: {e}")))?;
    if greeting[0] != 0x05 {
        return Err((0, format!("socks5 bad version {}", greeting[0])));
    }
    let mut methods = vec![0u8; greeting[1] as usize];
    stream
        .read_exact(&mut methods)
        .await
        .map_err(|e| (0, format!("socks5 methods read failed: {e}")))?;
    if !methods.contains(&0x00) {
        // No acceptable methods (we only offer no-auth).
        let _ = stream.write_all(&[0x05, 0xFF]).await;
        let _ = stream.flush().await;
        return Err((0, "socks5 no no-auth method offered".into()));
    }
    stream
        .write_all(&[0x05, 0x00])
        .await
        .map_err(|e| (0, format!("socks5 method reply failed: {e}")))?;
    stream
        .flush()
        .await
        .map_err(|e| (0, format!("socks5 method reply flush failed: {e}")))?;

    let mut header = [0u8; 4];
    stream
        .read_exact(&mut header)
        .await
        .map_err(|e| (0, format!("socks5 request read failed: {e}")))?;
    if header[0] != 0x05 {
        return Err((0, format!("socks5 bad request version {}", header[0])));
    }
    // Parse (consume) the full address+port even for unsupported
    // commands before replying: closing a socket with unread request
    // bytes sends RST and can discard the REP reply (seen on Windows).
    let host = match header[3] {
        0x01 => {
            let mut addr = [0u8; 4];
            stream
                .read_exact(&mut addr)
                .await
                .map_err(|e| (0, format!("socks5 ipv4 read failed: {e}")))?;
            std::net::Ipv4Addr::from(addr).to_string()
        }
        0x03 => {
            let mut len = [0u8; 1];
            stream
                .read_exact(&mut len)
                .await
                .map_err(|e| (0, format!("socks5 domain len read failed: {e}")))?;
            let mut name = vec![0u8; len[0] as usize];
            stream
                .read_exact(&mut name)
                .await
                .map_err(|e| (0, format!("socks5 domain read failed: {e}")))?;
            // Domain is passed to direct-tcpip as-is; the SSH server
            // resolves it (no local DNS leak / split-horizon surprise).
            String::from_utf8(name).map_err(|_| {
                (
                    socks_rep::HOST_UNREACHABLE,
                    "socks5 domain not utf-8".into(),
                )
            })?
        }
        0x04 => {
            let mut addr = [0u8; 16];
            stream
                .read_exact(&mut addr)
                .await
                .map_err(|e| (0, format!("socks5 ipv6 read failed: {e}")))?;
            std::net::Ipv6Addr::from(addr).to_string()
        }
        atyp => {
            return Err((
                socks_rep::ADDRESS_TYPE_NOT_SUPPORTED,
                format!("socks5 address type {atyp} not supported"),
            ));
        }
    };
    let mut port_bytes = [0u8; 2];
    stream
        .read_exact(&mut port_bytes)
        .await
        .map_err(|e| (0, format!("socks5 port read failed: {e}")))?;
    if header[1] != 0x01 {
        // BIND (0x02) / UDP ASSOCIATE (0x03) not implemented.
        return Err((
            socks_rep::COMMAND_NOT_SUPPORTED,
            format!("socks5 command {} not supported (CONNECT only)", header[1]),
        ));
    }
    Ok((host, u16::from_be_bytes(port_bytes)))
}

async fn relay_socks5(
    handle: Arc<client::Handle<Handler>>,
    mut stream: tokio::net::TcpStream,
    originator: std::net::SocketAddr,
) {
    let handshake =
        tokio::time::timeout(Duration::from_secs(30), socks5_handshake(&mut stream)).await;
    let (dest_host, dest_port) = match handshake {
        Ok(Ok(target)) => target,
        Ok(Err((rep, message))) => {
            eprintln!("russh-ffi: {message}");
            if rep != 0 {
                socks5_reply(&mut stream, rep).await;
            }
            return;
        }
        Err(_) => {
            eprintln!("russh-ffi: socks5 handshake timed out");
            return;
        }
    };
    match handle
        .channel_open_direct_tcpip(
            dest_host.clone(),
            dest_port as u32,
            originator.ip().to_string(),
            originator.port() as u32,
        )
        .await
    {
        Ok(channel) => {
            socks5_reply(&mut stream, socks_rep::SUCCESS).await;
            let mut channel_stream = channel.into_stream();
            let _ = tokio::io::copy_bidirectional(&mut stream, &mut channel_stream).await;
        }
        Err(e) => {
            eprintln!("russh-ffi: socks5 direct-tcpip to {dest_host}:{dest_port} failed: {e}");
            socks5_reply(&mut stream, socks_rep::CONNECTION_REFUSED).await;
        }
    }
}

fn forward_dynamic(
    session_id: i64,
    bind_address: &str,
    bind_port: i32,
) -> Result<(i64, u32), String> {
    let (bind_port, _) = validate_forward_ports(bind_port, 1)?;
    let session = get_session(session_id)
        .ok_or_else(|| format!("russh session {session_id} not found (closed?)"))?;
    let bind_address = if bind_address.is_empty() {
        "127.0.0.1"
    } else {
        bind_address
    };
    let listener = session
        .runtime
        .block_on(tokio::net::TcpListener::bind((bind_address, bind_port)))
        .map_err(|e| {
            format!("russh dynamic forward bind {bind_address}:{bind_port} failed: {e}")
        })?;
    let bound_port = listener
        .local_addr()
        .map_err(|e| format!("russh dynamic forward local_addr failed: {e}"))?
        .port() as u32;
    let handle = session.handle.clone();
    let task = session.runtime.spawn(async move {
        loop {
            match listener.accept().await {
                Ok((stream, originator)) => {
                    tokio::spawn(relay_socks5(handle.clone(), stream, originator));
                }
                Err(e) => {
                    eprintln!("russh-ffi: dynamic forward accept failed: {e}");
                    break;
                }
            }
        }
    });
    let id = register_forward(
        session_id,
        bound_port,
        ForwardKind::Listener(task.abort_handle()),
    );
    Ok((id, bound_port))
}

/// Validate a Unix socket path for forwarding (批六): filesystem
/// path only (abstract sockets are not supported), length capped by
/// sockaddr_un (108 bytes incl. NUL on Linux, 104 on macOS/BSD).
fn validate_unix_socket_path(path: &str, role: &str) -> Result<(), String> {
    if path.is_empty() {
        return Err(format!("russh unix forward {role} socket path is empty"));
    }
    if path.starts_with('@') {
        return Err(format!(
            "russh unix forward {role} abstract socket path {path:?} is not supported (filesystem path only)"
        ));
    }
    if path.len() >= 104 {
        return Err(format!(
            "russh unix forward {role} socket path too long ({} >= 104): {path:?}",
            path.len()
        ));
    }
    Ok(())
}

/// Local Unix socket forwarding (批六): listen on `local_path`,
/// relay each connection to a direct-streamlocal channel for
/// `remote_path`. Bound port is 0 (no port); the Kotlin handle
/// carries the paths. Unix only.
fn forward_unix_local(
    session_id: i64,
    local_path: &str,
    remote_path: &str,
) -> Result<(i64, u32), String> {
    validate_unix_socket_path(local_path, "local")?;
    validate_unix_socket_path(remote_path, "remote")?;
    let session = get_session(session_id)
        .ok_or_else(|| format!("russh session {session_id} not found (closed?)"))?;
    #[cfg(unix)]
    {
        // Bind fails if the path exists: never unlink someone
        // else's socket to steal the path.
        let listener = session
            .runtime
            .block_on(async { tokio::net::UnixListener::bind(local_path) })
            .map_err(|e| format!("russh unix local forward bind {local_path} failed: {e}"))?;
        let handle = session.handle.clone();
        let remote_path_owned = remote_path.to_string();
        let task = session.runtime.spawn(async move {
            loop {
                match listener.accept().await {
                    Ok((mut stream, _addr)) => {
                        let handle = handle.clone();
                        let remote_path = remote_path_owned.clone();
                        tokio::spawn(async move {
                            match handle.channel_open_direct_streamlocal(remote_path.clone()).await {
                                Ok(channel) => {
                                    let mut channel_stream = channel.into_stream();
                                    let _ = tokio::io::copy_bidirectional(
                                        &mut stream,
                                        &mut channel_stream,
                                    )
                                    .await;
                                }
                                Err(e) => {
                                    eprintln!(
                                        "russh-ffi: direct-streamlocal to {remote_path} failed: {e}"
                                    );
                                }
                            }
                        });
                    }
                    Err(e) => {
                        eprintln!("russh-ffi: unix local forward accept failed: {e}");
                        break;
                    }
                }
            }
        });
        let id = register_forward(
            session_id,
            0,
            ForwardKind::UnixLocal {
                abort: task.abort_handle(),
                socket_path: local_path.to_string(),
            },
        );
        Ok((id, 0))
    }
    #[cfg(not(unix))]
    {
        let _ = session;
        Err("russh unix socket forwarding is not supported on Windows (no UDS relay)".into())
    }
}

/// Remote Unix socket forwarding (批六): streamlocal-forward
/// request for `remote_path`; forwarded-streamlocal channels relay
/// to the local Unix socket at `local_path` (Handler route table).
/// Unix only (the local dest needs UDS connect).
fn forward_unix_remote(
    session_id: i64,
    remote_path: &str,
    local_path: &str,
) -> Result<(i64, u32), String> {
    validate_unix_socket_path(remote_path, "remote")?;
    validate_unix_socket_path(local_path, "local")?;
    let session = get_session(session_id)
        .ok_or_else(|| format!("russh session {session_id} not found (closed?)"))?;
    #[cfg(unix)]
    {
        if session
            .streamlocal_routes
            .lock()
            .unwrap()
            .iter()
            .any(|route| route.remote_path == remote_path)
        {
            return Err(format!(
                "russh unix remote forward {remote_path} already forwarded on this session"
            ));
        }
        // Route first, so a forwarded channel arriving immediately
        // after success finds it; removed again on rejection.
        session.streamlocal_routes.lock().unwrap().push(StreamLocalRoute {
            remote_path: remote_path.to_string(),
            local_path: local_path.to_string(),
        });
        let handle = session.handle.clone();
        let remote_owned = remote_path.to_string();
        let reply = session.runtime.block_on(async move {
            tokio::time::timeout(
                CHANNEL_REQUEST_TIMEOUT,
                handle.streamlocal_forward(remote_owned),
            )
            .await
        });
        match reply {
            Ok(Ok(())) => {}
            Ok(Err(e)) => {
                session
                    .streamlocal_routes
                    .lock()
                    .unwrap()
                    .retain(|route| route.remote_path != remote_path);
                return Err(format!(
                    "russh unix remote forward {remote_path} rejected by server: {e}"
                ));
            }
            Err(_) => {
                session
                    .streamlocal_routes
                    .lock()
                    .unwrap()
                    .retain(|route| route.remote_path != remote_path);
                return Err(format!(
                    "russh unix remote forward {remote_path} timed out waiting for server reply"
                ));
            }
        }
        let id = register_forward(
            session_id,
            0,
            ForwardKind::UnixRemote {
                remote_path: remote_path.to_string(),
            },
        );
        Ok((id, 0))
    }
    #[cfg(not(unix))]
    {
        let _ = session;
        Err("russh unix socket forwarding is not supported on Windows (no UDS relay)".into())
    }
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_write(
    env: JNIEnv,
    _this: JObject,
    handle: jlong,
    data: JByteArray,
) {
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return;
    };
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
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return;
    };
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
// SFTP (批五): russh-sftp RawSftpSession behind a 3-entry ffi surface
// ---------------------------------------------------------------------------
//
// Selection (docs/SFTP.md): russh-sftp 4.0 RawSftpSession maps 1:1
// onto the cbssh sshlib SftpClient shape (handle + offset read/write,
// optional attrs, status codes), is russh-version-decoupled (russh
// is only its dev-dependency, so it coexists with the cybernhl fork
// rev), and its server Handler doubles as the smoke-server SFTP
// subsystem. Hand-writing the SFTPv3 wire protocol would duplicate
// ~2k lines of packet framing/pipelining for no interface gain.
//
// ffi surface is deliberately 3 entries (open / request / close):
// the 18 ops travel in the binary codec documented in Kotlin
// RusshSftpCodec, so JNI and C ABI cannot drift apart per-op.
// Errors carry a machine-readable prefix for Kotlin SftpResult
// classification: "SFTP_STATUS\t<code>\t<message>" for server
// status replies, "SFTP_PROTOCOL\t<message>" for malformed packets,
// "SFTP_IO\t<message>" for transport/timeout failures.

use russh_sftp::client::{error::Error as SftpError, RawSftpSession};
use russh_sftp::protocol::{FileAttributes, OpenFlags, StatusCode};

struct SftpState {
    session_id: i64,
    raw: Arc<RawSftpSession>,
}

fn sftp_sessions() -> &'static Mutex<HashMap<i64, Arc<SftpState>>> {
    static SFTP_SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<SftpState>>>> = OnceLock::new();
    SFTP_SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn get_sftp(sftp_id: i64) -> Option<Arc<SftpState>> {
    sftp_sessions().lock().unwrap().get(&sftp_id).cloned()
}

/// Close every SFTP session belonging to an SSH session (session_close).
fn stop_session_sftp(session_id: i64) {
    let removed: Vec<Arc<SftpState>> = {
        let mut map = sftp_sessions().lock().unwrap();
        let ids: Vec<i64> = map
            .iter()
            .filter(|(_, state)| state.session_id == session_id)
            .map(|(id, _)| *id)
            .collect();
        ids.into_iter().filter_map(|id| map.remove(&id)).collect()
    };
    for state in removed {
        let _ = state.raw.close_session();
    }
}

fn sftp_error_string(error: &SftpError) -> String {
    match error {
        SftpError::Status(status) => format!(
            "SFTP_STATUS\t{}\t{}",
            status.status_code as u32, status.error_message
        ),
        SftpError::UnexpectedPacket => {
            "SFTP_PROTOCOL\tunexpected SFTP packet from server".into()
        }
        SftpError::UnexpectedBehavior(message) => {
            format!("SFTP_PROTOCOL\t{message}")
        }
        SftpError::Timeout => "SFTP_IO\tSFTP request timed out".into(),
        SftpError::Limited(message) => format!("SFTP_IO\tSFTP limit exceeded: {message}"),
        SftpError::IO(message) => format!("SFTP_IO\t{message}"),
    }
}

/// Open an SFTP session: new session channel, subsystem "sftp"
/// request (waits for the server reply; rejection is an error, never
/// fake success), then SFTP INIT negotiation. Blocks the calling
/// thread; must not be called from a tokio worker of this session.
fn open_sftp(session_id: i64) -> Result<(i64, u32), String> {
    let session = get_session(session_id)
        .ok_or_else(|| format!("SFTP_IO\trussh session {session_id} not found (closed?)"))?;
    let (raw, version) = session.runtime.block_on(async {
        let mut channel = session
            .handle
            .channel_open_session()
            .await
            .map_err(|e| format!("SFTP_IO\trussh SFTP channel open failed: {e}"))?;
        channel
            .request_subsystem(true, "sftp")
            .await
            .map_err(|e| format!("SFTP_IO\trussh SFTP subsystem request failed: {e}"))?;
        // Wait for the subsystem reply before handing the channel to
        // the SFTP stream, so a rejection is reported here instead
        // of as a protocol error on INIT.
        let deadline = tokio::time::Instant::now() + CHANNEL_REQUEST_TIMEOUT;
        loop {
            match tokio::time::timeout_at(deadline, channel.wait()).await {
                Ok(Some(ChannelMsg::Success)) => break,
                Ok(Some(ChannelMsg::Failure)) => {
                    return Err(
                        "SFTP_IO\tserver rejected the sftp subsystem request".into()
                    );
                }
                Ok(Some(ChannelMsg::Eof)) | Ok(Some(ChannelMsg::Close)) | Ok(None) => {
                    return Err(
                        "SFTP_IO\tchannel closed before sftp subsystem reply".into()
                    );
                }
                Ok(Some(_)) => continue,
                Err(_) => {
                    return Err(
                        "SFTP_IO\ttimed out waiting for sftp subsystem reply".into()
                    );
                }
            }
        }
        let raw = RawSftpSession::new(channel.into_stream());
        raw.set_timeout(30);
        let version = raw
            .init()
            .await
            .map_err(|e| sftp_error_string(&e))?;
        Ok::<_, String>((raw, version.version))
    })?;
    let state = Arc::new(SftpState {
        session_id,
        raw: Arc::new(raw),
    });
    let id = NEXT_ID.fetch_add(1, Ordering::SeqCst);
    sftp_sessions().lock().unwrap().insert(id, state);
    Ok((id, version))
}

fn sftp_close(sftp_id: i64) {
    if let Some(state) = sftp_sessions().lock().unwrap().remove(&sftp_id) {
        let _ = state.raw.close_session();
    }
}

// Codec reader/writer mirroring Kotlin RusshSftpCodec (big-endian).
struct SftpReader<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> SftpReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0 }
    }

    fn take(&mut self, count: usize) -> Result<&'a [u8], String> {
        let end = self
            .pos
            .checked_add(count)
            .filter(|end| *end <= self.data.len())
            .ok_or_else(|| "SFTP_PROTOCOL\ttruncated SFTP ffi request".to_string())?;
        let slice = &self.data[self.pos..end];
        self.pos = end;
        Ok(slice)
    }

    fn u8(&mut self) -> Result<u8, String> {
        Ok(self.take(1)?[0])
    }

    fn u32(&mut self) -> Result<u32, String> {
        Ok(u32::from_be_bytes(self.take(4)?.try_into().unwrap()))
    }

    fn i64(&mut self) -> Result<i64, String> {
        Ok(i64::from_be_bytes(self.take(8)?.try_into().unwrap()))
    }

    fn bytes(&mut self) -> Result<Vec<u8>, String> {
        let length = self.u32()? as usize;
        Ok(self.take(length)?.to_vec())
    }

    fn string(&mut self) -> Result<String, String> {
        String::from_utf8(self.bytes()?)
            .map_err(|_| "SFTP_PROTOCOL\tSFTP ffi request string is not UTF-8".into())
    }

    fn attrs(&mut self) -> Result<FileAttributes, String> {
        let mask = self.u8()?;
        let mut attrs = FileAttributes::default();
        if mask & 1 != 0 {
            attrs.size = Some(self.i64()? as u64);
        }
        if mask & 2 != 0 {
            attrs.uid = Some(self.u32()?);
        }
        if mask & 4 != 0 {
            attrs.gid = Some(self.u32()?);
        }
        if mask & 8 != 0 {
            attrs.permissions = Some(self.u32()?);
        }
        if mask & 16 != 0 {
            attrs.atime = Some(self.u32()?);
        }
        if mask & 32 != 0 {
            attrs.mtime = Some(self.u32()?);
        }
        Ok(attrs)
    }
}

fn sftp_write_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_be_bytes());
}

fn sftp_write_bytes(out: &mut Vec<u8>, bytes: &[u8]) {
    sftp_write_u32(out, bytes.len() as u32);
    out.extend_from_slice(bytes);
}

fn sftp_write_attrs(out: &mut Vec<u8>, attrs: &FileAttributes) {
    let mut mask = 0u8;
    if attrs.size.is_some() {
        mask |= 1;
    }
    if attrs.uid.is_some() {
        mask |= 2;
    }
    if attrs.gid.is_some() {
        mask |= 4;
    }
    if attrs.permissions.is_some() {
        mask |= 8;
    }
    if attrs.atime.is_some() {
        mask |= 16;
    }
    if attrs.mtime.is_some() {
        mask |= 32;
    }
    out.push(mask);
    if let Some(size) = attrs.size {
        out.extend_from_slice(&(size as i64).to_be_bytes());
    }
    for value in [attrs.uid, attrs.gid, attrs.permissions, attrs.atime, attrs.mtime] {
        if let Some(value) = value {
            sftp_write_u32(out, value);
        }
    }
}

/// Execute one codec-encoded SFTP op and return the codec-encoded
/// response payload. Blocks the calling thread on the session
/// runtime; concurrent calls pipeline via SFTP request ids.
fn sftp_request(sftp_id: i64, request: &[u8]) -> Result<Vec<u8>, String> {
    let state = get_sftp(sftp_id)
        .ok_or_else(|| format!("SFTP_IO\trussh SFTP session {sftp_id} not found (closed?)"))?;
    let session = get_session(state.session_id).ok_or_else(|| {
        format!(
            "SFTP_IO\trussh session {} not found (closed?)",
            state.session_id
        )
    })?;
    let mut reader = SftpReader::new(request);
    let op = reader.u8()?;
    let raw = state.raw.clone();
    session.runtime.block_on(async move {
        let mut out: Vec<u8> = Vec::new();
        match op {
            // open: path, flags, attrs -> handle
            1 => {
                let path = reader.string()?;
                let flags = OpenFlags::from_bits_truncate(reader.u32()?);
                let attrs = reader.attrs()?;
                let handle = raw
                    .open(path, flags, attrs)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
                sftp_write_bytes(&mut out, handle.handle.as_ref());
            }
            // close handle
            2 => {
                let handle = reader.bytes()?;
                raw.close(handle)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
            }
            // read: handle, offset, len -> 0+data | 1 (EOF)
            3 => {
                let handle = reader.bytes()?;
                let offset = reader.i64()?;
                let length = reader.u32()?;
                if offset < 0 {
                    return Err("SFTP_PROTOCOL\tnegative SFTP read offset".into());
                }
                match raw.read(handle, offset as u64, length).await {
                    Ok(data) => {
                        out.push(0);
                        sftp_write_bytes(&mut out, &data.data);
                    }
                    Err(SftpError::Status(status))
                        if status.status_code == StatusCode::Eof =>
                    {
                        out.push(1);
                    }
                    Err(e) => return Err(sftp_error_string(&e)),
                }
            }
            // write: handle, offset, data
            4 => {
                let handle = reader.bytes()?;
                let offset = reader.i64()?;
                let data = reader.bytes()?;
                if offset < 0 {
                    return Err("SFTP_PROTOCOL\tnegative SFTP write offset".into());
                }
                raw.write(handle, offset as u64, data)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
            }
            // stat / lstat: path -> attrs
            5 | 6 => {
                let path = reader.string()?;
                let attrs = if op == 5 {
                    raw.stat(path).await
                } else {
                    raw.lstat(path).await
                }
                .map_err(|e| sftp_error_string(&e))?;
                sftp_write_attrs(&mut out, &attrs.attrs);
            }
            // fstat: handle -> attrs
            7 => {
                let handle = reader.bytes()?;
                let attrs = raw
                    .fstat(handle)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
                sftp_write_attrs(&mut out, &attrs.attrs);
            }
            // setstat: path, attrs
            8 => {
                let path = reader.string()?;
                let attrs = reader.attrs()?;
                raw.setstat(path, attrs)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
            }
            // fsetstat: handle, attrs
            9 => {
                let handle = reader.bytes()?;
                let attrs = reader.attrs()?;
                raw.fsetstat(handle, attrs)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
            }
            // opendir: path -> handle
            10 => {
                let path = reader.string()?;
                let handle = raw
                    .opendir(path)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
                sftp_write_bytes(&mut out, handle.handle.as_ref());
            }
            // readdir: handle -> 0+entries | 1 (EOF)
            11 => {
                let handle = reader.bytes()?;
                match raw.readdir(handle).await {
                    Ok(name) => {
                        out.push(0);
                        sftp_write_u32(&mut out, name.files.len() as u32);
                        for file in &name.files {
                            sftp_write_bytes(&mut out, file.filename.as_bytes());
                            sftp_write_bytes(&mut out, file.longname.as_bytes());
                            sftp_write_attrs(&mut out, &file.attrs);
                        }
                    }
                    Err(SftpError::Status(status))
                        if status.status_code == StatusCode::Eof =>
                    {
                        out.push(1);
                    }
                    Err(e) => return Err(sftp_error_string(&e)),
                }
            }
            // mkdir: path, attrs
            12 => {
                let path = reader.string()?;
                let attrs = reader.attrs()?;
                raw.mkdir(path, attrs)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
            }
            // rmdir / remove: path
            13 | 14 => {
                let path = reader.string()?;
                if op == 13 {
                    raw.rmdir(path).await
                } else {
                    raw.remove(path).await
                }
                .map_err(|e| sftp_error_string(&e))?;
            }
            // rename: old, new
            15 => {
                let old_path = reader.string()?;
                let new_path = reader.string()?;
                raw.rename(old_path, new_path)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
            }
            // realpath / readlink: path -> string
            16 | 17 => {
                let path = reader.string()?;
                let name = if op == 16 {
                    raw.realpath(path).await
                } else {
                    raw.readlink(path).await
                }
                .map_err(|e| sftp_error_string(&e))?;
                let value = name
                    .files
                    .first()
                    .map(|file| file.filename.as_str())
                    .unwrap_or_default();
                sftp_write_bytes(&mut out, value.as_bytes());
            }
            // symlink: target, link (interface order). Wire order
            // must be targetpath,linkpath: OpenSSH sftp-server
            // reversed the spec order and retained it (PROTOCOL
            // doc); russh-sftp fields are named linkpath/targetpath
            // (spec order), so pass target first here to emit the
            // OpenSSH wire order. Verified against real sshd CI.
            18 => {
                let target_path = reader.string()?;
                let link_path = reader.string()?;
                raw.symlink(target_path, link_path)
                    .await
                    .map_err(|e| sftp_error_string(&e))?;
            }
            other => {
                return Err(format!("SFTP_PROTOCOL\tunknown SFTP ffi op {other}"));
            }
        }
        Ok(out)
    })
}

/// Forwarding (批三) JNI: returns long[]{forwardId, boundPort};
/// failures throw RuntimeException (never fake success).
#[cfg(feature = "jni")]
fn jni_forward_result(
    env: &mut JNIEnv,
    result: Result<(i64, u32), String>,
) -> jni::sys::jlongArray {
    match result {
        Ok((id, bound_port)) => {
            let Ok(arr) = env.new_long_array(2) else {
                throw(env, "russh forward: new_long_array failed");
                return std::ptr::null_mut();
            };
            if env
                .set_long_array_region(&arr, 0, &[id, bound_port as i64])
                .is_err()
            {
                throw(env, "russh forward: set_long_array_region failed");
                return std::ptr::null_mut();
            }
            arr.into_raw()
        }
        Err(e) => {
            throw(env, &e);
            std::ptr::null_mut()
        }
    }
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_forwardLocal(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    bind_address: JString,
    bind_port: jint,
    dest_host: JString,
    dest_port: jint,
) -> jni::sys::jlongArray {
    let bind_address = jstring(&mut env, &bind_address);
    let dest_host = jstring(&mut env, &dest_host);
    let result = forward_local(handle, &bind_address, bind_port, &dest_host, dest_port);
    jni_forward_result(&mut env, result)
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_forwardRemote(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    bind_address: JString,
    bind_port: jint,
    dest_host: JString,
    dest_port: jint,
) -> jni::sys::jlongArray {
    let bind_address = jstring(&mut env, &bind_address);
    let dest_host = jstring(&mut env, &dest_host);
    let result = forward_remote(handle, &bind_address, bind_port, &dest_host, dest_port);
    jni_forward_result(&mut env, result)
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_forwardDynamic(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    bind_address: JString,
    bind_port: jint,
) -> jni::sys::jlongArray {
    let bind_address = jstring(&mut env, &bind_address);
    let result = forward_dynamic(handle, &bind_address, bind_port);
    jni_forward_result(&mut env, result)
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_forwardClose(
    _env: JNIEnv,
    _this: JObject,
    forward_id: jlong,
) {
    forward_close(forward_id);
}

/// Agent forwarding (批四) JNI: provider object implements
/// RusshAgentCallbacks (agentIdentities/agentSign); blocks until the
/// server replies to auth-agent-req, rejection throws.
#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_requestAgentForwarding(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    provider_obj: JObject,
) {
    let vm = match env.get_java_vm() {
        Ok(vm) => vm,
        Err(e) => {
            throw(&mut env, &format!("get_java_vm failed: {e}"));
            return;
        }
    };
    let global = match env.new_global_ref(&provider_obj) {
        Ok(g) => g,
        Err(e) => {
            throw(&mut env, &format!("new_global_ref failed: {e}"));
            return;
        }
    };
    let provider: Arc<dyn AgentProviderCallbacks> = Arc::new(JavaCallbacks { vm, obj: global });
    if let Err(e) = request_agent_forwarding(handle, provider) {
        throw(&mut env, &e);
    }
}

/// X11 forwarding (批六) JNI: blocks until the server replies to
/// x11-req; rejection throws. display "" = $DISPLAY, auth_cookie ""
/// = no cookie swap.
#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_requestX11(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    single_connection: jboolean,
    display: JString,
    auth_cookie: JString,
) {
    let display = jstring(&mut env, &display);
    let auth_cookie = jstring(&mut env, &auth_cookie);
    if let Err(e) = request_x11(handle, single_connection != 0, &display, &auth_cookie) {
        throw(&mut env, &e);
    }
}

/// Unix socket forwarding (批六) JNI: returns long[]{forwardId, 0};
/// failures throw RuntimeException.
#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_forwardUnixLocal(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    local_path: JString,
    remote_path: JString,
) -> jni::sys::jlongArray {
    let local_path = jstring(&mut env, &local_path);
    let remote_path = jstring(&mut env, &remote_path);
    let result = forward_unix_local(handle, &local_path, &remote_path);
    jni_forward_result(&mut env, result)
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_forwardUnixRemote(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    remote_path: JString,
    local_path: JString,
) -> jni::sys::jlongArray {
    let remote_path = jstring(&mut env, &remote_path);
    let local_path = jstring(&mut env, &local_path);
    let result = forward_unix_remote(handle, &remote_path, &local_path);
    jni_forward_result(&mut env, result)
}

/// SFTP (批五) JNI: openSftp returns long[]{sftpId, protocolVersion};
/// sftpRequest takes/returns codec payloads (Kotlin RusshSftpCodec).
/// Failures throw RuntimeException with the SFTP_STATUS/PROTOCOL/IO
/// prefix intact for Kotlin SftpResult classification.
#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_openSftp(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jni::sys::jlongArray {
    match open_sftp(handle) {
        Ok((id, version)) => {
            let Ok(arr) = env.new_long_array(2) else {
                throw(&mut env, "russh openSftp: new_long_array failed");
                return std::ptr::null_mut();
            };
            if env
                .set_long_array_region(&arr, 0, &[id, version as i64])
                .is_err()
            {
                throw(&mut env, "russh openSftp: set_long_array_region failed");
                return std::ptr::null_mut();
            }
            arr.into_raw()
        }
        Err(e) => {
            throw(&mut env, &e);
            std::ptr::null_mut()
        }
    }
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_sftpRequest(
    mut env: JNIEnv,
    _this: JObject,
    sftp_id: jlong,
    request: JByteArray,
) -> jni::sys::jbyteArray {
    let request_bytes = match env.convert_byte_array(&request) {
        Ok(bytes) => bytes,
        Err(e) => {
            throw(&mut env, &format!("SFTP_PROTOCOL\tbad SFTP request bytes: {e}"));
            return std::ptr::null_mut();
        }
    };
    match sftp_request(sftp_id, &request_bytes) {
        Ok(response) => match env.byte_array_from_slice(&response) {
            Ok(arr) => arr.into_raw(),
            Err(e) => {
                throw(&mut env, &format!("SFTP_IO\tSFTP response alloc failed: {e}"));
                std::ptr::null_mut()
            }
        },
        Err(e) => {
            throw(&mut env, &e);
            std::ptr::null_mut()
        }
    }
}

#[cfg(feature = "jni")]
#[no_mangle]
pub extern "system" fn Java_idv_neo_communication_russh_RusshNative_sftpClose(
    _env: JNIEnv,
    _this: JObject,
    sftp_id: jlong,
) {
    sftp_close(sftp_id);
}

// ---------------------------------------------------------------------------
// C ABI entry points (iOS cinterop; see include/cb_russh.h)
// ---------------------------------------------------------------------------

use std::ffi::{c_char, c_void, CStr, CString};

type COnData = unsafe extern "C" fn(*mut c_void, *const u8, i32, i32);
type COnExit = unsafe extern "C" fn(*mut c_void, i32, *const c_char, i32, *const c_char);
type COnClosed = unsafe extern "C" fn(*mut c_void, *const c_char);
type CVerifyHostKey = unsafe extern "C" fn(
    *mut c_void,
    *const c_char,
    i32,
    *const c_char,
    *const c_char,
    *const c_char,
    i32,
) -> i32;
type COnBanner = unsafe extern "C" fn(*mut c_void, *const c_char);
type COnAuthMethods = unsafe extern "C" fn(*mut c_void, *const c_char);
type COnConnectionInfo = unsafe extern "C" fn(
    *mut c_void,
    *const c_char,
    *const c_char,
    *const c_char,
    *const c_char,
    *const c_char,
);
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
/// added/removed entries joined by '\n' (each entry
/// "algorithm\tbase64blob\tfingerprint\tisCert"); "" = none.
type COnHostKeysUpdated = unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char);
/// Agent provider (批四): identities entries joined by '\n' written
/// to out_buf, return length or -1; sign writes the signature blob.
type CAgentIdentities = unsafe extern "C" fn(*mut c_void, *mut c_char, i32) -> i32;
type CAgentSign =
    unsafe extern "C" fn(*mut c_void, *const c_char, *const u8, i32, *mut u8, i32) -> i32;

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
    pub on_host_keys_updated: Option<COnHostKeysUpdated>,
}

/// Mirror of CbRusshAgentCallbacks in include/cb_russh.h.
#[repr(C)]
pub struct CbRusshAgentCallbacks {
    pub agent_identities: Option<CAgentIdentities>,
    pub agent_sign: Option<CAgentSign>,
}

struct CAgentCallbacks {
    callbacks: CbRusshAgentCallbacks,
    user: usize,
}

impl AgentProviderCallbacks for CAgentCallbacks {
    fn agent_identities(&self) -> Vec<String> {
        let Some(f) = self.callbacks.agent_identities else {
            return Vec::new();
        };
        let mut buf = vec![0u8; 65536];
        let len = unsafe {
            f(
                self.user as *mut c_void,
                buf.as_mut_ptr() as *mut c_char,
                buf.len() as i32,
            )
        };
        match read_out(&buf, len).and_then(|b| String::from_utf8(b).ok()) {
            Some(s) if !s.is_empty() => s.split('\n').map(|e| e.to_string()).collect(),
            _ => Vec::new(),
        }
    }

    fn agent_sign(&self, key_id: &str, data: &[u8]) -> Option<Vec<u8>> {
        let f = self.callbacks.agent_sign?;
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
            unsafe {
                f(
                    self.user as *mut c_void,
                    data.as_ptr(),
                    data.len() as i32,
                    stderr as i32,
                )
            }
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

    fn on_connection_info(
        &self,
        kex: &str,
        host_key: &str,
        cipher: &str,
        mac: &str,
        compression: &str,
    ) {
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

    fn on_host_keys_updated(&self, added: &[String], removed: &[String]) {
        if let Some(f) = self.callbacks.on_host_keys_updated {
            let added_c = cstr(&added.join("\n"));
            let removed_c = cstr(&removed.join("\n"));
            unsafe {
                f(
                    self.user as *mut c_void,
                    added_c.as_ptr(),
                    removed_c.as_ptr(),
                )
            }
        }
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
    crypto_preset: *const c_char,
    kex_order: *const c_char,
    host_key_order: *const c_char,
    cipher_order: *const c_char,
    mac_order: *const c_char,
    compression_order: *const c_char,
    rekey_after_ms: i64,
    rekey_after_bytes: i64,
    ip_version: i32,
    jump_hosts: *const c_char,
    host_key_certificates: i32,
    external_agent: i32,
    external_agent_socket: *const c_char,
    proxy_kind: i32,
    proxy_host: *const c_char,
    proxy_port: i32,
    proxy_username: *const c_char,
    proxy_password: *const c_char,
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
        crypto_preset: c_string(crypto_preset),
        kex_order: c_string(kex_order),
        host_key_order: c_string(host_key_order),
        cipher_order: c_string(cipher_order),
        mac_order: c_string(mac_order),
        compression_order: c_string(compression_order),
        rekey_after_ms,
        rekey_after_bytes,
        ip_version,
        jump_hosts: match parse_jump_hosts(&c_string(jump_hosts)) {
            Ok(hops) => hops,
            Err(e) => {
                write_err(err_buf, err_cap, &e);
                return -1;
            }
        },
        host_key_certificates: host_key_certificates != 0,
        external_agent: external_agent != 0,
        external_agent_socket: c_string(external_agent_socket),
        proxy_kind,
        proxy_host: c_string(proxy_host),
        proxy_port,
        proxy_username: c_string(proxy_username),
        proxy_password: c_string(proxy_password),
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
        on_host_keys_updated: (*callbacks).on_host_keys_updated,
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
pub extern "C" fn cb_russh_resize(
    handle: i64,
    columns: i32,
    rows: i32,
    width_px: i32,
    height_px: i32,
) {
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
            unsafe {
                f(
                    self.user as *mut c_void,
                    data.as_ptr(),
                    data.len() as i32,
                    stderr as i32,
                )
            }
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

/// Forwarding (批三) C ABI: success returns forward id (>0) and writes
/// the bound port to out_bound_port; failure returns -1 + err_buf.
unsafe fn c_forward_result(
    result: Result<(i64, u32), String>,
    out_bound_port: *mut i32,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i64 {
    match result {
        Ok((id, bound_port)) => {
            if !out_bound_port.is_null() {
                *out_bound_port = bound_port as i32;
            }
            id
        }
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

/// # Safety
/// String pointers must be NUL-terminated; err_buf/err_cap as in header.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_forward_local(
    handle: i64,
    bind_address: *const c_char,
    bind_port: i32,
    dest_host: *const c_char,
    dest_port: i32,
    out_bound_port: *mut i32,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i64 {
    c_forward_result(
        forward_local(
            handle,
            &c_string(bind_address),
            bind_port,
            &c_string(dest_host),
            dest_port,
        ),
        out_bound_port,
        err_buf,
        err_cap,
    )
}

/// # Safety
/// String pointers must be NUL-terminated; err_buf/err_cap as in header.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_forward_remote(
    handle: i64,
    bind_address: *const c_char,
    bind_port: i32,
    dest_host: *const c_char,
    dest_port: i32,
    out_bound_port: *mut i32,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i64 {
    c_forward_result(
        forward_remote(
            handle,
            &c_string(bind_address),
            bind_port,
            &c_string(dest_host),
            dest_port,
        ),
        out_bound_port,
        err_buf,
        err_cap,
    )
}

/// # Safety
/// String pointers must be NUL-terminated; err_buf/err_cap as in header.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_forward_dynamic(
    handle: i64,
    bind_address: *const c_char,
    bind_port: i32,
    out_bound_port: *mut i32,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i64 {
    c_forward_result(
        forward_dynamic(handle, &c_string(bind_address), bind_port),
        out_bound_port,
        err_buf,
        err_cap,
    )
}

#[no_mangle]
pub extern "C" fn cb_russh_forward_close(forward_id: i64) {
    forward_close(forward_id);
}

/// Agent forwarding (批四) C ABI: install the provider and send
/// auth-agent-req on the main channel, blocking until the server
/// replies. Success returns 0; failure returns -1 + err_buf.
/// The callbacks table is copied; `user` must stay valid until the
/// session closes (agent channels may arrive at any time).
///
/// # Safety
/// All pointers must follow include/cb_russh.h.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_request_agent_forwarding(
    handle: i64,
    callbacks: *const CbRusshAgentCallbacks,
    user: *mut c_void,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    if callbacks.is_null() {
        write_err(err_buf, err_cap, "cb_russh_request_agent_forwarding: callbacks is null");
        return -1;
    }
    let table = CbRusshAgentCallbacks {
        agent_identities: (*callbacks).agent_identities,
        agent_sign: (*callbacks).agent_sign,
    };
    let provider: Arc<dyn AgentProviderCallbacks> = Arc::new(CAgentCallbacks {
        callbacks: table,
        user: user as usize,
    });
    match request_agent_forwarding(handle, provider) {
        Ok(()) => 0,
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

/// X11 forwarding (批六) C ABI: send x11-req on the main channel,
/// blocking until the server replies. Success returns 0; failure
/// returns -1 + err_buf. display "" = $DISPLAY (unset on iOS, and
/// the Kotlin layer gates X11 to Desktop), auth_cookie "" = no swap.
///
/// # Safety
/// All pointers must follow include/cb_russh.h.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_request_x11(
    handle: i64,
    single_connection: i32,
    display: *const c_char,
    auth_cookie: *const c_char,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    match request_x11(
        handle,
        single_connection != 0,
        &c_string(display),
        &c_string(auth_cookie),
    ) {
        Ok(()) => 0,
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

/// Unix socket forwarding (批六) C ABI: success returns forward id
/// (>0), failure -1 + err_buf. Close via cb_russh_forward_close.
///
/// # Safety
/// All pointers must follow include/cb_russh.h.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_forward_unix_local(
    handle: i64,
    local_path: *const c_char,
    remote_path: *const c_char,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i64 {
    match forward_unix_local(handle, &c_string(local_path), &c_string(remote_path)) {
        Ok((id, _)) => id,
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

/// # Safety
/// All pointers must follow include/cb_russh.h.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_forward_unix_remote(
    handle: i64,
    remote_path: *const c_char,
    local_path: *const c_char,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i64 {
    match forward_unix_remote(handle, &c_string(remote_path), &c_string(local_path)) {
        Ok((id, _)) => id,
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

/// SFTP (批五) C ABI: see include/cb_russh.h. Response payload is
/// Rust-allocated; the caller releases it with
/// cb_russh_sftp_free_buffer(ptr, len) passing the exact length.
///
/// # Safety
/// All pointers must follow include/cb_russh.h.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_open_sftp(
    handle: i64,
    out_version: *mut i32,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i64 {
    match open_sftp(handle) {
        Ok((id, version)) => {
            if !out_version.is_null() {
                *out_version = version as i32;
            }
            id
        }
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

/// # Safety
/// All pointers must follow include/cb_russh.h.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_sftp_request(
    sftp_id: i64,
    request: *const u8,
    request_len: i32,
    out: *mut *mut u8,
    out_len: *mut i32,
    err_buf: *mut c_char,
    err_cap: i32,
) -> i32 {
    if out.is_null() || out_len.is_null() {
        write_err(err_buf, err_cap, "SFTP_PROTOCOL\tcb_russh_sftp_request: out is null");
        return -1;
    }
    *out = std::ptr::null_mut();
    *out_len = 0;
    let request_bytes: &[u8] = if request.is_null() || request_len <= 0 {
        &[]
    } else {
        std::slice::from_raw_parts(request, request_len as usize)
    };
    match sftp_request(sftp_id, request_bytes) {
        Ok(response) => {
            if response.is_empty() {
                return 0;
            }
            let len = response.len();
            let boxed = response.into_boxed_slice();
            *out = Box::into_raw(boxed) as *mut u8;
            *out_len = len as i32;
            0
        }
        Err(e) => {
            write_err(err_buf, err_cap, &e);
            -1
        }
    }
}

/// # Safety
/// `ptr`/`len` must be exactly what cb_russh_sftp_request returned.
#[no_mangle]
pub unsafe extern "C" fn cb_russh_sftp_free_buffer(ptr: *mut u8, len: i32) {
    if ptr.is_null() || len <= 0 {
        return;
    }
    let slice = std::slice::from_raw_parts_mut(ptr, len as usize);
    drop(Box::from_raw(slice as *mut [u8]));
}

#[no_mangle]
pub extern "C" fn cb_russh_sftp_close(sftp_id: i64) {
    sftp_close(sftp_id);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn params() -> ConnectParams {
        ConnectParams {
            host: "127.0.0.1".into(),
            port: 22,
            username: "demo".into(),
            term: "xterm".into(),
            columns: 80,
            rows: 24,
            width_px: 0,
            height_px: 0,
            keepalive_ms: 0,
            compression: false,
            crypto_preset: String::new(),
            kex_order: String::new(),
            host_key_order: String::new(),
            cipher_order: String::new(),
            mac_order: String::new(),
            compression_order: String::new(),
            rekey_after_ms: -1,
            rekey_after_bytes: -1,
            ip_version: 0,
            jump_hosts: Vec::new(),
            host_key_certificates: false,
            external_agent: false,
            external_agent_socket: String::new(),
            proxy_kind: 0,
            proxy_host: String::new(),
            proxy_port: 0,
            proxy_username: String::new(),
            proxy_password: String::new(),
        }
    }

    fn kex_names(config: &client::Config) -> Vec<&str> {
        config.preferred.kex.iter().map(|n| n.as_ref()).collect()
    }

    #[test]
    fn presets_parse_and_future_is_pq_only() {
        for preset in ["DEFAULT", "FUTURE", "FIPS", "LEGACY"] {
            let mut config = client::Config::default();
            let mut p = params();
            p.crypto_preset = preset.into();
            apply_connect_options(&mut config, &p)
                .unwrap_or_else(|e| panic!("preset {preset} failed: {e}"));
            assert!(!config.preferred.kex.is_empty());
            assert!(!config.preferred.key.is_empty());
            assert!(!config.preferred.cipher.is_empty());
            assert!(!config.preferred.mac.is_empty());
        }
        let mut config = client::Config::default();
        let mut p = params();
        p.crypto_preset = "FUTURE".into();
        apply_connect_options(&mut config, &p).unwrap();
        let real_kex: Vec<&str> = kex_names(&config)
            .into_iter()
            .filter(|n| !n.starts_with("ext-info") && !n.starts_with("kex-strict"))
            .collect();
        assert!(
            real_kex.iter().all(|n| n.starts_with("mlkem")),
            "{real_kex:?}"
        );
        // FIPS 清單不得含 curve25519 / chacha20。
        let mut config = client::Config::default();
        p.crypto_preset = "FIPS".into();
        apply_connect_options(&mut config, &p).unwrap();
        assert!(!kex_names(&config).iter().any(|n| n.contains("curve25519")));
        assert!(!config
            .preferred
            .cipher
            .iter()
            .any(|n| n.as_ref().contains("chacha20")));
    }

    #[test]
    fn algorithm_order_overrides_preset_category() {
        let mut config = client::Config::default();
        let mut p = params();
        p.crypto_preset = "DEFAULT".into();
        p.kex_order = "curve25519-sha256, mlkem768x25519-sha256".into();
        p.cipher_order = "aes128-ctr".into();
        apply_connect_options(&mut config, &p).unwrap();
        assert_eq!(kex_names(&config)[0], "curve25519-sha256");
        assert_eq!(config.preferred.cipher.len(), 1);
        assert_eq!(config.preferred.cipher[0].as_ref(), "aes128-ctr");
        // 未指定的類別保留 preset。
        assert!(config.preferred.mac.len() > 1);
        // strict-kex 擴充名自動補上。
        assert!(kex_names(&config).contains(&"kex-strict-c-v00@openssh.com"));
    }

    #[test]
    fn unknown_and_forbidden_algorithms_error() {
        let mut config = client::Config::default();
        let mut p = params();
        p.kex_order = "no-such-kex".into();
        let err = apply_connect_options(&mut config, &p)
            .unwrap_err()
            .to_string();
        assert!(err.contains("unknown kex algorithm 'no-such-kex'"), "{err}");

        let mut config = client::Config::default();
        p.kex_order = String::new();
        p.cipher_order = "none".into();
        assert!(apply_connect_options(&mut config, &p).is_err());

        // Unknown certificate base algorithm still errors.
        let mut config = client::Config::default();
        p.cipher_order = String::new();
        p.host_key_order = "no-such-cert-v01@openssh.com".into();
        let err = apply_connect_options(&mut config, &p)
            .unwrap_err()
            .to_string();
        assert!(err.contains("unknown host key algorithm"), "{err}");

        let mut config = client::Config::default();
        p.host_key_order = String::new();
        p.crypto_preset = "BOGUS".into();
        assert!(apply_connect_options(&mut config, &p).is_err());
    }

    #[test]
    fn rekey_limits_apply_and_clamp() {
        let mut config = client::Config::default();
        let mut p = params();
        p.rekey_after_ms = 700;
        p.rekey_after_bytes = 65_536;
        apply_connect_options(&mut config, &p).unwrap();
        assert_eq!(config.limits.rekey_time_limit, Duration::from_millis(700));
        assert_eq!(config.limits.rekey_read_limit, 65_536);
        assert_eq!(config.limits.rekey_write_limit, 65_536);

        // 超過 russh 上限 clamp，不 panic；0 = 停用近似。
        let mut config = client::Config::default();
        p.rekey_after_ms = 0;
        p.rekey_after_bytes = i64::MAX;
        apply_connect_options(&mut config, &p).unwrap();
        assert_eq!(config.limits.rekey_read_limit, 1usize << 30);
        assert!(config.limits.rekey_time_limit > Duration::from_secs(3600));
    }

    #[test]
    fn jump_hosts_parse_and_limits() {
        assert!(parse_jump_hosts("").unwrap().is_empty());
        let hops = parse_jump_hosts("jump1.example\t2222\talice\n10.0.0.2\t22\tbob").unwrap();
        assert_eq!(hops.len(), 2);
        assert_eq!(hops[0].host, "jump1.example");
        assert_eq!(hops[0].port, 2222);
        assert_eq!(hops[0].username, "alice");
        assert_eq!(hops[1].username, "bob");
        // Malformed entries are explicit errors, never silently skipped.
        assert!(parse_jump_hosts("only-host").is_err());
        assert!(parse_jump_hosts("\t22\tbob").is_err());
        assert!(parse_jump_hosts("host\t0\tbob").is_err());
        assert!(parse_jump_hosts("host\tnotaport\tbob").is_err());
        assert!(parse_jump_hosts("host\t22\tbob\textra").is_err());
        let too_many = (0..=MAX_JUMP_HOSTS)
            .map(|i| format!("h{i}\t22\tu"))
            .collect::<Vec<_>>()
            .join("\n");
        assert!(parse_jump_hosts(&too_many).is_err());
    }

    #[test]
    fn remote_route_matching() {
        let routes: RemoteRoutes = Arc::new(Mutex::new(vec![
            RemoteRoute {
                bind_address: "127.0.0.1".into(),
                bound_port: 18080,
                dest_host: "127.0.0.1".into(),
                dest_port: 80,
            },
            RemoteRoute {
                bind_address: String::new(),
                bound_port: 18081,
                dest_host: "example.com".into(),
                dest_port: 443,
            },
        ]));
        assert_eq!(
            find_remote_route(&routes, "127.0.0.1", 18080)
                .unwrap()
                .dest_port,
            80
        );
        // Address mismatch on a specific bind is not routed.
        assert!(find_remote_route(&routes, "10.0.0.9", 18080).is_none());
        // Empty bind matches whatever address the server reports.
        assert_eq!(
            find_remote_route(&routes, "0.0.0.0", 18081)
                .unwrap()
                .dest_port,
            443
        );
        assert!(find_remote_route(&routes, "127.0.0.1", 9999).is_none());
    }

    fn socks_runtime() -> tokio::runtime::Runtime {
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
    }

    #[test]
    fn socks5_connect_domain_and_ipv4() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let runtime = socks_runtime();
        runtime.block_on(async {
            // Domain target.
            let (mut client, mut server) = tokio::io::duplex(256);
            client.write_all(&[0x05, 0x01, 0x00]).await.unwrap();
            let mut domain_req = vec![0x05, 0x01, 0x00, 0x03, 11];
            domain_req.extend_from_slice(b"example.com");
            domain_req.extend_from_slice(&443u16.to_be_bytes());
            client.write_all(&domain_req).await.unwrap();
            let (host, port) = socks5_handshake(&mut server).await.unwrap();
            assert_eq!(host, "example.com");
            assert_eq!(port, 443);
            let mut method_reply = [0u8; 2];
            client.read_exact(&mut method_reply).await.unwrap();
            assert_eq!(method_reply, [0x05, 0x00]);

            // IPv4 target.
            let (mut client, mut server) = tokio::io::duplex(256);
            client.write_all(&[0x05, 0x02, 0x02, 0x00]).await.unwrap();
            client
                .write_all(&[0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, 0x1F, 0x90])
                .await
                .unwrap();
            let (host, port) = socks5_handshake(&mut server).await.unwrap();
            assert_eq!(host, "127.0.0.1");
            assert_eq!(port, 8080);
        });
    }

    #[test]
    fn socks5_udp_associate_refused_and_no_auth_required() {
        use tokio::io::AsyncWriteExt;
        let runtime = socks_runtime();
        runtime.block_on(async {
            // UDP ASSOCIATE (cmd 0x03): REP=7 command not supported.
            let (mut client, mut server) = tokio::io::duplex(256);
            client.write_all(&[0x05, 0x01, 0x00]).await.unwrap();
            client
                .write_all(&[0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
                .await
                .unwrap();
            let (rep, _) = socks5_handshake(&mut server).await.unwrap_err();
            assert_eq!(rep, socks_rep::COMMAND_NOT_SUPPORTED);

            // Client offers only username/password auth: no acceptable
            // method (we are no-auth only), handshake fails closed.
            let (mut client, mut server) = tokio::io::duplex(256);
            client.write_all(&[0x05, 0x01, 0x02]).await.unwrap();
            let (rep, _) = socks5_handshake(&mut server).await.unwrap_err();
            assert_eq!(rep, 0);
        });
    }

    #[test]
    fn compression_order_beats_boolean() {
        let mut config = client::Config::default();
        let mut p = params();
        p.compression = true;
        p.compression_order = "none".into();
        apply_connect_options(&mut config, &p).unwrap();
        assert_eq!(config.preferred.compression.len(), 1);
        assert_eq!(config.preferred.compression[0].as_ref(), "none");

        let mut config = client::Config::default();
        p.compression_order = String::new();
        p.compression = false;
        apply_connect_options(&mut config, &p).unwrap();
        assert_eq!(config.preferred.compression[0].as_ref(), "none");
    }
    #[test]
    fn host_key_certificate_order_and_opt_in() {
        // Default: no certificate advertisement.
        let mut config = client::Config::default();
        let mut p = params();
        apply_connect_options(&mut config, &p).unwrap();
        assert!(config.preferred.host_key_certificates.is_empty());

        // Cert name in algorithm order: cert list set, plain list
        // falls back to the cert base algorithm.
        let mut config = client::Config::default();
        p.host_key_order = "ssh-ed25519-cert-v01@openssh.com".into();
        apply_connect_options(&mut config, &p).unwrap();
        assert_eq!(config.preferred.host_key_certificates.len(), 1);
        assert_eq!(
            config.preferred.host_key_certificates[0].to_certificate_type(),
            "ssh-ed25519-cert-v01@openssh.com"
        );
        assert_eq!(config.preferred.key.len(), 1);
        assert_eq!(config.preferred.key[0].to_string(), "ssh-ed25519");

        // Mixed order keeps plain and cert lists separate, in order.
        let mut config = client::Config::default();
        p.host_key_order =
            "rsa-sha2-512-cert-v01@openssh.com,ssh-ed25519,ecdsa-sha2-nistp256-cert-v01@openssh.com"
                .into();
        apply_connect_options(&mut config, &p).unwrap();
        assert_eq!(config.preferred.key.len(), 1);
        assert_eq!(config.preferred.host_key_certificates.len(), 2);
        assert_eq!(
            config.preferred.host_key_certificates[0].to_string(),
            "rsa-sha2-512"
        );

        // Opt-in flag without order: cert variants of the whole
        // plain list (preset DEFAULT here).
        let mut config = client::Config::default();
        p.host_key_order = String::new();
        p.crypto_preset = "DEFAULT".into();
        p.host_key_certificates = true;
        apply_connect_options(&mut config, &p).unwrap();
        assert_eq!(
            config.preferred.host_key_certificates.len(),
            config.preferred.key.len()
        );
        assert!(!config.preferred.host_key_certificates.is_empty());
    }

    struct TestAgentProvider {
        identities: Vec<String>,
    }

    impl AgentProviderCallbacks for TestAgentProvider {
        fn agent_identities(&self) -> Vec<String> {
            self.identities.clone()
        }
        fn agent_sign(&self, key_id: &str, data: &[u8]) -> Option<Vec<u8>> {
            if key_id == "key-1" {
                let mut blob = Vec::new();
                ssh_string(&mut blob, b"ssh-ed25519");
                ssh_string(&mut blob, data);
                Some(blob)
            } else {
                None
            }
        }
    }

    #[test]
    fn agent_relay_identities_sign_and_failure() {
        let key_blob = {
            let mut blob = Vec::new();
            ssh_string(&mut blob, b"ssh-ed25519");
            ssh_string(&mut blob, &[7u8; 32]);
            blob
        };
        let provider = TestAgentProvider {
            identities: vec![format!(
                "key-1\tssh-ed25519\t{}\tPLAIN\tsmoke comment",
                base64_nopad(&key_blob)
            )],
        };
        let mut known = Vec::new();

        // Identities answer: type 12, count 1, blob + comment.
        let reply = agent_reply(&provider, &mut known, &[agent_msg::REQUEST_IDENTITIES]);
        assert_eq!(reply[0], agent_msg::IDENTITIES_ANSWER);
        assert_eq!(u32::from_be_bytes(reply[1..5].try_into().unwrap()), 1);
        let mut pos = 5;
        assert_eq!(read_ssh_string(&reply, &mut pos).unwrap(), &key_blob[..]);
        assert_eq!(read_ssh_string(&reply, &mut pos).unwrap(), b"smoke comment");

        // Sign request for the known blob: type 14 + signature blob.
        let mut request = vec![agent_msg::SIGN_REQUEST];
        ssh_string(&mut request, &key_blob);
        ssh_string(&mut request, b"data-to-sign");
        request.extend_from_slice(&0u32.to_be_bytes());
        let reply = agent_reply(&provider, &mut known, &request);
        assert_eq!(reply[0], agent_msg::SIGN_RESPONSE);
        let mut pos = 1;
        let signature = read_ssh_string(&reply, &mut pos).unwrap();
        let mut sig_pos = 0;
        assert_eq!(
            read_ssh_string(signature, &mut sig_pos).unwrap(),
            b"ssh-ed25519"
        );
        assert_eq!(
            read_ssh_string(signature, &mut sig_pos).unwrap(),
            b"data-to-sign"
        );

        // Unknown key blob, add-identity and extension: failure.
        let mut request = vec![agent_msg::SIGN_REQUEST];
        ssh_string(&mut request, b"unknown-blob");
        ssh_string(&mut request, b"data");
        request.extend_from_slice(&0u32.to_be_bytes());
        assert_eq!(
            agent_reply(&provider, &mut known, &request),
            vec![agent_msg::FAILURE]
        );
        assert_eq!(agent_reply(&provider, &mut known, &[17]), vec![agent_msg::FAILURE]);
        assert_eq!(agent_reply(&provider, &mut known, &[27]), vec![agent_msg::FAILURE]);
        assert_eq!(agent_reply(&provider, &mut known, &[]), vec![agent_msg::FAILURE]);
    }

    #[test]
    fn host_keys_diff_added_removed() {
        let key_a = russh::keys::PrivateKey::random(
            &mut rand::rng(),
            russh::keys::Algorithm::Ed25519,
        )
        .unwrap()
        .public_key()
        .clone();
        let key_b = russh::keys::PrivateKey::random(
            &mut rand::rng(),
            russh::keys::Algorithm::Ed25519,
        )
        .unwrap()
        .public_key()
        .clone();

        // First announcement: everything added.
        let (added, removed) = host_keys_diff(&[], &[key_a.clone()]);
        assert_eq!(added.len(), 1);
        assert!(removed.is_empty());
        assert!(added[0].starts_with("ssh-ed25519\t"));
        assert!(added[0].contains("\tSHA256:"));

        // Rotation: b added, a removed.
        let (added, removed) = host_keys_diff(&[key_a.clone()], &[key_b.clone()]);
        assert_eq!(added.len(), 1);
        assert_eq!(removed.len(), 1);
        assert_ne!(added[0], removed[0]);

        // Same announcement again: no diff.
        let (added, removed) = host_keys_diff(&[key_a.clone()], &[key_a]);
        assert!(added.is_empty() && removed.is_empty());
    }

    #[test]
    fn base64_round_trip() {
        for data in [&b""[..], b"f", b"fo", b"foo", b"foob", &[0xffu8; 32][..]] {
            assert_eq!(base64_decode(&base64_nopad(data)).unwrap(), data);
        }
        assert!(base64_decode("not!base64").is_none());
        assert_eq!(base64_padded(b"user:pass"), "dXNlcjpwYXNz");
        assert_eq!(base64_padded(b"u:p"), "dTpw");
    }

    #[test]
    fn parse_display_shapes() {
        assert_eq!(parse_display(":0").unwrap(), (None, 0, 0));
        assert_eq!(parse_display(":10.1").unwrap(), (None, 10, 1));
        assert_eq!(parse_display("unix/:0").unwrap(), (None, 0, 0));
        assert_eq!(parse_display("myhost/unix:2").unwrap(), (None, 2, 0));
        assert_eq!(parse_display("localhost:0").unwrap(), (None, 0, 0));
        assert_eq!(
            parse_display("xhost.example:3.0").unwrap(),
            (Some("xhost.example".into()), 3, 0)
        );
        assert!(parse_display("no-colon").is_err());
        assert!(parse_display(":abc").is_err());
        assert!(parse_display(":1.x").is_err());
    }

    #[test]
    fn swap_x11_cookie_setup_packet() {
        let fake = [0xaa; 16];
        let real = [0xbb; 16];
        // Little-endian setup: 'l', pad, 11.0, name/data lengths.
        let mut packet = vec![0x6c, 0, 11, 0, 0, 0];
        packet.extend_from_slice(&18u16.to_le_bytes());
        packet.extend_from_slice(&16u16.to_le_bytes());
        packet.extend_from_slice(&0u16.to_le_bytes());
        packet.extend_from_slice(b"MIT-MAGIC-COOKIE-1");
        packet.extend_from_slice(&[0, 0]); // pad name to 20
        packet.extend_from_slice(&fake);
        packet.extend_from_slice(b"rest");
        // Incomplete packet: need more bytes.
        assert!(swap_x11_cookie(&packet[..20], &fake, &real).is_none());
        let swapped = swap_x11_cookie(&packet, &fake, &real).unwrap();
        assert_eq!(&swapped[32..48], &real);
        assert_eq!(&swapped[48..], b"rest");
        // Wrong fake cookie: pass through unchanged.
        let other = swap_x11_cookie(&packet, &[0xcc; 16], &real).unwrap();
        assert_eq!(other, packet);
        // Not an X setup packet: pass through.
        assert_eq!(
            swap_x11_cookie(b"hello-x11-echo", &fake, &real).unwrap(),
            b"hello-x11-echo"
        );
    }

    #[test]
    fn validate_unix_socket_paths() {
        assert!(validate_unix_socket_path("/tmp/a.sock", "local").is_ok());
        assert!(validate_unix_socket_path("", "local").is_err());
        assert!(validate_unix_socket_path("@abstract", "local").is_err());
        assert!(validate_unix_socket_path(&"/tmp/".repeat(30), "local").is_err());
    }
}

// Keep JClass referenced for future static entry points.
#[cfg(feature = "jni")]
#[allow(dead_code)]
fn _unused(_: JClass) {}

use std::sync::Arc;
use tokio::sync::mpsc;
use russh::*;
use russh::client::Config;
use std::time::Duration;
use once_cell::sync::Lazy;
use log::error;

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
use jni::{JavaVM, JNIEnv};
#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
use jni::sys::{jint, jlong};

static RUNTIME: Lazy<tokio::runtime::Runtime> = Lazy::new(|| {
    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("Failed to create Tokio runtime")
});

struct SessionHandle {
    tx: mpsc::Sender<SessionCommand>,
}

enum SessionCommand {
    Write(Vec<u8>),
    Resize(u32, u32),
    Close,
}

struct ClientHandler;

impl client::Handler for ClientHandler {
    type Error = russh::Error;

    fn check_server_key(
        &mut self,
        _server_public_key: &ssh_key::PublicKey,
    ) -> impl std::future::Future<Output = Result<bool, Self::Error>> + Send {
        async { Ok(true) }
    }
}

// --- JNI Implementation ---

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
#[no_mangle]
pub extern "system" fn Java_idv_neo_russh_ffi_RusshNativeBridge_nativeConnect(
    mut env: JNIEnv,
    _obj: JObject,
    host: JString,
    port: jint,
    user: JString,
    password: JString,
    callback: JObject,
    cols: jint,
    rows: jint,
) -> jlong {
    let host: String = env.get_string(&host).expect("Couldn't get host string").into();
    let user: String = env.get_string(&user).expect("Couldn't get user string").into();
    let password: String = env.get_string(&password).expect("Couldn't get password string").into();
    let callback = env.new_global_ref(callback).expect("Couldn't create global ref");
    let java_vm = env.get_java_vm().expect("Couldn't get JavaVM");

    let (tx, mut rx) = mpsc::channel(100);

    RUNTIME.spawn(async move {
        if let Err(e) = run_ssh_jni(host, port as u16, user, password, callback, java_vm, &mut rx, cols as u32, rows as u32).await {
            error!("SSH error: {:?}", e);
        }
    });

    let handle = Box::new(SessionHandle { tx });
    Box::into_raw(handle) as jlong
}

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
async fn run_ssh_jni(
    host: String,
    port: u16,
    user: String,
    password: String,
    callback: GlobalRef,
    java_vm: JavaVM,
    rx: &mut mpsc::Receiver<SessionCommand>,
    cols: u32,
    rows: u32,
) -> anyhow::Result<()> {
    let config = Arc::new(Config {
        inactivity_timeout: Some(Duration::from_secs(3600)),
        ..Default::default()
    });

    let mut session = client::connect(config, (host, port), ClientHandler).await?;

    let auth_res = session.authenticate_password(user, password).await?;
    if !auth_res.success() {
        call_error_jni(&java_vm, &callback, "Authentication failed");
        return Ok(());
    }

    let mut channel = session.channel_open_session().await?;
    channel.request_pty(false, "xterm-256color", cols, rows, 0, 0, &[]).await?;
    channel.request_shell(false).await?;

    call_on_connected_jni(&java_vm, &callback);

    loop {
        tokio::select! {
            msg = channel.wait() => {
                match msg {
                    Some(ChannelMsg::Data { data }) => {
                        call_on_data_jni(&java_vm, &callback, &data);
                    }
                    Some(ChannelMsg::ExitStatus { .. }) | None => {
                        break;
                    }
                    _ => {}
                }
            }
            cmd = rx.recv() => {
                match cmd {
                    Some(SessionCommand::Write(data)) => {
                        if let Err(e) = channel.data(&data[..]).await {
                             error!("Failed to write data: {:?}", e);
                             break;
                        }
                    }
                    Some(SessionCommand::Resize(c, r)) => {
                        let _ = channel.window_change(c, r, 0, 0).await;
                    }
                    Some(SessionCommand::Close) | None => {
                        break;
                    }
                }
            }
        }
    }

    call_on_closed_jni(&java_vm, &callback);
    Ok(())
}

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
fn call_on_connected_jni(jvm: &JavaVM, callback: &GlobalRef) {
    if let Ok(mut env) = jvm.attach_current_thread() {
        let _ = env.call_method(callback, "onConnected", "()V", &[]);
    }
}

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
fn call_on_data_jni(jvm: &JavaVM, callback: &GlobalRef, data: &[u8]) {
    if let Ok(mut env) = jvm.attach_current_thread() {
        if let Ok(j_data) = env.byte_array_from_slice(data) {
            let _ = env.call_method(callback, "onData", "([B)V", &[JValue::from(&j_data)]);
        }
    }
}

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
fn call_error_jni(jvm: &JavaVM, callback: &GlobalRef, msg: &str) {
    if let Ok(mut env) = jvm.attach_current_thread() {
        if let Ok(j_msg) = env.new_string(msg) {
            let _ = env.call_method(callback, "onError", "(Ljava/lang/String;)V", &[JValue::from(&j_msg)]);
        }
    }
}

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
fn call_on_closed_jni(jvm: &JavaVM, callback: &GlobalRef) {
    if let Ok(mut env) = jvm.attach_current_thread() {
        let _ = env.call_method(callback, "onClosed", "()V", &[]);
    }
}

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
#[no_mangle]
pub extern "system" fn Java_idv_neo_russh_ffi_RusshNativeBridge_nativeWrite(
    mut env: JNIEnv,
    _obj: JObject,
    ptr: jlong,
    data: JByteArray,
) {
    let handle = unsafe { &*(ptr as *const SessionHandle) };
    if let Ok(data) = env.convert_byte_array(data) {
        let tx = handle.tx.clone();
        RUNTIME.spawn(async move {
            let _ = tx.send(SessionCommand::Write(data)).await;
        });
    }
}

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
#[no_mangle]
pub extern "system" fn Java_idv_neo_russh_ffi_RusshNativeBridge_nativeResize(
    _env: JNIEnv,
    _obj: JObject,
    ptr: jlong,
    cols: jint,
    rows: jint,
) {
    let handle = unsafe { &*(ptr as *const SessionHandle) };
    let tx = handle.tx.clone();
    RUNTIME.spawn(async move {
        let _ = tx.send(SessionCommand::Resize(cols as u32, rows as u32)).await;
    });
}

#[cfg(any(target_os = "android", target_os = "linux", target_os = "windows", target_os = "macos"))]
#[no_mangle]
pub extern "system" fn Java_idv_neo_russh_ffi_RusshNativeBridge_nativeClose(
    _env: JNIEnv,
    _obj: JObject,
    ptr: jlong,
) {
    let handle_ptr = ptr as *mut SessionHandle;
    if !handle_ptr.is_null() {
        let handle = unsafe { Box::from_raw(handle_ptr) };
        let tx = handle.tx.clone();
        RUNTIME.spawn(async move {
            let _ = tx.send(SessionCommand::Close).await;
        });
    }
}

// --- C API Implementation for iOS ---

use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int, c_void};

#[repr(C)]
pub struct RusshCallbacks {
    pub on_connected: extern "C" fn(user_data: *mut c_void),
    pub on_data: extern "C" fn(user_data: *mut c_void, data: *const u8, len: usize),
    pub on_error: extern "C" fn(user_data: *mut c_void, msg: *const c_char),
    pub on_closed: extern "C" fn(user_data: *mut c_void),
    pub user_data: *mut c_void,
}

unsafe impl Send for RusshCallbacks {}
unsafe impl Sync for RusshCallbacks {}

#[no_mangle]
pub extern "C" fn russh_connect(
    host: *const c_char,
    port: c_int,
    user: *const c_char,
    password: *const c_char,
    callbacks: RusshCallbacks,
    cols: c_int,
    rows: c_int,
) -> *mut SessionHandle {
    let host = unsafe { CStr::from_ptr(host).to_string_lossy().into_owned() };
    let user = unsafe { CStr::from_ptr(user).to_string_lossy().into_owned() };
    let password = unsafe { CStr::from_ptr(password).to_string_lossy().into_owned() };

    let (tx, mut rx) = mpsc::channel(100);

    RUNTIME.spawn(async move {
        if let Err(e) = run_ssh_c(host, port as u16, user, password, callbacks, &mut rx, cols as u32, rows as u32).await {
            error!("SSH error: {:?}", e);
        }
    });

    Box::into_raw(Box::new(SessionHandle { tx }))
}

async fn run_ssh_c(
    host: String,
    port: u16,
    user: String,
    password: String,
    callbacks: RusshCallbacks,
    rx: &mut mpsc::Receiver<SessionCommand>,
    cols: u32,
    rows: u32,
) -> anyhow::Result<()> {
    let config = Arc::new(Config {
        inactivity_timeout: Some(Duration::from_secs(3600)),
        ..Default::default()
    });

    let mut session = client::connect(config, (host, port), ClientHandler).await?;

    let auth_res = session.authenticate_password(user, password).await?;
    if !auth_res.success() {
        let msg = CString::new("Authentication failed").unwrap();
        (callbacks.on_error)(callbacks.user_data, msg.as_ptr());
        return Ok(());
    }

    let mut channel = session.channel_open_session().await?;
    channel.request_pty(false, "xterm-256color", cols, rows, 0, 0, &[]).await?;
    channel.request_shell(false).await?;

    (callbacks.on_connected)(callbacks.user_data);

    loop {
        tokio::select! {
            msg = channel.wait() => {
                match msg {
                    Some(ChannelMsg::Data { data }) => {
                        (callbacks.on_data)(callbacks.user_data, data.as_ptr(), data.len());
                    }
                    Some(ChannelMsg::ExitStatus { .. }) | None => {
                        break;
                    }
                    _ => {}
                }
            }
            cmd = rx.recv() => {
                match cmd {
                    Some(SessionCommand::Write(data)) => {
                        if let Err(e) = channel.data(&data[..]).await {
                             error!("Failed to write data: {:?}", e);
                             break;
                        }
                    }
                    Some(SessionCommand::Resize(c, r)) => {
                        let _ = channel.window_change(c, r, 0, 0).await;
                    }
                    Some(SessionCommand::Close) | None => {
                        break;
                    }
                }
            }
        }
    }

    (callbacks.on_closed)(callbacks.user_data);
    Ok(())
}

#[no_mangle]
pub extern "C" fn russh_write(ptr: *mut SessionHandle, data: *const u8, len: usize) {
    let handle = unsafe { &*ptr };
    let data = unsafe { std::slice::from_raw_parts(data, len).to_vec() };
    let tx = handle.tx.clone();
    RUNTIME.spawn(async move {
        let _ = tx.send(SessionCommand::Write(data)).await;
    });
}

#[no_mangle]
pub extern "C" fn russh_resize(ptr: *mut SessionHandle, cols: c_int, rows: c_int) {
    let handle = unsafe { &*ptr };
    let tx = handle.tx.clone();
    RUNTIME.spawn(async move {
        let _ = tx.send(SessionCommand::Resize(cols as u32, rows as u32)).await;
    });
}

#[no_mangle]
pub extern "C" fn russh_close(ptr: *mut SessionHandle) {
    if !ptr.is_null() {
        let handle = unsafe { Box::from_raw(ptr) };
        let tx = handle.tx.clone();
        RUNTIME.spawn(async move {
            let _ = tx.send(SessionCommand::Close).await;
        });
    }
}

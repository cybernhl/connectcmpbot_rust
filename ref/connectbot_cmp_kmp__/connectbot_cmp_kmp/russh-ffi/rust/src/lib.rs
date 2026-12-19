use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::{JavaVM, JNIEnv};
use jni::sys::{jint, jlong};
use std::sync::Arc;
use tokio::sync::mpsc;
use russh::*;
use russh::client::Config;
use std::time::Duration;
use once_cell::sync::Lazy;
use log::error;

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

#[no_mangle]
pub extern "system" fn Java_org_connectbot_ssh_ffi_RusshSession_nativeConnect(
    mut env: JNIEnv,
    _class: JClass,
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
        if let Err(e) = run_ssh(host, port as u16, user, password, callback, java_vm, &mut rx, cols as u32, rows as u32).await {
            error!("SSH error: {:?}", e);
        }
    });

    let handle = Box::new(SessionHandle { tx });
    Box::into_raw(handle) as jlong
}

async fn run_ssh(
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
        call_error(&java_vm, &callback, "Authentication failed");
        return Ok(());
    }

    let mut channel = session.channel_open_session().await?;
    channel.request_pty(false, "xterm-256color", cols, rows, 0, 0, &[]).await?;
    channel.request_shell(false).await?;

    call_on_connected(&java_vm, &callback);

    loop {
        tokio::select! {
            msg = channel.wait() => {
                match msg {
                    Some(ChannelMsg::Data { data }) => {
                        call_on_data(&java_vm, &callback, &data);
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

    call_on_closed(&java_vm, &callback);
    Ok(())
}

fn call_on_connected(jvm: &JavaVM, callback: &GlobalRef) {
    if let Ok(mut env) = jvm.attach_current_thread() {
        let _ = env.call_method(callback, "onConnected", "()V", &[]);
    }
}

fn call_on_data(jvm: &JavaVM, callback: &GlobalRef, data: &[u8]) {
    if let Ok(mut env) = jvm.attach_current_thread() {
        if let Ok(j_data) = env.byte_array_from_slice(data) {
            let _ = env.call_method(callback, "onData", "([B)V", &[JValue::from(&j_data)]);
        }
    }
}

fn call_error(jvm: &JavaVM, callback: &GlobalRef, msg: &str) {
    if let Ok(mut env) = jvm.attach_current_thread() {
        if let Ok(j_msg) = env.new_string(msg) {
            let _ = env.call_method(callback, "onError", "(Ljava/lang/String;)V", &[JValue::from(&j_msg)]);
        }
    }
}

fn call_on_closed(jvm: &JavaVM, callback: &GlobalRef) {
    if let Ok(mut env) = jvm.attach_current_thread() {
        let _ = env.call_method(callback, "onClosed", "()V", &[]);
    }
}

#[no_mangle]
pub extern "system" fn Java_org_connectbot_ssh_ffi_RusshSession_nativeWrite(
    mut env: JNIEnv,
    _class: JClass,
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

#[no_mangle]
pub extern "system" fn Java_org_connectbot_ssh_ffi_RusshSession_nativeResize(
    _env: JNIEnv,
    _class: JClass,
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

#[no_mangle]
pub extern "system" fn Java_org_connectbot_ssh_ffi_RusshSession_nativeClose(
    _env: JNIEnv,
    _class: JClass,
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

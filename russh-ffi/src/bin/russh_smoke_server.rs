//! Minimal russh SSH server for CI smoke tests.
//! Usage: russh_smoke_server <port>
//! Accepts user "demo" / password "smoke-pass" (password and
//! keyboard-interactive), any publickey, PTY + shell, echoes input
//! prefixed with "SMOKE-ECHO:" and greets with "SMOKE-OK".
//! Also: exec (SMOKE-EXEC:<cmd> + exit 0; "exit-7" exits 7,
//! "signal-wait" stays open until a signal request arrives, then
//! SMOKE-SIGNAL:<name> + exit 0), env (recorded per channel and
//! echoed by exec as SMOKE-ENV:<name>=<value>; name "SMOKE_REJECT"
//! is refused), subsystem "smoke-sub", agent forwarding request,
//! direct-tcpip (jump / local / dynamic forwarding) and
//! tcpip_forward (remote forwarding), so cbssh/russh capability
//! smoke tests can run against it.

use std::collections::{HashMap, HashSet};
use std::sync::Arc;

use russh::server::{Auth, ChannelOpenHandle, Msg, Response, Server as _, Session};
use russh::{Channel, ChannelId, Pty};
use tokio::net::{TcpListener, TcpStream};

#[derive(Default)]
struct SmokeServer {
    forwards: Arc<std::sync::Mutex<HashMap<u32, tokio::task::JoinHandle<()>>>>,
}

struct SmokeHandler {
    forwards: Arc<std::sync::Mutex<HashMap<u32, tokio::task::JoinHandle<()>>>>,
    // russh server 對每個 channel 同時送 ChannelMsg::Data 與呼叫
    // handler.data()；echo 只能對 session channel 做，否則會污染
    // direct-tcpip（jump/forwarding）的串流。
    session_channels: HashSet<ChannelId>,
    envs: HashMap<ChannelId, Vec<(String, String)>>,
}

impl russh::server::Server for SmokeServer {
    type Handler = SmokeHandler;
    fn new_client(&mut self, _peer: Option<std::net::SocketAddr>) -> SmokeHandler {
        SmokeHandler {
            forwards: self.forwards.clone(),
            session_channels: HashSet::new(),
            envs: HashMap::new(),
        }
    }
    fn handle_session_error(&mut self, error: <Self::Handler as russh::server::Handler>::Error) {
        eprintln!("smoke server session error: {error:#?}");
    }
}

impl russh::server::Handler for SmokeHandler {
    type Error = russh::Error;

    async fn auth_password(&mut self, user: &str, password: &str) -> Result<Auth, Self::Error> {
        if user == "demo" && password == "smoke-pass" {
            Ok(Auth::Accept)
        } else {
            Ok(Auth::reject())
        }
    }

    async fn auth_keyboard_interactive(
        &mut self,
        user: &str,
        _submethods: &str,
        response: Option<Response<'_>>,
    ) -> Result<Auth, Self::Error> {
        if user != "demo" {
            return Ok(Auth::reject());
        }
        match response {
            None => Ok(Auth::Partial {
                name: "smoke".into(),
                instructions: "enter smoke password".into(),
                prompts: vec![("Password: ".into(), false)].into(),
            }),
            Some(mut response) => {
                let answer = response.next().unwrap_or_default();
                if answer.as_ref() == b"smoke-pass" {
                    Ok(Auth::Accept)
                } else {
                    Ok(Auth::reject())
                }
            }
        }
    }

    async fn auth_publickey(
        &mut self,
        _user: &str,
        _key: russh::server::VerifiedPublicKey<'_>,
    ) -> Result<Auth, Self::Error> {
        Ok(Auth::Accept)
    }

    async fn channel_open_session(
        &mut self,
        channel: Channel<Msg>,
        reply: ChannelOpenHandle,
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        self.session_channels.insert(channel.id());
        reply.accept().await;
        Ok(())
    }

    async fn channel_open_direct_tcpip(
        &mut self,
        channel: Channel<Msg>,
        host_to_connect: &str,
        port_to_connect: u32,
        _originator_address: &str,
        _originator_port: u32,
        reply: ChannelOpenHandle,
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        match TcpStream::connect((host_to_connect, port_to_connect as u16)).await {
            Ok(mut stream) => {
                reply.accept().await;
                tokio::spawn(async move {
                    let mut channel_stream = channel.into_stream();
                    let _ =
                        tokio::io::copy_bidirectional(&mut stream, &mut channel_stream).await;
                });
            }
            Err(e) => {
                eprintln!("direct-tcpip connect {host_to_connect}:{port_to_connect} failed: {e}");
                reply.reject(russh::ChannelOpenFailure::ConnectFailed).await;
            }
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    async fn pty_request(
        &mut self,
        channel: ChannelId,
        _term: &str,
        _col_width: u32,
        _row_height: u32,
        _pix_width: u32,
        _pix_height: u32,
        _modes: &[(Pty, u32)],
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        let _ = session.channel_success(channel);
        Ok(())
    }

    async fn shell_request(
        &mut self,
        channel: ChannelId,
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        let _ = session.channel_success(channel);
        session.data(channel, "SMOKE-OK\r\n".as_bytes().to_vec())?;
        Ok(())
    }

    async fn exec_request(
        &mut self,
        channel: ChannelId,
        data: &[u8],
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        let _ = session.channel_success(channel);
        let command = String::from_utf8_lossy(data).into_owned();
        if command == "signal-wait" {
            // Stay open; the signal handler finishes this channel.
            session.data(channel, "SMOKE-WAITING\r\n".as_bytes().to_vec())?;
            return Ok(());
        }
        let mut out = format!("SMOKE-EXEC:{command}\r\n").into_bytes();
        if let Some(envs) = self.envs.get(&channel) {
            for (name, value) in envs {
                out.extend_from_slice(format!("SMOKE-ENV:{name}={value}\r\n").as_bytes());
            }
        }
        session.data(channel, out)?;
        let exit_status = if command == "exit-7" { 7 } else { 0 };
        session.exit_status_request(channel, exit_status)?;
        session.eof(channel)?;
        session.close(channel)?;
        Ok(())
    }

    async fn env_request(
        &mut self,
        channel: ChannelId,
        variable_name: &str,
        variable_value: &str,
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        if variable_name == "SMOKE_REJECT" {
            let _ = session.channel_failure(channel);
            return Ok(());
        }
        self.envs
            .entry(channel)
            .or_default()
            .push((variable_name.to_string(), variable_value.to_string()));
        let _ = session.channel_success(channel);
        Ok(())
    }

    async fn signal(
        &mut self,
        channel: ChannelId,
        signal_name: russh::Sig,
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        let name = match &signal_name {
            russh::Sig::Custom(custom) => custom.clone(),
            other => format!("{other:?}"),
        };
        session.data(
            channel,
            format!("SMOKE-SIGNAL:{name}\r\n").into_bytes(),
        )?;
        session.exit_status_request(channel, 0)?;
        session.eof(channel)?;
        session.close(channel)?;
        Ok(())
    }

    async fn subsystem_request(
        &mut self,
        channel: ChannelId,
        name: &str,
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        if name == "smoke-sub" {
            let _ = session.channel_success(channel);
            session.data(channel, "SMOKE-SUBSYSTEM\r\n".as_bytes().to_vec())?;
        } else {
            let _ = session.channel_failure(channel);
        }
        Ok(())
    }

    async fn agent_request(
        &mut self,
        _channel: ChannelId,
        _session: &mut Session,
    ) -> Result<bool, Self::Error> {
        Ok(true)
    }

    async fn tcpip_forward(
        &mut self,
        address: &str,
        port: &mut u32,
        session: &mut Session,
    ) -> Result<bool, Self::Error> {
        let listener = match TcpListener::bind((address, *port as u16)).await {
            Ok(listener) => listener,
            Err(e) => {
                eprintln!("tcpip_forward bind {address}:{port} failed: {e}");
                return Ok(false);
            }
        };
        let bound_port = listener.local_addr()?.port() as u32;
        *port = bound_port;
        let handle = session.handle();
        let bind_address = address.to_string();
        let task = tokio::spawn(async move {
            loop {
                let (mut stream, peer) = match listener.accept().await {
                    Ok(pair) => pair,
                    Err(_) => break,
                };
                let handle = handle.clone();
                let bind_address = bind_address.clone();
                tokio::spawn(async move {
                    match handle
                        .channel_open_forwarded_tcpip(
                            bind_address,
                            bound_port,
                            peer.ip().to_string(),
                            peer.port() as u32,
                        )
                        .await
                    {
                        Ok(channel) => {
                            let mut channel_stream = channel.into_stream();
                            let _ = tokio::io::copy_bidirectional(
                                &mut stream,
                                &mut channel_stream,
                            )
                            .await;
                        }
                        Err(e) => eprintln!("forwarded-tcpip open failed: {e:?}"),
                    }
                });
            }
        });
        self.forwards.lock().unwrap().insert(bound_port, task);
        Ok(true)
    }

    async fn cancel_tcpip_forward(
        &mut self,
        _address: &str,
        port: u32,
        _session: &mut Session,
    ) -> Result<bool, Self::Error> {
        if let Some(task) = self.forwards.lock().unwrap().remove(&port) {
            task.abort();
            Ok(true)
        } else {
            Ok(false)
        }
    }

    async fn data(
        &mut self,
        channel: ChannelId,
        data: &[u8],
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        if !self.session_channels.contains(&channel) {
            return Ok(());
        }
        let mut out = b"SMOKE-ECHO:".to_vec();
        out.extend_from_slice(data);
        session.data(channel, out)?;
        Ok(())
    }
}

#[tokio::main]
async fn main() {
    let port: u16 = std::env::args()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(2222);
    // russh 0.67 起 Config 為 non-exhaustive，不可用 struct expression。
    let mut config = russh::server::Config::default();
    config.auth_rejection_time = std::time::Duration::from_millis(100);
    config.auth_rejection_time_initial = Some(std::time::Duration::from_millis(0));
    config.keys = vec![
        russh::keys::PrivateKey::random(&mut rand::rng(), russh::keys::Algorithm::Ed25519)
            .expect("host key"),
    ];
    let socket = TcpListener::bind(("0.0.0.0", port)).await.expect("bind");
    println!("SMOKE-SERVER-LISTENING {port}");
    let mut server = SmokeServer::default();
    server
        .run_on_socket(Arc::new(config), &socket)
        .await
        .expect("server run");
}

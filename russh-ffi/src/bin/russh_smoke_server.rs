//! Minimal russh SSH server for CI smoke tests.
//! Usage: russh_smoke_server <port> [cert-dir]
//!
//! With cert-dir (批四 certificate mode): deterministic test-only
//! Ed25519 CA/host/user keys (fixed seeds below, smoke only, never
//! real credentials), host certificate for principals
//! 127.0.0.1/localhost, and certificate-only user auth (password /
//! keyboard-interactive / plain publickey all rejected, so a passing
//! login proves the certificate path). Material for the client is
//! written into cert-dir: user_key (OpenSSH private), user_key.pub,
//! user_key-cert.pub, ca.pub, host_key-cert.pub, user_seed.hex.
//! Exec "agent-sign" (both modes) opens an agent channel to the
//! client, lists identities, requests a signature over
//! "smoke-agent-data" and verifies it for Ed25519 identities:
//! SMOKE-AGENT-IDENTITIES:<n> then SMOKE-AGENT-SIGN-OK, or
//! SMOKE-AGENT-SIGN-UNVERIFIED:<algo> for other algorithms (iOS
//! dummy signer), or SMOKE-AGENT-UNAVAILABLE when no agent channel.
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
//! smoke tests can run against it. Batch 6: x11-req (cookie recorded;
//! exec "x11-echo:<real-cookie-hex>" opens an x11 channel, sends an
//! X11 setup packet carrying the fake cookie plus a payload, and
//! verifies the echo came back with the real cookie swapped in;
//! exec "x11-echo-plain" sends a plain payload), direct-streamlocal
//! and streamlocal-forward (Unix socket forwarding, unix only).

use std::collections::{HashMap, HashSet};
use std::sync::Arc;

use russh::server::{Auth, ChannelOpenHandle, Msg, Response, Server as _, Session};
use russh::{Channel, ChannelId, Pty};
use tokio::net::{TcpListener, TcpStream};

#[derive(Clone)]
struct SmokeServer {
    forwards: Arc<std::sync::Mutex<HashMap<u32, tokio::task::JoinHandle<()>>>>,
    streamlocal_forwards: Arc<std::sync::Mutex<HashMap<String, tokio::task::JoinHandle<()>>>>,
    /// Fake X11 cookie from the latest x11-req (batch 6).
    x11_cookie: Arc<std::sync::Mutex<Option<String>>>,
    fs: Arc<std::sync::Mutex<SmokeFs>>,
    /// Certificate mode: only certificate auth for user "demo".
    cert_mode: bool,
    /// Trusted user-cert CA fingerprint (SHA256:...), cert mode only.
    trusted_ca_fingerprint: Option<String>,
}

struct SmokeHandler {
    forwards: Arc<std::sync::Mutex<HashMap<u32, tokio::task::JoinHandle<()>>>>,
    streamlocal_forwards: Arc<std::sync::Mutex<HashMap<String, tokio::task::JoinHandle<()>>>>,
    x11_cookie: Arc<std::sync::Mutex<Option<String>>>,
    fs: Arc<std::sync::Mutex<SmokeFs>>,
    cert_mode: bool,
    trusted_ca_fingerprint: Option<String>,
    // russh server 對每個 channel 同時送 ChannelMsg::Data 與呼叫
    // handler.data()；echo 只能對 session channel 做，否則會污染
    // direct-tcpip（jump/forwarding）的串流。
    session_channels: HashSet<ChannelId>,
    envs: HashMap<ChannelId, Vec<(String, String)>>,
    /// Parked session channels so subsystem "sftp" can take the
    /// Channel object and hand it to russh-sftp server::run.
    channels: HashMap<ChannelId, Channel<Msg>>,
    /// Channels handed to SFTP: data() must not echo their bytes.
    sftp_channels: HashSet<ChannelId>,
}

impl russh::server::Server for SmokeServer {
    type Handler = SmokeHandler;
    fn new_client(&mut self, _peer: Option<std::net::SocketAddr>) -> SmokeHandler {
        SmokeHandler {
            forwards: self.forwards.clone(),
            streamlocal_forwards: self.streamlocal_forwards.clone(),
            x11_cookie: self.x11_cookie.clone(),
            fs: self.fs.clone(),
            cert_mode: self.cert_mode,
            trusted_ca_fingerprint: self.trusted_ca_fingerprint.clone(),
            session_channels: HashSet::new(),
            envs: HashMap::new(),
            channels: HashMap::new(),
            sftp_channels: HashSet::new(),
        }
    }
    fn handle_session_error(&mut self, error: <Self::Handler as russh::server::Handler>::Error) {
        eprintln!("smoke server session error: {error:#?}");
    }
}

impl russh::server::Handler for SmokeHandler {
    type Error = russh::Error;

    async fn auth_password(&mut self, user: &str, password: &str) -> Result<Auth, Self::Error> {
        if !self.cert_mode && user == "demo" && password == "smoke-pass" {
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
        if self.cert_mode || user != "demo" {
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
        // Certificate mode rejects plain keys so only the
        // certificate path can log in.
        if self.cert_mode {
            Ok(Auth::reject())
        } else {
            Ok(Auth::Accept)
        }
    }

    async fn auth_openssh_certificate(
        &mut self,
        user: &str,
        certificate: &russh::keys::Certificate,
    ) -> Result<Auth, Self::Error> {
        // russh already checked cert type/validity/CA signature over
        // the cert and private-key ownership; the handler checks the
        // trusted CA, principal and critical options.
        let ca_fingerprint = russh::keys::PublicKey::new(
            certificate.signature_key().clone(),
            "",
        )
        .fingerprint(russh::keys::HashAlg::Sha256)
        .to_string();
        let trusted = self
            .trusted_ca_fingerprint
            .as_deref()
            .is_some_and(|expected| expected == ca_fingerprint);
        if user == "demo"
            && trusted
            && certificate
                .valid_principals()
                .iter()
                .any(|principal| principal == "demo")
            && certificate.critical_options().is_empty()
        {
            Ok(Auth::Accept)
        } else {
            eprintln!(
                "smoke server: certificate auth rejected user={user} ca={ca_fingerprint} principals={:?}",
                certificate.valid_principals()
            );
            Ok(Auth::reject())
        }
    }

    async fn channel_open_session(
        &mut self,
        channel: Channel<Msg>,
        reply: ChannelOpenHandle,
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        self.session_channels.insert(channel.id());
        self.channels.insert(channel.id(), channel);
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
        if command == "x11-echo-plain" || command.starts_with("x11-echo:") {
            // Spawn: opening the x11 channel from inside the handler
            // would deadlock the session loop (same as agent-sign).
            let handle = session.handle();
            let fake_cookie = self.x11_cookie.lock().unwrap().clone();
            tokio::spawn(async move {
                x11_echo_exec(handle, channel, command, fake_cookie).await;
            });
            return Ok(());
        }
        if command == "agent-sign" {
            // Spawn: opening the agent channel from inside the
            // handler would deadlock the session loop.
            let handle = session.handle();
            tokio::spawn(async move {
                agent_sign_exec(handle, channel).await;
            });
            return Ok(());
        }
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
        } else if name == "sftp" {
            match self.channels.remove(&channel) {
                Some(sftp_channel) => {
                    self.sftp_channels.insert(channel);
                    let _ = session.channel_success(channel);
                    let handler = SmokeSftpHandler {
                        fs: self.fs.clone(),
                        handles: HashMap::new(),
                        next_handle: 0,
                    };
                    russh_sftp::server::run(sftp_channel.into_stream(), handler).await;
                }
                None => {
                    let _ = session.channel_failure(channel);
                }
            }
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

    /// Batch 6 X11: record the fake cookie, accept the request.
    async fn x11_request(
        &mut self,
        channel: ChannelId,
        _single_connection: bool,
        x11_auth_protocol: &str,
        x11_auth_cookie: &str,
        _x11_screen_number: u32,
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        if x11_auth_protocol == "MIT-MAGIC-COOKIE-1" && !x11_auth_cookie.is_empty() {
            *self.x11_cookie.lock().unwrap() = Some(x11_auth_cookie.to_string());
            let _ = session.channel_success(channel);
        } else {
            let _ = session.channel_failure(channel);
        }
        Ok(())
    }

    /// Batch 6 direct-streamlocal: connect the Unix socket and relay.
    async fn channel_open_direct_streamlocal(
        &mut self,
        channel: Channel<Msg>,
        socket_path: &str,
        reply: ChannelOpenHandle,
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        #[cfg(unix)]
        {
            match tokio::net::UnixStream::connect(socket_path).await {
                Ok(mut stream) => {
                    reply.accept().await;
                    tokio::spawn(async move {
                        let mut channel_stream = channel.into_stream();
                        let _ =
                            tokio::io::copy_bidirectional(&mut stream, &mut channel_stream).await;
                    });
                }
                Err(e) => {
                    eprintln!("direct-streamlocal connect {socket_path} failed: {e}");
                    reply.reject(russh::ChannelOpenFailure::ConnectFailed).await;
                }
            }
        }
        #[cfg(not(unix))]
        {
            let _ = channel;
            eprintln!("direct-streamlocal {socket_path}: unix sockets unsupported here");
            reply.reject(russh::ChannelOpenFailure::ConnectFailed).await;
        }
        Ok(())
    }

    /// Batch 6 streamlocal-forward: listen on the Unix socket,
    /// relay accepted connections over forwarded-streamlocal.
    async fn streamlocal_forward(
        &mut self,
        socket_path: &str,
        session: &mut Session,
    ) -> Result<bool, Self::Error> {
        #[cfg(unix)]
        {
            let listener = match tokio::net::UnixListener::bind(socket_path) {
                Ok(listener) => listener,
                Err(e) => {
                    eprintln!("streamlocal_forward bind {socket_path} failed: {e}");
                    return Ok(false);
                }
            };
            let handle = session.handle();
            let path = socket_path.to_string();
            let task = tokio::spawn(async move {
                loop {
                    let (mut stream, _addr) = match listener.accept().await {
                        Ok(pair) => pair,
                        Err(_) => break,
                    };
                    let handle = handle.clone();
                    let path = path.clone();
                    tokio::spawn(async move {
                        match handle.channel_open_forwarded_streamlocal(path.clone()).await {
                            Ok(channel) => {
                                let mut channel_stream = channel.into_stream();
                                let _ = tokio::io::copy_bidirectional(
                                    &mut stream,
                                    &mut channel_stream,
                                )
                                .await;
                            }
                            Err(e) => {
                                eprintln!("forwarded-streamlocal open {path} failed: {e:?}")
                            }
                        }
                    });
                }
            });
            self.streamlocal_forwards
                .lock()
                .unwrap()
                .insert(socket_path.to_string(), task);
            Ok(true)
        }
        #[cfg(not(unix))]
        {
            let _ = session;
            eprintln!("streamlocal_forward {socket_path}: unix sockets unsupported here");
            Ok(false)
        }
    }

    async fn cancel_streamlocal_forward(
        &mut self,
        socket_path: &str,
        _session: &mut Session,
    ) -> Result<bool, Self::Error> {
        if let Some(task) = self.streamlocal_forwards.lock().unwrap().remove(socket_path) {
            task.abort();
            let _ = std::fs::remove_file(socket_path);
            Ok(true)
        } else {
            Ok(false)
        }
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
        if !self.session_channels.contains(&channel)
            || self.sftp_channels.contains(&channel)
        {
            return Ok(());
        }
        let mut out = b"SMOKE-ECHO:".to_vec();
        out.extend_from_slice(data);
        session.data(channel, out)?;
        Ok(())
    }
}

fn ssh_string(out: &mut Vec<u8>, data: &[u8]) {
    out.extend_from_slice(&(data.len() as u32).to_be_bytes());
    out.extend_from_slice(data);
}

fn read_ssh_string<'a>(data: &'a [u8], pos: &mut usize) -> Option<&'a [u8]> {
    let len = u32::from_be_bytes(data.get(*pos..*pos + 4)?.try_into().ok()?) as usize;
    *pos += 4;
    let value = data.get(*pos..*pos + len)?;
    *pos += len;
    Some(value)
}

async fn read_agent_frame(
    channel: &mut Channel<Msg>,
    buffer: &mut Vec<u8>,
) -> Option<Vec<u8>> {
    loop {
        if buffer.len() >= 4 {
            let len = u32::from_be_bytes(buffer[..4].try_into().unwrap()) as usize;
            if buffer.len() >= 4 + len {
                let frame = buffer[4..4 + len].to_vec();
                buffer.drain(..4 + len);
                return Some(frame);
            }
        }
        match tokio::time::timeout(std::time::Duration::from_secs(10), channel.wait()).await {
            Ok(Some(russh::ChannelMsg::Data { data })) => buffer.extend_from_slice(&data),
            Ok(Some(_)) => continue,
            _ => return None,
        }
    }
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

/// Exec "x11-echo:<real-cookie-hex>" / "x11-echo-plain" (batch 6):
/// open an x11 channel to the client (relayed to its local X echo
/// server), send a payload and verify the echo. The cookie form
/// sends an X11 setup packet carrying the fake cookie recorded from
/// x11-req and checks the echoed setup carries the real cookie.
async fn x11_echo_exec(
    handle: russh::server::Handle,
    channel: ChannelId,
    command: String,
    fake_cookie: Option<String>,
) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let result: Result<String, String> = async {
        let x11 = handle
            .channel_open_x11("127.0.0.1", 6000)
            .await
            .map_err(|e| format!("SMOKE-X11-UNAVAILABLE {e:?}"))?;
        let mut stream = x11.into_stream();
        if command == "x11-echo-plain" {
            stream
                .write_all(b"ping-x11-plain")
                .await
                .map_err(|e| format!("x11 write failed: {e}"))?;
            let mut buf = vec![0u8; "ping-x11-plain".len()];
            tokio::time::timeout(
                std::time::Duration::from_secs(10),
                stream.read_exact(&mut buf),
            )
            .await
            .map_err(|_| "x11 echo timed out".to_string())?
            .map_err(|e| format!("x11 read failed: {e}"))?;
            if buf == b"ping-x11-plain" {
                return Ok("SMOKE-X11-ECHO-OK".to_string());
            }
            return Err(format!(
                "SMOKE-X11-ECHO-MISMATCH {:?}",
                String::from_utf8_lossy(&buf)
            ));
        }
        let real_hex = command.strip_prefix("x11-echo:").unwrap_or_default();
        let real = hex_decode(real_hex).ok_or("bad real cookie hex")?;
        let fake = fake_cookie
            .as_deref()
            .and_then(hex_decode)
            .ok_or("SMOKE-X11-NO-COOKIE (x11-req not recorded)")?;
        // Little-endian X11 setup: 'l', pad, 11.0, auth name/data.
        let mut packet = vec![0x6c, 0, 11, 0, 0, 0];
        packet.extend_from_slice(&18u16.to_le_bytes());
        packet.extend_from_slice(&(fake.len() as u16).to_le_bytes());
        packet.extend_from_slice(&0u16.to_le_bytes());
        packet.extend_from_slice(b"MIT-MAGIC-COOKIE-1");
        packet.extend_from_slice(&[0, 0]);
        packet.extend_from_slice(&fake);
        packet.extend_from_slice(b"ping-x11");
        stream
            .write_all(&packet)
            .await
            .map_err(|e| format!("x11 write failed: {e}"))?;
        let mut buf = vec![0u8; packet.len()];
        tokio::time::timeout(
            std::time::Duration::from_secs(10),
            stream.read_exact(&mut buf),
        )
        .await
        .map_err(|_| "x11 echo timed out".to_string())?
        .map_err(|e| format!("x11 read failed: {e}"))?;
        let cookie_at = 32..32 + real.len();
        if buf[cookie_at.clone()] == real[..] && &buf[packet.len() - 8..] == b"ping-x11" {
            Ok("SMOKE-X11-COOKIE-SWAP-OK".to_string())
        } else if buf[cookie_at] == fake[..] {
            Err("SMOKE-X11-COOKIE-NOT-SWAPPED".to_string())
        } else {
            Err("SMOKE-X11-ECHO-MISMATCH".to_string())
        }
    }
    .await;
    let out = match result {
        Ok(marker) => marker,
        Err(message) => message,
    };
    let _ = handle.data(channel, format!("{out}\r\n").into_bytes()).await;
    let _ = handle.exit_status_request(channel, 0).await;
    let _ = handle.eof(channel).await;
    let _ = handle.close(channel).await;
}

/// Exec "agent-sign": ask the client's forwarded agent to sign
/// "smoke-agent-data" with its first identity and verify Ed25519.
async fn agent_sign_exec(handle: russh::server::Handle, channel: ChannelId) {
    let mut out = String::new();
    let result: Result<String, String> = async {
        let mut agent = handle
            .channel_open_agent()
            .await
            .map_err(|_| "SMOKE-AGENT-UNAVAILABLE".to_string())?;
        let mut buffer: Vec<u8> = Vec::new();
        // Request identities (11).
        let mut frame = Vec::new();
        ssh_string(&mut frame, &[11]);
        agent
            .data(std::io::Cursor::new(frame))
            .await
            .map_err(|e| format!("agent identities send failed: {e:?}"))?;
        let reply = read_agent_frame(&mut agent, &mut buffer)
            .await
            .ok_or("agent identities reply missing")?;
        if reply.first() != Some(&12) {
            return Err(format!("agent identities reply type {:?}", reply.first()));
        }
        let count = u32::from_be_bytes(
            reply
                .get(1..5)
                .ok_or("agent identities reply truncated")?
                .try_into()
                .unwrap(),
        );
        out.push_str(&format!("SMOKE-AGENT-IDENTITIES:{count}\r\n"));
        if count == 0 {
            return Err("agent has no identities".into());
        }
        let mut pos = 5;
        let key_blob = read_ssh_string(&reply, &mut pos)
            .ok_or("agent identity blob truncated")?
            .to_vec();
        let mut blob_pos = 0;
        let algo = String::from_utf8_lossy(
            read_ssh_string(&key_blob, &mut blob_pos).ok_or("agent identity algo truncated")?,
        )
        .into_owned();
        // Sign request (13): key blob, data, flags.
        let mut request = vec![13u8];
        ssh_string(&mut request, &key_blob);
        ssh_string(&mut request, b"smoke-agent-data");
        request.extend_from_slice(&0u32.to_be_bytes());
        let mut frame = Vec::new();
        ssh_string(&mut frame, &request);
        agent
            .data(std::io::Cursor::new(frame))
            .await
            .map_err(|e| format!("agent sign send failed: {e:?}"))?;
        let reply = read_agent_frame(&mut agent, &mut buffer)
            .await
            .ok_or("agent sign reply missing")?;
        if reply.first() != Some(&14) {
            return Err(format!("agent sign reply type {:?}", reply.first()));
        }
        let mut pos = 1;
        let signature_blob = read_ssh_string(&reply, &mut pos)
            .ok_or("agent signature truncated")?
            .to_vec();
        let _ = agent.eof().await;
        let _ = agent.close().await;
        if algo != "ssh-ed25519" {
            return Ok(format!("SMOKE-AGENT-SIGN-UNVERIFIED:{algo}"));
        }
        // Verify: key blob = string("ssh-ed25519") + string(pubkey),
        // signature blob = string("ssh-ed25519") + string(signature).
        let pubkey = read_ssh_string(&key_blob, &mut blob_pos)
            .ok_or("agent identity pubkey truncated")?;
        let mut sig_pos = 0;
        let _sig_algo = read_ssh_string(&signature_blob, &mut sig_pos)
            .ok_or("agent signature algo truncated")?;
        let signature = read_ssh_string(&signature_blob, &mut sig_pos)
            .ok_or("agent signature bytes truncated")?;
        let verifying = ed25519_dalek::VerifyingKey::from_bytes(
            pubkey.try_into().map_err(|_| "agent pubkey length")?,
        )
        .map_err(|_| "agent pubkey invalid")?;
        let signature = ed25519_dalek::Signature::from_bytes(
            signature.try_into().map_err(|_| "agent signature length")?,
        );
        use ed25519_dalek::Verifier as _;
        verifying
            .verify(b"smoke-agent-data", &signature)
            .map_err(|_| "agent signature verification failed")?;
        Ok("SMOKE-AGENT-SIGN-OK".to_string())
    }
    .await;
    match result {
        Ok(marker) => out.push_str(&format!("{marker}\r\n")),
        Err(message) if message.starts_with("SMOKE-AGENT-") => {
            out.push_str(&format!("{message}\r\n"))
        }
        Err(message) => out.push_str(&format!("SMOKE-AGENT-ERROR:{message}\r\n")),
    }
    let _ = handle.data(channel, out.into_bytes()).await;
    let _ = handle.exit_status_request(channel, 0).await;
    let _ = handle.eof(channel).await;
    let _ = handle.close(channel).await;
}

/// Deterministic test-only certificate material (fixed seeds; smoke
/// only). Determinism lets Android/iOS tests embed the user
/// certificate and seed while the host server regenerates the same
/// CA/host/user keys every run.
struct CertMaterial {
    host_key: russh::keys::PrivateKey,
    host_certificate: russh::keys::Certificate,
    ca_fingerprint: String,
    files: Vec<(&'static str, String)>,
}

fn keypair_from_seed(seed_byte: u8) -> russh::keys::PrivateKey {
    let keypair =
        russh::keys::ssh_key::private::Ed25519Keypair::from_seed(&[seed_byte; 32]);
    russh::keys::PrivateKey::new(
        russh::keys::ssh_key::private::KeypairData::Ed25519(keypair),
        "russh-smoke-test-only",
    )
    .expect("smoke private key")
}

fn build_cert_material() -> CertMaterial {
    use russh::keys::ssh_key::certificate::{Builder, CertType};
    // Test-only fixed seeds (CA/host/user). Never real credentials.
    let ca_key = keypair_from_seed(0xC1);
    let host_key = keypair_from_seed(0x40);
    let user_key = keypair_from_seed(0x55);
    let valid_after = 0u64;
    let valid_before = 4_102_444_800u64; // 2100-01-01

    let mut host_builder = Builder::new_with_random_nonce(
        &mut rand::rng(),
        host_key.public_key().key_data().clone(),
        valid_after,
        valid_before,
    )
    .expect("host cert builder");
    host_builder.serial(1).expect("serial");
    host_builder.cert_type(CertType::Host).expect("cert type");
    host_builder.key_id("russh-smoke-host").expect("key id");
    host_builder.valid_principal("127.0.0.1").expect("principal");
    host_builder.valid_principal("localhost").expect("principal");
    let host_certificate = host_builder.sign(&ca_key).expect("host cert sign");

    let mut user_builder = Builder::new_with_random_nonce(
        &mut rand::rng(),
        user_key.public_key().key_data().clone(),
        valid_after,
        valid_before,
    )
    .expect("user cert builder");
    user_builder.serial(2).expect("serial");
    user_builder.cert_type(CertType::User).expect("cert type");
    user_builder.key_id("russh-smoke-user").expect("key id");
    user_builder.valid_principal("demo").expect("principal");
    let user_certificate = user_builder.sign(&ca_key).expect("user cert sign");

    let ca_fingerprint = ca_key
        .public_key()
        .fingerprint(russh::keys::HashAlg::Sha256)
        .to_string();
    let files = vec![
        (
            "user_key",
            user_key
                .to_openssh(russh::keys::ssh_key::LineEnding::LF)
                .expect("user key openssh")
                .to_string(),
        ),
        (
            "user_key.pub",
            user_key.public_key().to_openssh().expect("user pub"),
        ),
        (
            "user_key-cert.pub",
            user_certificate.to_openssh().expect("user cert"),
        ),
        ("ca.pub", ca_key.public_key().to_openssh().expect("ca pub")),
        (
            "host_key-cert.pub",
            host_certificate.to_openssh().expect("host cert"),
        ),
        ("user_seed.hex", "55".repeat(32)),
    ];
    CertMaterial {
        host_key,
        host_certificate,
        ca_fingerprint,
        files,
    }
}

#[tokio::main]
async fn main() {
    let port: u16 = std::env::args()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(2222);
    let cert_dir = std::env::args().nth(2);
    // russh 0.67 起 Config 為 non-exhaustive，不可用 struct expression。
    let mut config = russh::server::Config::default();
    config.auth_rejection_time = std::time::Duration::from_millis(100);
    config.auth_rejection_time_initial = Some(std::time::Duration::from_millis(0));
    let mut server = SmokeServer {
        forwards: Arc::new(std::sync::Mutex::new(HashMap::new())),
        streamlocal_forwards: Arc::new(std::sync::Mutex::new(HashMap::new())),
        x11_cookie: Arc::new(std::sync::Mutex::new(None)),
        fs: Arc::new(std::sync::Mutex::new(SmokeFs::new())),
        cert_mode: false,
        trusted_ca_fingerprint: None,
    };
    match &cert_dir {
        Some(dir) => {
            let material = build_cert_material();
            std::fs::create_dir_all(dir).expect("cert dir");
            for (name, contents) in &material.files {
                std::fs::write(format!("{dir}/{name}"), contents).expect("write cert material");
            }
            config.keys = vec![material.host_key];
            config.certificates = vec![material.host_certificate];
            server.cert_mode = true;
            server.trusted_ca_fingerprint = Some(material.ca_fingerprint);
            println!("SMOKE-SERVER-CERT-MODE {dir}");
        }
        None => {
            config.keys = vec![
                russh::keys::PrivateKey::random(
                    &mut rand::rng(),
                    russh::keys::Algorithm::Ed25519,
                )
                .expect("host key"),
            ];
        }
    }
    let socket = TcpListener::bind(("0.0.0.0", port)).await.expect("bind");
    println!("SMOKE-SERVER-LISTENING {port}");
    server
        .run_on_socket(Arc::new(config), &socket)
        .await
        .expect("server run");
}

// ---------------------------------------------------------------------------
// SFTP subsystem (批五): in-memory filesystem behind russh-sftp server
// Handler, so every platform smoke (JVM/Windows/macOS/Android/iOS)
// runs the same upload/download/list/stat/rename/remove round trip
// against the smoke server. The Linux CI job additionally runs both
// engines against a real OpenSSH sshd internal-sftp, so protocol
// bugs shared by russh-sftp client+server cannot hide here.
// The filesystem is shared across connections of one server process;
// tests use per-engine unique directories to avoid collisions.
// ---------------------------------------------------------------------------

use russh_sftp::protocol::{
    Attrs, Data, File, FileAttributes, Handle, Name, OpenFlags, SftpHandle, Status,
    StatusCode, Version,
};

#[derive(Clone)]
enum SmokeNode {
    File { data: Vec<u8>, attrs: FileAttributes },
    Dir { attrs: FileAttributes },
    Symlink { target: String, attrs: FileAttributes },
}

impl SmokeNode {
    fn attrs(&self) -> FileAttributes {
        let mut attrs = match self {
            SmokeNode::File { data, attrs } => {
                let mut attrs = attrs.clone();
                attrs.size = Some(data.len() as u64);
                attrs
            }
            SmokeNode::Dir { attrs } => attrs.clone(),
            SmokeNode::Symlink { target, attrs } => {
                let mut attrs = attrs.clone();
                attrs.size = Some(target.len() as u64);
                attrs
            }
        };
        attrs.uid = Some(1000);
        attrs.gid = Some(1000);
        attrs.atime = attrs.atime.or(Some(1_700_000_000));
        attrs.mtime = attrs.mtime.or(Some(1_700_000_000));
        attrs
    }

    fn attrs_mut(&mut self) -> &mut FileAttributes {
        match self {
            SmokeNode::File { attrs, .. } => attrs,
            SmokeNode::Dir { attrs } => attrs,
            SmokeNode::Symlink { attrs, .. } => attrs,
        }
    }
}

fn smoke_attrs(permissions: u32) -> FileAttributes {
    FileAttributes {
        permissions: Some(permissions),
        ..Default::default()
    }
}

struct SmokeFs {
    nodes: HashMap<String, SmokeNode>,
}

impl SmokeFs {
    fn new() -> Self {
        let mut nodes = HashMap::new();
        nodes.insert("/".to_string(), SmokeNode::Dir { attrs: smoke_attrs(0o040755) });
        Self { nodes }
    }

    /// Normalize to an absolute path (relative = under "/"), resolving
    /// "." and ".." lexically (symlinks resolved separately).
    fn normalize(path: &str) -> String {
        let mut parts: Vec<&str> = Vec::new();
        for part in path.split('/') {
            match part {
                "" | "." => {}
                ".." => {
                    parts.pop();
                }
                other => parts.push(other),
            }
        }
        format!("/{}", parts.join("/"))
    }

    fn parent(path: &str) -> String {
        match path.rfind('/') {
            Some(0) | None => "/".to_string(),
            Some(index) => path[..index].to_string(),
        }
    }

    /// Resolve symlinks (final component too when `follow_final`),
    /// bounded to avoid link loops.
    fn resolve(&self, path: &str, follow_final: bool) -> Result<String, StatusCode> {
        let mut current = Self::normalize(path);
        for _ in 0..16 {
            // Resolve the longest existing symlink prefix.
            let mut prefix = String::new();
            let mut resolved: Option<String> = None;
            let components: Vec<&str> =
                current.split('/').filter(|part| !part.is_empty()).collect();
            for (index, component) in components.iter().enumerate() {
                prefix.push('/');
                prefix.push_str(component);
                let is_final = index == components.len() - 1;
                if is_final && !follow_final {
                    break;
                }
                if let Some(SmokeNode::Symlink { target, .. }) = self.nodes.get(&prefix) {
                    let rest = components[index + 1..].join("/");
                    let base = if target.starts_with('/') {
                        target.clone()
                    } else {
                        format!("{}/{}", Self::parent(&prefix), target)
                    };
                    resolved = Some(Self::normalize(&format!("{base}/{rest}")));
                    break;
                }
            }
            match resolved {
                Some(next) => current = next,
                None => return Ok(current),
            }
        }
        Err(StatusCode::Failure)
    }

    fn get(&self, path: &str, follow_final: bool) -> Result<(&String, &SmokeNode), StatusCode> {
        // Leak-free lookup: resolve returns an owned path; find its key.
        let resolved = self.resolve(path, follow_final)?;
        self.nodes
            .get_key_value(&resolved)
            .ok_or(StatusCode::NoSuchFile)
    }

    fn require_parent_dir(&self, path: &str) -> Result<(), StatusCode> {
        let parent = Self::parent(path);
        match self.get(&parent, true) {
            Ok((_, SmokeNode::Dir { .. })) => Ok(()),
            Ok(_) => Err(StatusCode::Failure),
            Err(code) => Err(code),
        }
    }

    fn apply_attrs(node: &mut SmokeNode, attrs: &FileAttributes) {
        if let Some(size) = attrs.size {
            if let SmokeNode::File { data, .. } = node {
                data.resize(size as usize, 0);
            }
        }
        let target = node.attrs_mut();
        if attrs.uid.is_some() {
            target.uid = attrs.uid;
        }
        if attrs.gid.is_some() {
            target.gid = attrs.gid;
        }
        if let Some(permissions) = attrs.permissions {
            // Clients often send only permission bits (no file type);
            // keep the existing type bits in that case.
            target.permissions = Some(if permissions & 0xF000 == 0 {
                (target.permissions.unwrap_or(0) & 0xF000) | (permissions & 0x0FFF)
            } else {
                permissions
            });
        }
        if attrs.atime.is_some() {
            target.atime = attrs.atime;
        }
        if attrs.mtime.is_some() {
            target.mtime = attrs.mtime;
        }
    }
}

enum SmokeHandle {
    File(String),
    Dir { path: String, done: bool },
}

struct SmokeSftpHandler {
    fs: Arc<std::sync::Mutex<SmokeFs>>,
    handles: HashMap<String, SmokeHandle>,
    next_handle: u64,
}

impl SmokeSftpHandler {
    fn new_handle(&mut self, handle: SmokeHandle) -> SftpHandle {
        self.next_handle += 1;
        let id = format!("smoke-handle-{}", self.next_handle);
        self.handles.insert(id.clone(), handle);
        SftpHandle::from(id)
    }

    fn handle_path(&self, handle: &SftpHandle) -> Result<String, StatusCode> {
        match self.handles.get(&String::from_utf8_lossy(handle.as_bytes()).into_owned()) {
            Some(SmokeHandle::File(path)) => Ok(path.clone()),
            Some(SmokeHandle::Dir { path, .. }) => Ok(path.clone()),
            None => Err(StatusCode::Failure),
        }
    }
}

fn smoke_status(id: u32) -> Status {
    Status {
        id,
        status_code: StatusCode::Ok,
        error_message: "Ok".to_string(),
        language_tag: "en-US".to_string(),
    }
}

impl russh_sftp::server::Handler for SmokeSftpHandler {
    type Error = StatusCode;

    fn unimplemented(&self) -> Self::Error {
        StatusCode::OpUnsupported
    }

    async fn init(
        &mut self,
        _version: u32,
        _extensions: HashMap<String, String>,
    ) -> Result<Version, Self::Error> {
        Ok(Version::new())
    }

    async fn open(
        &mut self,
        id: u32,
        filename: String,
        pflags: OpenFlags,
        attrs: FileAttributes,
    ) -> Result<Handle, Self::Error> {
        let path = {
            let mut fs = self.fs.lock().unwrap();
            let normalized = SmokeFs::normalize(&filename);
            let resolved = fs.resolve(&normalized, true)?;
            match fs.nodes.get_mut(&resolved) {
                Some(SmokeNode::Dir { .. }) => return Err(StatusCode::Failure),
                Some(SmokeNode::File { data, .. }) => {
                    if pflags.contains(OpenFlags::CREATE | OpenFlags::EXCLUDE) {
                        return Err(StatusCode::Failure);
                    }
                    if pflags.contains(OpenFlags::TRUNCATE) {
                        data.clear();
                    }
                }
                Some(SmokeNode::Symlink { .. }) => return Err(StatusCode::Failure),
                None => {
                    if !pflags.contains(OpenFlags::CREATE) {
                        return Err(StatusCode::NoSuchFile);
                    }
                    fs.require_parent_dir(&resolved)?;
                    let mut file_attrs = smoke_attrs(0o100644);
                    if let Some(permissions) = attrs.permissions {
                        file_attrs.permissions =
                            Some(0o100000 | (permissions & 0x0FFF));
                    }
                    fs.nodes.insert(
                        resolved.clone(),
                        SmokeNode::File { data: Vec::new(), attrs: file_attrs },
                    );
                }
            }
            resolved
        };
        let handle = self.new_handle(SmokeHandle::File(path));
        Ok(Handle { id, handle })
    }

    async fn close(&mut self, id: u32, handle: SftpHandle) -> Result<Status, Self::Error> {
        self.handles
            .remove(&String::from_utf8_lossy(handle.as_bytes()).into_owned());
        Ok(smoke_status(id))
    }

    async fn read(
        &mut self,
        id: u32,
        handle: SftpHandle,
        offset: u64,
        len: u32,
    ) -> Result<Data, Self::Error> {
        let path = self.handle_path(&handle)?;
        let fs = self.fs.lock().unwrap();
        match fs.nodes.get(&path) {
            Some(SmokeNode::File { data, .. }) => {
                let start = offset as usize;
                if start >= data.len() {
                    return Err(StatusCode::Eof);
                }
                let end = (start + len as usize).min(data.len());
                Ok(Data { id, data: data[start..end].to_vec() })
            }
            _ => Err(StatusCode::Failure),
        }
    }

    async fn write(
        &mut self,
        id: u32,
        handle: SftpHandle,
        offset: u64,
        data: Vec<u8>,
    ) -> Result<Status, Self::Error> {
        let path = self.handle_path(&handle)?;
        let mut fs = self.fs.lock().unwrap();
        match fs.nodes.get_mut(&path) {
            Some(SmokeNode::File { data: file_data, .. }) => {
                let start = offset as usize;
                if start + data.len() > file_data.len() {
                    file_data.resize(start + data.len(), 0);
                }
                file_data[start..start + data.len()].copy_from_slice(&data);
                Ok(smoke_status(id))
            }
            _ => Err(StatusCode::Failure),
        }
    }

    async fn lstat(&mut self, id: u32, path: String) -> Result<Attrs, Self::Error> {
        let fs = self.fs.lock().unwrap();
        let (_, node) = fs.get(&path, false)?;
        Ok(Attrs { id, attrs: node.attrs() })
    }

    async fn stat(&mut self, id: u32, path: String) -> Result<Attrs, Self::Error> {
        let fs = self.fs.lock().unwrap();
        let (_, node) = fs.get(&path, true)?;
        Ok(Attrs { id, attrs: node.attrs() })
    }

    async fn fstat(&mut self, id: u32, handle: SftpHandle) -> Result<Attrs, Self::Error> {
        let path = self.handle_path(&handle)?;
        let fs = self.fs.lock().unwrap();
        match fs.nodes.get(&path) {
            Some(node) => Ok(Attrs { id, attrs: node.attrs() }),
            None => Err(StatusCode::NoSuchFile),
        }
    }

    async fn setstat(
        &mut self,
        id: u32,
        path: String,
        attrs: FileAttributes,
    ) -> Result<Status, Self::Error> {
        let mut fs = self.fs.lock().unwrap();
        let resolved = fs.resolve(&path, true)?;
        match fs.nodes.get_mut(&resolved) {
            Some(node) => {
                SmokeFs::apply_attrs(node, &attrs);
                Ok(smoke_status(id))
            }
            None => Err(StatusCode::NoSuchFile),
        }
    }

    async fn fsetstat(
        &mut self,
        id: u32,
        handle: SftpHandle,
        attrs: FileAttributes,
    ) -> Result<Status, Self::Error> {
        let path = self.handle_path(&handle)?;
        let mut fs = self.fs.lock().unwrap();
        match fs.nodes.get_mut(&path) {
            Some(node) => {
                SmokeFs::apply_attrs(node, &attrs);
                Ok(smoke_status(id))
            }
            None => Err(StatusCode::NoSuchFile),
        }
    }

    async fn opendir(&mut self, id: u32, path: String) -> Result<Handle, Self::Error> {
        let resolved = {
            let fs = self.fs.lock().unwrap();
            let (resolved, node) = fs.get(&path, true)?;
            if !matches!(node, SmokeNode::Dir { .. }) {
                return Err(StatusCode::Failure);
            }
            resolved.clone()
        };
        let handle = self.new_handle(SmokeHandle::Dir { path: resolved, done: false });
        Ok(Handle { id, handle })
    }

    async fn readdir(&mut self, id: u32, handle: SftpHandle) -> Result<Name, Self::Error> {
        let key = String::from_utf8_lossy(handle.as_bytes()).into_owned();
        let path = match self.handles.get_mut(&key) {
            Some(SmokeHandle::Dir { path, done }) => {
                if *done {
                    return Err(StatusCode::Eof);
                }
                *done = true;
                path.clone()
            }
            _ => return Err(StatusCode::Failure),
        };
        let fs = self.fs.lock().unwrap();
        let prefix = if path == "/" { "/".to_string() } else { format!("{path}/") };
        let mut files = vec![
            File::new(".", fs.nodes.get(&path).map(|n| n.attrs()).unwrap_or_default()),
            File::new("..", smoke_attrs(0o040755)),
        ];
        let mut names: Vec<String> = fs
            .nodes
            .keys()
            .filter_map(|candidate| {
                let rest = candidate.strip_prefix(&prefix)?;
                if rest.is_empty() || rest.contains('/') {
                    None
                } else {
                    Some(rest.to_string())
                }
            })
            .collect();
        names.sort();
        for name in names {
            let child = format!("{prefix}{name}");
            if let Some(node) = fs.nodes.get(&child) {
                files.push(File::new(name, node.attrs()));
            }
        }
        Ok(Name { id, files })
    }

    async fn remove(&mut self, id: u32, filename: String) -> Result<Status, Self::Error> {
        let mut fs = self.fs.lock().unwrap();
        let resolved = fs.resolve(&filename, false)?;
        match fs.nodes.get(&resolved) {
            Some(SmokeNode::Dir { .. }) => Err(StatusCode::Failure),
            Some(_) => {
                fs.nodes.remove(&resolved);
                Ok(smoke_status(id))
            }
            None => Err(StatusCode::NoSuchFile),
        }
    }

    async fn mkdir(
        &mut self,
        id: u32,
        path: String,
        attrs: FileAttributes,
    ) -> Result<Status, Self::Error> {
        let mut fs = self.fs.lock().unwrap();
        let normalized = SmokeFs::normalize(&path);
        if fs.nodes.contains_key(&normalized) {
            return Err(StatusCode::Failure);
        }
        fs.require_parent_dir(&normalized)?;
        let mut dir_attrs = smoke_attrs(0o040755);
        if let Some(permissions) = attrs.permissions {
            dir_attrs.permissions = Some(0o040000 | (permissions & 0x0FFF));
        }
        fs.nodes.insert(normalized, SmokeNode::Dir { attrs: dir_attrs });
        Ok(smoke_status(id))
    }

    async fn rmdir(&mut self, id: u32, path: String) -> Result<Status, Self::Error> {
        let mut fs = self.fs.lock().unwrap();
        let resolved = fs.resolve(&path, false)?;
        if resolved == "/" {
            return Err(StatusCode::Failure);
        }
        match fs.nodes.get(&resolved) {
            Some(SmokeNode::Dir { .. }) => {
                let prefix = format!("{resolved}/");
                if fs.nodes.keys().any(|key| key.starts_with(&prefix)) {
                    return Err(StatusCode::Failure);
                }
                fs.nodes.remove(&resolved);
                Ok(smoke_status(id))
            }
            Some(_) => Err(StatusCode::Failure),
            None => Err(StatusCode::NoSuchFile),
        }
    }

    async fn realpath(&mut self, id: u32, path: String) -> Result<Name, Self::Error> {
        let fs = self.fs.lock().unwrap();
        let resolved = fs.resolve(&path, true)?;
        Ok(Name { id, files: vec![File::dummy(resolved)] })
    }

    async fn rename(
        &mut self,
        id: u32,
        oldpath: String,
        newpath: String,
    ) -> Result<Status, Self::Error> {
        let mut fs = self.fs.lock().unwrap();
        let old_resolved = fs.resolve(&oldpath, false)?;
        let new_normalized = SmokeFs::normalize(&newpath);
        if !fs.nodes.contains_key(&old_resolved) {
            return Err(StatusCode::NoSuchFile);
        }
        if fs.nodes.contains_key(&new_normalized) {
            // SFTPv3 rename does not overwrite (OpenSSH default).
            return Err(StatusCode::Failure);
        }
        fs.require_parent_dir(&new_normalized)?;
        let prefix = format!("{old_resolved}/");
        let moved: Vec<(String, SmokeNode)> = fs
            .nodes
            .keys()
            .filter(|key| *key == &old_resolved || key.starts_with(&prefix))
            .cloned()
            .collect::<Vec<_>>()
            .into_iter()
            .filter_map(|key| fs.nodes.remove(&key).map(|node| (key, node)))
            .collect();
        for (key, node) in moved {
            let suffix = &key[old_resolved.len()..];
            fs.nodes.insert(format!("{new_normalized}{suffix}"), node);
        }
        Ok(smoke_status(id))
    }

    async fn readlink(&mut self, id: u32, path: String) -> Result<Name, Self::Error> {
        let fs = self.fs.lock().unwrap();
        let (_, node) = fs.get(&path, false)?;
        match node {
            SmokeNode::Symlink { target, .. } => Ok(Name {
                id,
                files: vec![File::dummy(target.clone())],
            }),
            _ => Err(StatusCode::Failure),
        }
    }

    async fn symlink(
        &mut self,
        id: u32,
        // russh-sftp names these linkpath/targetpath (spec order),
        // but the wire convention retained by OpenSSH sftp-server
        // is targetpath first; smoke FS follows OpenSSH so real
        // clients and both engines agree (see docs/SFTP.md).
        wire_targetpath: String,
        wire_linkpath: String,
    ) -> Result<Status, Self::Error> {
        let mut fs = self.fs.lock().unwrap();
        let normalized = SmokeFs::normalize(&wire_linkpath);
        if fs.nodes.contains_key(&normalized) {
            return Err(StatusCode::Failure);
        }
        fs.require_parent_dir(&normalized)?;
        fs.nodes.insert(
            normalized,
            SmokeNode::Symlink { target: wire_targetpath, attrs: smoke_attrs(0o120777) },
        );
        Ok(smoke_status(id))
    }
}

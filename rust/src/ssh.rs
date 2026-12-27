//! The SSH connection behind a session: host key check, authentication and
//! the interactive channel.

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use anyhow::{anyhow, bail, Context, Result};
use russh::client::{self, AuthResult, Handle, KeyboardInteractiveAuthResponse};
use russh::keys::known_hosts::{known_host_keys_path, learn_known_hosts_path};
use russh::keys::{decode_secret_key, HashAlg, PrivateKeyWithHashAlg, PublicKeyOrCertificate};
use russh::{ChannelMsg, MethodKind, MethodSet};
use tokio::net::TcpStream;
use tokio::sync::mpsc;

use crate::session::{HostEvent, Outgoing, Session};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
/// OpenSSH hangs up after six failed attempts; leave one for a password.
const MAX_KEYS: usize = 5;

/// A server and how to log in to it.
#[derive(Clone)]
pub struct Login {
    pub host: String,
    pub port: u16,
    pub user: String,
    pub password: Option<String>,
    /// Unencrypted private keys, tried in order.
    pub keys: Vec<String>,
}

#[derive(Clone)]
pub struct SshConfig {
    pub target: Login,
    /// Servers to go through (ProxyJump), the nearest first.
    pub jumps: Vec<Login>,
    /// Run instead of the login shell, e.g. `tmux new -A -s main`.
    pub command: Option<String>,
    pub known_hosts: PathBuf,
}

struct Handler {
    session: Arc<Session>,
    host: String,
    port: u16,
    known_hosts: PathBuf,
}

impl client::Handler for Handler {
    type Error = anyhow::Error;

    async fn check_server_key(&mut self, presented: &PublicKeyOrCertificate) -> Result<bool> {
        let PublicKeyOrCertificate::PublicKey { key, .. } = presented else {
            // Certificates are never offered: see `run`.
            bail!("server poslal certifikát, ktorý nie je podporovaný");
        };
        let known: Vec<_> = known_host_keys_path(&self.host, self.port, &self.known_hosts)
            .unwrap_or_default()
            .into_iter()
            .map(|(_, k)| k)
            .collect();
        if known.iter().any(|k| k.key_data() == key.key_data()) {
            return Ok(true);
        }
        let question = HostEvent::HostKey {
            changed: !known.is_empty(),
            host: format!("{}:{}", self.host, self.port),
            algorithm: key.algorithm().to_string(),
            fingerprint: key.fingerprint(HashAlg::Sha256).to_string(),
        };
        if self.session.ask(question).await.is_none() {
            bail!("kľúč servera nebol potvrdený");
        }
        if !known.is_empty() {
            forget_host(&self.known_hosts, &self.host, self.port)?;
        }
        learn_known_hosts_path(&self.host, self.port, key, &self.known_hosts).context("saving the server key")?;
        Ok(true)
    }

    async fn auth_banner(&mut self, banner: &str, _: &mut client::Session) -> Result<()> {
        self.session.feed(banner.replace("\r\n", "\n").replace('\n', "\r\n").as_bytes());
        Ok(())
    }
}

/// Drops the host's lines from known_hosts, before a changed key is saved.
fn forget_host(path: &Path, host: &str, port: u16) -> Result<()> {
    let name = if port == 22 { host.to_string() } else { format!("[{host}]:{port}") };
    let text = std::fs::read_to_string(path)?;
    let kept: String =
        text.lines().filter(|l| l.split_whitespace().next() != Some(&name)).map(|l| format!("{l}\n")).collect();
    std::fs::write(path, kept)?;
    Ok(())
}

/// Connects and runs the session to its end; returns why it ended.
pub async fn run(
    session: Arc<Session>, config: SshConfig, mut outgoing: mpsc::UnboundedReceiver<Outgoing>,
) -> Result<String> {
    // Each connection runs inside the previous one; all must live to the end.
    let mut hops: Vec<Handle<Handler>> = Vec::new();
    for login in &config.jumps {
        let hop = connect(&session, login, &config.known_hosts, hops.last())
            .await
            .with_context(|| format!("medziserver {}", login.host))?;
        hops.push(hop);
    }
    let handle = connect(&session, &config.target, &config.known_hosts, hops.last()).await?;

    let channel = handle.channel_open_session().await.context("opening the session")?;
    // Anything typed so far was meant for nobody.
    while outgoing.try_recv().is_ok() {}
    let size = session.terminal().size();
    let pixels = |n: usize, cell: u16| n as u32 * cell as u32;
    channel
        .request_pty(
            true,
            "xterm-256color",
            size.cols as u32,
            size.rows as u32,
            pixels(size.cols, size.cell_w),
            pixels(size.rows, size.cell_h),
            &[],
        )
        .await?;
    // Servers accept only what AcceptEnv allows; a refusal does no harm.
    channel.set_env(false, "COLORTERM", "truecolor").await?;
    channel.set_env(false, "LANG", "C.UTF-8").await?;
    match &config.command {
        Some(command) => channel.exec(true, command.as_bytes()).await?,
        None => channel.request_shell(true).await?,
    }
    session.host.event(HostEvent::Connected);

    // Writing waits for the server's window, which may only open once its
    // output has been read: the two must not wait for each other.
    let (mut reader, writer) = channel.split();
    let writing = tokio::spawn(async move {
        while let Some(out) = outgoing.recv().await {
            let sent = match out {
                Outgoing::Data(data) => writer.data_bytes(data).await,
                Outgoing::Resize(s) => {
                    writer
                        .window_change(
                            s.cols as u32,
                            s.rows as u32,
                            pixels(s.cols, s.cell_w),
                            pixels(s.rows, s.cell_h),
                        )
                        .await
                }
            };
            if sent.is_err() {
                break;
            }
        }
    });

    let mut status = None;
    loop {
        tokio::select! {
            message = reader.wait() => match message {
                Some(ChannelMsg::Data { data }) => session.feed(&data),
                Some(ChannelMsg::ExtendedData { data, .. }) => session.feed(&data),
                Some(ChannelMsg::ExitStatus { exit_status }) => status = Some(exit_status),
                Some(ChannelMsg::ExitSignal { .. }) => status = Some(255),
                Some(ChannelMsg::Close) => break,
                Some(_) => {}
                None => break,
            },
            _ = session.sync_expiry() => {}
        }
    }
    writing.abort();
    match status {
        Some(0) => Ok("relácia ukončená".into()),
        Some(code) => Ok(format!("relácia ukončená, kód {code}")),
        None => {
            // The connection itself broke; its task knows why.
            match tokio::time::timeout(Duration::from_secs(1), handle).await {
                Ok(Err(e)) => Err(e.context("spojenie prerušené")),
                _ => Err(anyhow!("spojenie prerušené")),
            }
        }
    }
}

/// Connects and logs in, directly or through `via`.
async fn connect(
    session: &Arc<Session>, login: &Login, known_hosts: &Path, via: Option<&Handle<Handler>>,
) -> Result<Handle<Handler>> {
    session.feed(
        format!("\x1b[90mPripájam sa na {}@{}:{}…\x1b[0m\r\n", login.user, login.host, login.port).as_bytes(),
    );
    let mut ssh_config = client::Config::default();
    // Notices a dead connection within about a minute and a half, and keeps
    // NAT mappings alive meanwhile.
    ssh_config.keepalive_interval = Some(Duration::from_secs(30));
    ssh_config.keepalive_max = 3;
    let ssh_config = Arc::new(ssh_config);
    let handler = Handler {
        session: Arc::clone(session),
        host: login.host.clone(),
        port: login.port,
        known_hosts: known_hosts.to_path_buf(),
    };
    let silent = |_| anyhow!("server neodpovedá");
    let mut handle = match via {
        None => {
            let address = (login.host.as_str(), login.port);
            let stream = tokio::time::timeout(CONNECT_TIMEOUT, TcpStream::connect(address))
                .await
                .map_err(silent)?
                .context("spojenie zlyhalo")?;
            stream.set_nodelay(true)?;
            client::connect_stream(ssh_config, stream, handler).await?
        }
        Some(via) => {
            let opening = via.channel_open_direct_tcpip(login.host.as_str(), login.port as u32, "127.0.0.1", 0);
            let channel = tokio::time::timeout(CONNECT_TIMEOUT, opening)
                .await
                .map_err(silent)?
                .context("medziserver sa k nemu nepripojil")?;
            client::connect_stream(ssh_config, channel.into_stream(), handler).await?
        }
    };
    authenticate(session, login, &mut handle).await?;
    Ok(handle)
}

async fn authenticate(session: &Arc<Session>, login: &Login, handle: &mut Handle<Handler>) -> Result<()> {
    let user = login.user.as_str();
    let mut methods = match handle.authenticate_none(user).await? {
        AuthResult::Success => return Ok(()),
        AuthResult::Failure { remaining_methods, .. } => remaining_methods,
    };

    if methods.contains(&MethodKind::PublicKey) && !login.keys.is_empty() {
        let rsa_hash = handle.best_supported_rsa_hash().await?.flatten();
        for key in login.keys.iter().take(MAX_KEYS) {
            let key = decode_secret_key(key, None).context("stored key")?;
            let key = PrivateKeyWithHashAlg::new(Arc::new(key), rsa_hash);
            match handle.authenticate_publickey(user, key).await? {
                AuthResult::Success => return Ok(()),
                AuthResult::Failure { remaining_methods, partial_success } => {
                    methods = remaining_methods;
                    // Accepted, but the server wants something more.
                    if partial_success {
                        break;
                    }
                }
            }
        }
        if login.keys.len() > MAX_KEYS {
            session.feed(
                format!("\x1b[33mVyskúšaných len prvých {MAX_KEYS} kľúčov; vyber serveru konkrétny.\x1b[0m\r\n")
                    .as_bytes(),
            );
        }
    }

    let mut saved = login.password.clone();
    for _ in 0..3 {
        // A saved password goes to the password method; without one,
        // keyboard-interactive lets the server ask what it needs (e.g. a code).
        let interactive = methods.contains(&MethodKind::KeyboardInteractive);
        let next = if methods.contains(&MethodKind::Password) && (saved.is_some() || !interactive) {
            let password = match saved.take() {
                Some(p) => p,
                None => ask_password(session, login).await?,
            };
            match handle.authenticate_password(user, password).await? {
                AuthResult::Success => return Ok(()),
                AuthResult::Failure { remaining_methods, .. } => remaining_methods,
            }
        } else if interactive {
            match keyboard_interactive(session, login, handle, saved.take()).await? {
                None => return Ok(()),
                Some(remaining) => remaining,
            }
        } else {
            break;
        };
        methods = next;
    }
    let offered: Vec<&str> = methods.iter().map(<&str>::from).collect();
    bail!("prihlásenie zlyhalo (server ponúka: {})", offered.join(", "))
}

async fn ask_password(session: &Session, login: &Login) -> Result<String> {
    session
        .ask(HostEvent::Prompt {
            title: format!("{}@{}", login.user, login.host),
            prompts: vec![("Heslo".into(), false)],
        })
        .await
        .and_then(|a| a.into_iter().next())
        .ok_or_else(|| anyhow!("prihlásenie zrušené"))
}

/// `None` on success, otherwise the methods left.
async fn keyboard_interactive(
    session: &Session, login: &Login, handle: &mut Handle<Handler>, mut saved: Option<String>,
) -> Result<Option<MethodSet>> {
    let mut reply = handle.authenticate_keyboard_interactive_start(login.user.as_str(), None).await?;
    loop {
        match reply {
            KeyboardInteractiveAuthResponse::Success => return Ok(None),
            KeyboardInteractiveAuthResponse::Failure { remaining_methods, .. } => return Ok(Some(remaining_methods)),
            KeyboardInteractiveAuthResponse::InfoRequest { name, instructions, prompts } => {
                let one_secret = prompts.len() == 1 && !prompts[0].echo;
                let answers = if prompts.is_empty() {
                    vec![]
                } else if let Some(password) = saved.take().filter(|_| one_secret) {
                    vec![password]
                } else {
                    let title = [name, instructions].into_iter().filter(|s| !s.trim().is_empty()).collect::<Vec<_>>();
                    let title = if title.is_empty() {
                        format!("{}@{}", login.user, login.host)
                    } else {
                        title.join("\n")
                    };
                    let count = prompts.len();
                    let prompts = prompts.into_iter().map(|p| (p.prompt, p.echo)).collect();
                    let mut answers = session
                        .ask(HostEvent::Prompt { title, prompts })
                        .await
                        .ok_or_else(|| anyhow!("prihlásenie zrušené"))?;
                    answers.resize(count, String::new());
                    answers
                };
                reply = handle.authenticate_keyboard_interactive_respond(answers).await?;
            }
        }
    }
}

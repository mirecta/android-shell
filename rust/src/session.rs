//! One terminal session: the screen plus whatever is on its other end. The
//! screen outlives the connection, so it can be read, and reconnected, after
//! the server is gone.

use std::io::{Read, Write};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use tokio::sync::{mpsc, oneshot, watch};

use crate::ssh::{self, SshConfig};
use crate::terminal::{Effect, Size, Terminal};
use crate::{input, pty};

/// The app's side of a session. Called from the session's thread.
pub trait Host: Send + Sync {
    /// The screen changed. Not repeated until the next snapshot.
    fn redraw(&self);
    fn event(&self, event: HostEvent);
}

#[derive(Debug, Clone, PartialEq)]
pub enum HostEvent {
    Title(String),
    Bell,
    Copy(String),
    Connected,
    /// Answered through [`Session::answer`] with one (any) string to accept.
    HostKey { changed: bool, host: String, algorithm: String, fingerprint: String },
    /// Answered with one string per prompt: (text, echo).
    Prompt { title: String, prompts: Vec<(String, bool)> },
    Ended { message: String, error: bool },
}

pub enum Target {
    Shell { program: String, home: String },
    Ssh(SshConfig),
}

pub enum Outgoing {
    Data(Vec<u8>),
    Resize(Size),
}

type Answer = Option<Vec<String>>;

pub struct Session {
    pub host: Arc<dyn Host>,
    terminal: Mutex<Terminal>,
    dirty: AtomicBool,
    /// Where typing goes; `None` while nothing is connected.
    outgoing: Mutex<Option<mpsc::UnboundedSender<Outgoing>>>,
    question: Mutex<Option<oneshot::Sender<Answer>>>,
    stop: Mutex<watch::Sender<bool>>,
}

impl Session {
    pub fn new(host: Arc<dyn Host>, terminal: Terminal) -> Arc<Self> {
        Arc::new(Self {
            host,
            terminal: Mutex::new(terminal),
            dirty: AtomicBool::new(false),
            outgoing: Mutex::new(None),
            question: Mutex::new(None),
            stop: Mutex::new(watch::channel(false).0),
        })
    }

    pub fn terminal(&self) -> MutexGuard<'_, Terminal> {
        self.terminal.lock().unwrap()
    }

    pub fn snapshot(&self, out: &mut Vec<i32>) {
        // Cleared first: output arriving meanwhile asks for another redraw.
        self.dirty.store(false, Ordering::SeqCst);
        self.terminal().snapshot(out);
    }

    pub fn changed(&self) {
        if !self.dirty.swap(true, Ordering::SeqCst) {
            self.host.redraw();
        }
    }

    pub fn send(&self, bytes: Vec<u8>) {
        if bytes.is_empty() {
            return;
        }
        if let Some(tx) = &*self.outgoing.lock().unwrap() {
            let _ = tx.send(Outgoing::Data(bytes));
        }
    }

    /// Typed input: also brings the view back from the scrollback.
    pub fn type_bytes(&self, bytes: Vec<u8>) {
        {
            let mut t = self.terminal();
            t.scroll_to_bottom();
            t.select_clear();
        }
        self.changed();
        self.send(bytes);
    }

    pub fn paste(&self, text: &str) {
        let mode = self.terminal().mode();
        self.type_bytes(input::encode_paste(text, mode));
    }

    pub fn resize(&self, size: Size) {
        self.terminal().resize(size);
        if let Some(tx) = &*self.outgoing.lock().unwrap() {
            let _ = tx.send(Outgoing::Resize(size));
        }
        self.changed();
    }

    /// Output from the other end.
    pub fn feed(&self, bytes: &[u8]) {
        let effects = self.terminal().feed(bytes);
        self.apply(effects);
        self.changed();
    }

    fn apply(&self, effects: Vec<Effect>) {
        for effect in effects {
            match effect {
                Effect::Reply(bytes) => self.send(bytes),
                Effect::Title(t) => self.host.event(HostEvent::Title(t)),
                Effect::Bell => self.host.event(HostEvent::Bell),
                Effect::Copy(t) => self.host.event(HostEvent::Copy(t)),
            }
        }
    }

    /// Waits until a synchronized update left open by the application is
    /// due, and shows it. Never returns otherwise.
    pub async fn sync_expiry(&self) {
        let deadline = self.terminal().sync_deadline();
        match deadline {
            Some(at) => tokio::time::sleep_until(at.into()).await,
            None => std::future::pending().await,
        }
        let effects = self.terminal().end_sync();
        self.apply(effects);
        self.changed();
    }

    /// Asks the user something and waits for the answer; `None` if refused.
    pub async fn ask(&self, question: HostEvent) -> Answer {
        let (tx, rx) = oneshot::channel();
        *self.question.lock().unwrap() = Some(tx);
        self.host.event(question);
        rx.await.ok().flatten()
    }

    pub fn answer(&self, answer: Answer) {
        if let Some(tx) = self.question.lock().unwrap().take() {
            let _ = tx.send(answer);
        }
    }

    /// Ends the connection; the screen stays. `Ended` follows if one was running.
    pub fn disconnect(&self) {
        let _ = self.stop.lock().unwrap().send(true);
    }

    /// Connects (again). A connection still running is ended first.
    pub fn start(self: &Arc<Self>, target: Target) {
        let (stop_tx, stop_rx) = watch::channel(false);
        let _ = std::mem::replace(&mut *self.stop.lock().unwrap(), stop_tx).send(true);
        let (tx, rx) = mpsc::unbounded_channel();
        *self.outgoing.lock().unwrap() = Some(tx.clone());

        let this = Arc::clone(self);
        let spawned = std::thread::Builder::new().name("session".into()).spawn(move || {
            let result = match target {
                Target::Shell { program, home } => this.run_shell(&program, &home, rx, stop_rx),
                Target::Ssh(config) => this.run_ssh(config, rx, stop_rx),
            };
            {
                // Unless a newer connection has taken over meanwhile.
                let mut current = this.outgoing.lock().unwrap();
                if !current.as_ref().is_some_and(|c| c.same_channel(&tx)) {
                    return;
                }
                *current = None;
            }
            let (message, error) = match result {
                Ok(message) => (message, false),
                Err(e) => (format!("{e:#}"), true),
            };
            // Leave whatever modes the application had set (alternate screen,
            // mouse, bracketed paste, application keys, hidden cursor).
            this.feed(
                b"\x1b[?1049l\x1b[?1000l\x1b[?1002l\x1b[?1003l\x1b[?1006l\x1b[?2004l\x1b[?1004l\x1b[?1l\x1b>\x1b[?25h\x1b7\x1b[r\x1b8\x1b[0m\r\n",
            );
            let color = if error { 31 } else { 90 };
            this.feed(format!("\x1b[{color}m[{message}] Enter = znova\x1b[0m\r\n").as_bytes());
            this.host.event(HostEvent::Ended { message, error });
        });
        if let Err(e) = spawned {
            *self.outgoing.lock().unwrap() = None;
            self.host.event(HostEvent::Ended { message: e.to_string(), error: true });
        }
    }

    fn run_ssh(
        self: &Arc<Self>, config: SshConfig, rx: mpsc::UnboundedReceiver<Outgoing>, mut stop: watch::Receiver<bool>,
    ) -> anyhow::Result<String> {
        let rt = tokio::runtime::Builder::new_current_thread().enable_all().build()?;
        let result = rt.block_on(async {
            tokio::select! {
                r = ssh::run(Arc::clone(self), config, rx) => r,
                _ = stop.wait_for(|s| *s) => Ok("odpojené".into()),
            }
        });
        // A blocked DNS lookup must not hold up the end of the session.
        rt.shutdown_timeout(Duration::from_millis(100));
        result
    }

    fn run_shell(
        self: &Arc<Self>, program: &str, home: &str, mut rx: mpsc::UnboundedReceiver<Outgoing>,
        mut stop: watch::Receiver<bool>,
    ) -> anyhow::Result<String> {
        let pty::Pty { mut master, mut child } = pty::spawn(program, home, self.terminal().size())?;
        let mut reader = master.try_clone()?;
        let pid = child.id() as i32;
        let this = Arc::clone(self);
        self.host.event(HostEvent::Connected);

        // Blocking reads and writes on their own threads. A terminal's input
        // queue is small: writing a large paste blocks until it is read.
        let (exit_tx, mut exit_rx) = oneshot::channel();
        let output = std::thread::Builder::new().name("pty-read".into()).spawn(move || {
            let mut buf = [0u8; 16 * 1024];
            // Reading fails with EIO once the shell is gone.
            while let Ok(n @ 1..) = reader.read(&mut buf) {
                this.feed(&buf[..n]);
            }
            let _ = exit_tx.send(());
        })?;
        let (write_tx, write_rx) = std::sync::mpsc::channel::<Vec<u8>>();
        let resizer = master.try_clone()?;
        std::thread::Builder::new().name("pty-write".into()).spawn(move || {
            for data in write_rx {
                if master.write_all(&data).is_err() {
                    break;
                }
            }
        })?;

        let rt = tokio::runtime::Builder::new_current_thread().enable_all().build()?;
        rt.block_on(async {
            loop {
                tokio::select! {
                    Some(out) = rx.recv() => match out {
                        Outgoing::Data(data) => { let _ = write_tx.send(data); }
                        Outgoing::Resize(size) => pty::resize(&resizer, size),
                    },
                    _ = self.sync_expiry() => {}
                    _ = &mut exit_rx => break,
                    _ = stop.wait_for(|s| *s) => {
                        // SAFETY: the child has not been waited for, so its
                        // pid (and process group) is still its own.
                        unsafe { libc::kill(-pid, libc::SIGHUP); }
                        unsafe { libc::kill(pid, libc::SIGKILL); }
                        break;
                    }
                }
            }
        });
        let status = child.wait()?;
        drop(resizer);
        // Background jobs may keep the terminal open; do not wait for them.
        if output.is_finished() {
            let _ = output.join();
        }
        Ok(match status.code() {
            Some(code) => format!("shell skončil, kód {code}"),
            None => "shell skončil".into(),
        })
    }
}

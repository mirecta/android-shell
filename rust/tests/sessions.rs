//! Whole sessions against a real sshd (started unprivileged on a free port)
//! and a real local shell.

use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

use rustshell::keys::{self, Parsed};
use rustshell::session::{Host, HostEvent, Session, Target};
use rustshell::ssh::{Login, SshConfig};
use rustshell::terminal::{Size, Terminal, CELL, HEADER};

struct TestHost(Mutex<mpsc::Sender<HostEvent>>);

impl Host for TestHost {
    fn redraw(&self) {}
    fn event(&self, event: HostEvent) {
        let _ = self.0.lock().unwrap().send(event);
    }
}

fn session() -> (Arc<Session>, mpsc::Receiver<HostEvent>) {
    let (tx, rx) = mpsc::channel();
    let size = Size { cols: 80, rows: 24, cell_w: 10, cell_h: 20 };
    (Session::new(Arc::new(TestHost(Mutex::new(tx))), Terminal::new(size, 5000)), rx)
}

fn screen(s: &Session) -> String {
    let mut v = Vec::new();
    s.snapshot(&mut v);
    let (cols, rows) = (v[0] as usize, v[1] as usize);
    (0..rows)
        .map(|r| {
            let line: String =
                (0..cols).map(|c| char::from_u32(v[HEADER + (r * cols + c) * CELL] as u32).unwrap()).collect();
            line.trim_end().to_string() + "\n"
        })
        .collect()
}

fn wait_screen(s: &Session, text: &str) {
    let start = Instant::now();
    while !screen(s).contains(text) {
        assert!(start.elapsed() < Duration::from_secs(10), "no {text:?} in:\n{}", screen(s));
        std::thread::sleep(Duration::from_millis(20));
    }
}

fn next(rx: &mpsc::Receiver<HostEvent>) -> HostEvent {
    loop {
        match rx.recv_timeout(Duration::from_secs(10)).expect("an event") {
            HostEvent::Title(_) | HostEvent::Bell => {}
            e => return e,
        }
    }
}

struct Sshd {
    child: Child,
    dir: PathBuf,
    port: u16,
}

impl Drop for Sshd {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

fn keygen(path: &Path, args: &[&str]) -> String {
    let ok = Command::new("ssh-keygen").args(["-q", "-f"]).arg(path).args(args).status().unwrap().success();
    assert!(ok, "ssh-keygen {args:?}");
    std::fs::read_to_string(path).unwrap()
}

fn sshd(name: &str) -> Sshd {
    let dir = std::env::temp_dir().join(format!("rustshell-test-{}-{name}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let port = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
    keygen(&dir.join("host"), &["-t", "ed25519", "-N", ""]);
    let d = dir.display();
    std::fs::write(
        dir.join("config"),
        format!(
            "ListenAddress 127.0.0.1\nPort {port}\nHostKey {d}/host\nPidFile none\nStrictModes no\nUsePAM no\n\
             AuthorizedKeysFile {d}/authorized\nPasswordAuthentication no\nKbdInteractiveAuthentication no\n"
        ),
    )
    .unwrap();
    std::fs::write(dir.join("authorized"), "").unwrap();
    let child = Command::new("/usr/sbin/sshd")
        .args(["-D", "-e", "-f"])
        .arg(dir.join("config"))
        .stderr(Stdio::null())
        .spawn()
        .unwrap();
    let server = Sshd { child, dir, port };
    let start = Instant::now();
    while std::net::TcpStream::connect(("127.0.0.1", port)).is_err() {
        assert!(start.elapsed() < Duration::from_secs(5), "sshd did not start");
        std::thread::sleep(Duration::from_millis(20));
    }
    server
}

impl Sshd {
    fn authorize(&self, public: &str) {
        use std::io::Write;
        let mut f = std::fs::OpenOptions::new().append(true).open(self.dir.join("authorized")).unwrap();
        writeln!(f, "{}", public.trim()).unwrap();
    }

    fn config(&self, keys: Vec<String>, command: Option<&str>) -> SshConfig {
        SshConfig {
            target: Login {
                host: "127.0.0.1".into(),
                port: self.port,
                user: std::env::var("USER").unwrap(),
                password: None,
                keys,
            },
            jumps: vec![],
            command: command.map(Into::into),
            known_hosts: self.dir.join("known_hosts"),
        }
    }

    fn new_key(&self) -> String {
        let key = keys::generate("test").unwrap();
        self.authorize(&key.public);
        key.private
    }
}

fn accept_host(s: &Session, rx: &mpsc::Receiver<HostEvent>, expect_changed: bool) {
    match next(rx) {
        HostEvent::HostKey { changed, fingerprint, .. } => {
            assert_eq!(changed, expect_changed);
            assert!(fingerprint.starts_with("SHA256:"));
        }
        e => panic!("{e:?}"),
    }
    s.answer(Some(vec![]));
}

#[test]
fn interactive_shell_resize_and_reconnect() {
    let server = sshd("shell");
    let key = server.new_key();
    let (s, rx) = session();
    let config = server.config(vec![key], Some("/bin/sh"));
    s.start(Target::Ssh(config.clone()));
    accept_host(&s, &rx, false);
    assert_eq!(next(&rx), HostEvent::Connected);
    s.type_bytes(b"echo $((40+2))-$TERM; stty size\r".to_vec());
    wait_screen(&s, "42-xterm-256color");
    wait_screen(&s, "24 80");
    s.resize(Size { cols: 100, rows: 30, cell_w: 10, cell_h: 20 });
    s.type_bytes(b"stty size\r".to_vec());
    wait_screen(&s, "30 100");
    s.type_bytes(b"exit 3\r".to_vec());
    assert_eq!(next(&rx), HostEvent::Ended { message: "relácia ukončená, kód 3".into(), error: false });

    // The host is known now, and the old screen is still there.
    s.start(Target::Ssh(config));
    assert_eq!(next(&rx), HostEvent::Connected);
    assert!(screen(&s).contains("30 100"));
    s.disconnect();
    assert!(matches!(next(&rx), HostEvent::Ended { error: false, .. }));
}

#[test]
fn changed_host_key_is_reported() {
    let server = sshd("changed");
    let key = server.new_key();
    let other = keys::generate("x").unwrap().public;
    let known = server.dir.join("known_hosts");
    std::fs::write(&known, format!("[127.0.0.1]:{} {other}\nkeep.me {other}\n", server.port)).unwrap();
    let (s, rx) = session();
    let config = server.config(vec![key], Some("true"));

    s.start(Target::Ssh(config.clone()));
    assert!(matches!(next(&rx), HostEvent::HostKey { changed: true, .. }));
    s.answer(None);
    assert!(matches!(next(&rx), HostEvent::Ended { error: true, .. }));

    s.start(Target::Ssh(config.clone()));
    accept_host(&s, &rx, true);
    assert_eq!(next(&rx), HostEvent::Connected);
    assert!(matches!(next(&rx), HostEvent::Ended { error: false, .. }));
    let saved = std::fs::read_to_string(&known).unwrap();
    assert!(saved.contains("keep.me"));
    assert!(!saved.contains(&format!("[127.0.0.1]:{} {}", server.port, other.trim())));

    s.start(Target::Ssh(config));
    assert_eq!(next(&rx), HostEvent::Connected);
}

#[test]
fn every_key_format_logs_in() {
    let server = sshd("formats");
    let make = |name: &str, args: &[&str]| {
        let text = keygen(&server.dir.join(name), args);
        server.authorize(&std::fs::read_to_string(server.dir.join(format!("{name}.pub"))).unwrap());
        text
    };
    let mut files = vec![
        ("ed25519", make("ed", &["-t", "ed25519", "-N", ""]), None),
        ("ed25519 encrypted", make("ede", &["-t", "ed25519", "-N", "tajne"]), Some("tajne")),
        ("rsa pem", make("rp", &["-t", "rsa", "-b", "2048", "-m", "PEM", "-N", ""]), None),
        ("rsa pem encrypted", make("rpe", &["-t", "rsa", "-b", "2048", "-m", "PEM", "-N", "tajne"]), Some("tajne")),
        ("rsa pkcs8", make("r8", &["-t", "rsa", "-b", "2048", "-m", "PKCS8", "-N", ""]), None),
        ("rsa openssh", make("ro", &["-t", "rsa", "-b", "2048", "-N", ""]), None),
        ("ecdsa", make("ec", &["-t", "ecdsa", "-N", ""]), None),
    ];
    // PuTTY's own files (public samples from the ssh-key crate).
    for (name, text, passphrase) in [
        ("ppk ed25519", include_str!("data/id_ed25519.ppk"), None),
        ("ppk rsa", include_str!("data/id_rsa_3072.ppk"), None),
        ("ppk ed25519 encrypted", include_str!("data/id_ed25519_enc.ppk"), Some("123")),
        ("ppk rsa encrypted", include_str!("data/id_rsa_3072_enc.ppk"), Some("123")),
    ] {
        let Parsed::Key(key) = keys::parse(text, passphrase).unwrap() else { panic!("{name}") };
        server.authorize(&key.public);
        files.push((name, text.to_string(), passphrase));
    }
    let mut first = true;
    for (name, text, passphrase) in files {
        if passphrase.is_some() {
            assert!(matches!(keys::parse(&text, None).unwrap(), Parsed::NeedsPassphrase), "{name}");
            assert!(matches!(keys::parse(&text, Some("zle")).unwrap(), Parsed::NeedsPassphrase), "{name}");
        }
        let Parsed::Key(key) = keys::parse(&text, passphrase).unwrap() else { panic!("{name}") };
        let (s, rx) = session();
        s.start(Target::Ssh(server.config(vec![key.private], Some("echo in"))));
        if std::mem::take(&mut first) {
            accept_host(&s, &rx, false);
        }
        assert_eq!(next(&rx), HostEvent::Connected, "{name}");
        wait_screen(&s, "in");
    }
    assert!(keys::parse("not a key", None).is_err());
}

#[test]
fn rejected_key_and_dead_port() {
    let server = sshd("reject");
    let (s, rx) = session();
    s.start(Target::Ssh(server.config(vec![keys::generate("x").unwrap().private], None)));
    accept_host(&s, &rx, false);
    match next(&rx) {
        HostEvent::Ended { message, error: true } => assert!(message.contains("prihlásenie zlyhalo"), "{message}"),
        e => panic!("{e:?}"),
    }
    let mut config = server.config(vec![], None);
    config.target.port = 1;
    s.start(Target::Ssh(config));
    assert!(matches!(next(&rx), HostEvent::Ended { error: true, .. }));
}

/// Through two servers, each with a key and a host key of its own.
#[test]
fn proxy_jump() {
    let (a, b, c) = (sshd("jump-a"), sshd("jump-b"), sshd("jump-c"));
    let mut config = c.config(vec![c.new_key()], Some("echo $SSH_CONNECTION; echo in"));
    config.jumps = vec![a.config(vec![a.new_key()], None).target, b.config(vec![b.new_key()], None).target];
    let (s, rx) = session();
    s.start(Target::Ssh(config.clone()));
    for server in [&a, &b, &c] {
        match next(&rx) {
            HostEvent::HostKey { host, .. } => assert_eq!(host, format!("127.0.0.1:{}", server.port)),
            e => panic!("{e:?}"),
        }
        s.answer(Some(vec![]));
    }
    assert_eq!(next(&rx), HostEvent::Connected);
    wait_screen(&s, &format!("127.0.0.1 {}\nin", c.port));
    assert!(matches!(next(&rx), HostEvent::Ended { error: false, .. }));

    // The last jump cannot reach the target.
    config.target.port = 1;
    s.start(Target::Ssh(config.clone()));
    match next(&rx) {
        HostEvent::Ended { message, error: true } => assert!(message.contains("medziserver sa"), "{message}"),
        e => panic!("{e:?}"),
    }
    // A jump refuses the login: say which one.
    config.jumps[1].keys.clear();
    s.start(Target::Ssh(config));
    match next(&rx) {
        HostEvent::Ended { message, error: true } => assert!(message.contains("medziserver 127.0.0.1: prihl"), "{message}"),
        e => panic!("{e:?}"),
    }
}

#[test]
fn disconnect_works_while_a_question_is_open() {
    let server = sshd("question");
    let (s, rx) = session();
    s.start(Target::Ssh(server.config(vec![], None)));
    assert!(matches!(next(&rx), HostEvent::HostKey { .. }));
    s.disconnect();
    assert!(matches!(next(&rx), HostEvent::Ended { error: false, .. }));
}

/// A paste far larger than the SSH window, echoed back, must not deadlock.
#[test]
fn large_paste_with_echo() {
    let server = sshd("paste");
    let key = server.new_key();
    let (s, rx) = session();
    s.start(Target::Ssh(server.config(vec![key], Some("stty raw -echo; echo ready; head -c 6000000 | tee /dev/stderr | wc -c"))));
    accept_host(&s, &rx, false);
    assert_eq!(next(&rx), HostEvent::Connected);
    wait_screen(&s, "ready");
    s.paste(&"0123456789abcde\n".repeat(6_000_000 / 16));
    let start = Instant::now();
    loop {
        match rx.recv_timeout(Duration::from_secs(40)).expect("the paste to finish") {
            HostEvent::Ended { error, .. } => break assert!(!error),
            _ => continue,
        }
    }
    assert!(screen(&s).contains("6000000"), "{}", screen(&s));
    eprintln!("6 MB there and back in {:?}", start.elapsed());
}

#[test]
fn local_shell() {
    let (s, rx) = session();
    s.start(Target::Shell { program: "/bin/sh".into(), home: "/tmp".into() });
    assert_eq!(next(&rx), HostEvent::Connected);
    s.type_bytes(b"pwd; tty; stty size\r".to_vec());
    wait_screen(&s, "/tmp");
    wait_screen(&s, "/dev/pts/");
    wait_screen(&s, "24 80");
    // Job control: Ctrl+C reaches the foreground process only.
    s.type_bytes(b"sleep 100\r".to_vec());
    std::thread::sleep(Duration::from_millis(300));
    s.type_bytes(vec![3]);
    s.type_bytes(b"echo al''ive\r".to_vec());
    wait_screen(&s, "alive");
    s.type_bytes(b"exit\r".to_vec());
    assert_eq!(next(&rx), HostEvent::Ended { message: "shell skončil, kód 0".into(), error: false });
}

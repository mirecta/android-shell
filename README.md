# rust-shell

A terminal for Android: SSH to your servers, or a shell in the phone itself.
The core is Rust; the UI is a thin Kotlin layer built like
[rust-rdp](https://github.com/mirecta/rust-rdp)'s Android client.

```
rust/                      native core (librustshell.so)
├── src/terminal.rs        screen: alacritty_terminal, flattened for drawing
├── src/session.rs         a session: screen + connection, reconnecting
├── src/ssh.rs             russh: host key check, authentication, channel
├── src/pty.rs             the local shell
├── src/input.rs           keys, paste and mouse as terminal sequences
├── src/keys.rs            reading and generating SSH keys
├── src/ssh_config.rs      import of ~/.ssh/config
├── src/android.rs         JNI bindings
└── tests/sessions.rs      whole sessions against a real sshd
app/                       Kotlin app (no AndroidX)
```

## Build

Needs the Android SDK, NDK 28.2, Rust with the Android targets and `cargo-ndk`.

```sh
./gradlew assembleRelease      # builds the Rust core too
adb install -r app/build/outputs/apk/release/rust-shell-*-arm64-v8a-release.apk
cd rust && cargo test          # needs /usr/sbin/sshd and ssh-keygen
```

The release build is signed with the debug key, for side-loading.

## Using it

- **Keys**: import files (several at once), paste as text, or generate an
  ed25519 key. OpenSSH, PEM and PuTTY `.ppk` all work. A passphrase is asked
  for once, at import; the key is then stored encrypted by a key in the
  Android Keystore.
- **Servers**: add by hand (⋮ edits) or import `~/.ssh/config`: `Host` (with
  wildcards), `HostName`, `User`, `Port`, `IdentityFile`, `ProxyJump` and
  `RemoteCommand`. Importing it again updates servers of the same name.
  `IdentityFile` is matched to imported keys by file name. `Include`, `Match`
  and `ProxyCommand` are skipped, and the import says so.
  A server without a chosen key tries them all, at most five: servers hang up
  after six attempts. "Príkaz namiesto shellu" suits `tmux new -A -s main`.
- **Server keys** are confirmed on first use; a changed one gets a warning.
- **Extra keys**: as in rust-rdp, a row above the on-screen keyboard. Ctrl,
  Alt and Shift stick until the next key; holding a key repeats it.
- **Hardware keyboard** (Bluetooth, USB, cover): the row and the on-screen
  keyboard disappear, and return when it is disconnected.
- **Font size**: pinch, A− / A+, Ctrl and + / −, or Ctrl and the mouse wheel.
  Fonts (three bundled Nerd Fonts, or your own file), ligatures, colors
  (a scheme, and the text color on its own) and cursor are in Nastavenia.
- **Selecting**: hold and drag. The menu copies, pastes and opens links.
- **Mouse**: drag selects, double and triple click take words and lines,
  middle button pastes, Ctrl+click opens a link. Shift bypasses an application
  that uses the mouse.
- Ctrl+Shift+C / V copy and paste, Ctrl+Tab next session, Ctrl+Shift+W close,
  Shift+PgUp / PgDn scroll.
- Sessions stay open in the background. When a connection drops, Enter
  reconnects and the screen stays.

## Limitations

- No SFTP, port forwarding, agent forwarding or SSH certificates.
- No images in the terminal (sixel, kitty), nor kitty's keyboard protocol.
- The phone's own shell is Android's `sh` with its tools, not a distribution.

## Licenses

The code is under the MIT license. Fonts in `app/src/main/assets/fonts` have
their own, next to them.

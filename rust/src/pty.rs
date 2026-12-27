//! A local shell on a pseudo-terminal.

use std::fs::File;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::process::CommandExt;
use std::process::{Child, Command, Stdio};

use crate::terminal::Size;

pub struct Pty {
    pub master: File,
    pub child: Child,
}

fn winsize(size: Size) -> libc::winsize {
    libc::winsize {
        ws_row: size.rows as u16,
        ws_col: size.cols as u16,
        ws_xpixel: (size.cols as u16).saturating_mul(size.cell_w),
        ws_ypixel: (size.rows as u16).saturating_mul(size.cell_h),
    }
}

pub fn spawn(shell: &str, home: &str, size: Size) -> io::Result<Pty> {
    let (mut master, mut slave) = (-1, -1);
    let ws = winsize(size);
    // SAFETY: all pointers are valid for the call; name and termios are optional.
    let r = unsafe { libc::openpty(&mut master, &mut slave, std::ptr::null_mut(), std::ptr::null(), &ws) };
    if r != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: openpty just handed us both descriptors.
    let (master, slave) = unsafe { (File::from_raw_fd(master), OwnedFd::from_raw_fd(slave)) };
    // SAFETY: plain fcntl on a descriptor we own.
    unsafe { libc::fcntl(master.as_raw_fd(), libc::F_SETFD, libc::FD_CLOEXEC) };

    let mut command = Command::new(shell);
    command
        // A login shell, by the leading dash.
        .arg0("-sh")
        .current_dir(home)
        .env("HOME", home)
        .env("ENV", format!("{home}/.mkshrc"))
        .env("TERM", "xterm-256color")
        .env("COLORTERM", "truecolor")
        .env("LANG", "C.UTF-8")
        .stdin(Stdio::from(slave.try_clone()?))
        .stdout(Stdio::from(slave.try_clone()?))
        .stderr(Stdio::from(slave));
    // SAFETY: only async-signal-safe calls between fork and exec.
    unsafe {
        command.pre_exec(|| {
            if libc::setsid() < 0 || libc::ioctl(0, libc::TIOCSCTTY as _, 0) < 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(())
        });
    }
    let child = command.spawn()?;
    Ok(Pty { master, child })
}

pub fn resize(master: &File, size: Size) {
    let ws = winsize(size);
    // SAFETY: TIOCSWINSZ reads one winsize.
    unsafe { libc::ioctl(master.as_raw_fd(), libc::TIOCSWINSZ as _, &ws) };
}

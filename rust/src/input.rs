//! Turns keys into the bytes a terminal application expects (xterm's
//! encoding, as described by the `xterm-256color` terminfo entry).

use alacritty_terminal::term::TermMode;

pub const SHIFT: u32 = 1;
pub const ALT: u32 = 2;
pub const CTRL: u32 = 4;

/// Android's `KeyEvent.KEYCODE_*` for the keys that are not plain text.
mod code {
    pub const DPAD_UP: i32 = 19;
    pub const DPAD_DOWN: i32 = 20;
    pub const DPAD_LEFT: i32 = 21;
    pub const DPAD_RIGHT: i32 = 22;
    pub const TAB: i32 = 61;
    pub const ENTER: i32 = 66;
    pub const DEL: i32 = 67;
    pub const PAGE_UP: i32 = 92;
    pub const PAGE_DOWN: i32 = 93;
    pub const ESCAPE: i32 = 111;
    pub const FORWARD_DEL: i32 = 112;
    pub const MOVE_HOME: i32 = 122;
    pub const MOVE_END: i32 = 123;
    pub const INSERT: i32 = 124;
    pub const F1: i32 = 131;
    pub const F12: i32 = 142;
    pub const NUMPAD_ENTER: i32 = 160;
}

/// The bytes for a non-text key, or `None` if `keycode` is not one.
pub fn encode_key(keycode: i32, mods: u32, mode: TermMode) -> Option<Vec<u8>> {
    let alt_prefix = |bytes: &[u8]| {
        let mut out = Vec::with_capacity(bytes.len() + 1);
        if mods & ALT != 0 {
            out.push(0x1b);
        }
        out.extend_from_slice(bytes);
        out
    };
    // xterm's modifier parameter: 1 + shift + 2*alt + 4*ctrl.
    let param = 1 + (mods & 7);
    let cursor = |c: char| {
        if param > 1 {
            format!("\x1b[1;{param}{c}")
        } else if mode.contains(TermMode::APP_CURSOR) {
            format!("\x1bO{c}")
        } else {
            format!("\x1b[{c}")
        }
        .into_bytes()
    };
    let tilde = |n: u32| {
        if param > 1 { format!("\x1b[{n};{param}~") } else { format!("\x1b[{n}~") }.into_bytes()
    };
    Some(match keycode {
        code::ESCAPE => alt_prefix(b"\x1b"),
        code::TAB if mods & SHIFT != 0 => alt_prefix(b"\x1b[Z"),
        code::TAB => alt_prefix(b"\t"),
        code::ENTER | code::NUMPAD_ENTER => {
            alt_prefix(if mode.contains(TermMode::LINE_FEED_NEW_LINE) { b"\r\n" } else { b"\r" })
        }
        code::DEL => alt_prefix(if mods & CTRL != 0 { b"\x08" } else { b"\x7f" }),
        code::DPAD_UP => cursor('A'),
        code::DPAD_DOWN => cursor('B'),
        code::DPAD_RIGHT => cursor('C'),
        code::DPAD_LEFT => cursor('D'),
        code::MOVE_HOME => cursor('H'),
        code::MOVE_END => cursor('F'),
        code::INSERT => tilde(2),
        code::FORWARD_DEL => tilde(3),
        code::PAGE_UP => tilde(5),
        code::PAGE_DOWN => tilde(6),
        code::F1..=code::F12 => {
            let n = (keycode - code::F1) as usize;
            if n < 4 {
                let c = [b'P', b'Q', b'R', b'S'][n] as char;
                if param > 1 { format!("\x1b[1;{param}{c}") } else { format!("\x1bO{c}") }.into_bytes()
            } else {
                tilde([15, 17, 18, 19, 20, 21, 23, 24][n - 4])
            }
        }
        _ => return None,
    })
}

/// Typed text with Ctrl and Alt applied to each character.
pub fn encode_text(text: &str, mods: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity(text.len());
    for c in text.chars() {
        if mods & ALT != 0 {
            out.push(0x1b);
        }
        match (mods & CTRL != 0).then(|| control(c)).flatten() {
            Some(b) => out.push(b),
            // Soft keyboards commit Enter as a newline.
            None if c == '\n' => out.push(b'\r'),
            None => out.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes()),
        }
    }
    out
}

fn control(c: char) -> Option<u8> {
    Some(match c.to_ascii_lowercase() {
        c @ 'a'..='z' => c as u8 & 0x1f,
        ' ' | '@' | '2' => 0,
        '[' | '3' => 0x1b,
        '\\' | '4' => 0x1c,
        ']' | '5' => 0x1d,
        '^' | '6' => 0x1e,
        '_' | '-' | '/' | '7' => 0x1f,
        '?' | '8' => 0x7f,
        _ => return None,
    })
}

/// Pasted text, bracketed when the application asked for it.
pub fn encode_paste(text: &str, mode: TermMode) -> Vec<u8> {
    if mode.contains(TermMode::BRACKETED_PASTE) {
        // Without ESC the pasted text cannot end the bracket early and have
        // its rest taken as typed commands.
        format!("\x1b[200~{}\x1b[201~", text.replace(['\x1b', '\u{9b}'], "")).into_bytes()
    } else {
        text.replace("\r\n", "\r").replace('\n', "\r").into_bytes()
    }
}

/// A mouse report. `button`: 0 left, 1 middle, 2 right, 64/65 wheel up/down;
/// `motion` for moves (button 3 = none held). Zero-based cell coordinates.
pub fn encode_mouse(
    button: u32, pressed: bool, motion: bool, col: usize, row: usize, mods: u32, mode: TermMode,
) -> Option<Vec<u8>> {
    let wanted = if !motion {
        mode.intersects(TermMode::MOUSE_MODE)
    } else {
        mode.contains(TermMode::MOUSE_MOTION) || (button != 3 && mode.contains(TermMode::MOUSE_DRAG))
    };
    if !wanted {
        return None;
    }
    let mut cb = button + if motion { 32 } else { 0 };
    // Shift 4, Alt 8, Ctrl 16.
    cb += (mods & 7) << 2;
    if mode.contains(TermMode::SGR_MOUSE) {
        let end = if pressed { 'M' } else { 'm' };
        return Some(format!("\x1b[<{cb};{};{}{end}", col + 1, row + 1).into_bytes());
    }
    if !pressed {
        cb = 3 + ((mods & 7) << 2);
    }
    // The original encoding cannot express positions past 223.
    if col >= 223 || row >= 223 {
        return None;
    }
    Some(vec![0x1b, b'[', b'M', 32 + cb as u8, 33 + col as u8, 33 + row as u8])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keys() {
        let n = TermMode::NONE;
        assert_eq!(encode_key(19, 0, n).unwrap(), b"\x1b[A");
        assert_eq!(encode_key(19, 0, TermMode::APP_CURSOR).unwrap(), b"\x1bOA");
        assert_eq!(encode_key(22, CTRL, TermMode::APP_CURSOR).unwrap(), b"\x1b[1;5C");
        assert_eq!(encode_key(61, SHIFT, n).unwrap(), b"\x1b[Z");
        assert_eq!(encode_key(131, 0, n).unwrap(), b"\x1bOP");
        assert_eq!(encode_key(135, 0, n).unwrap(), b"\x1b[15~");
        assert_eq!(encode_key(142, SHIFT, n).unwrap(), b"\x1b[24;2~");
        assert_eq!(encode_key(67, 0, n).unwrap(), b"\x7f");
        assert_eq!(encode_key(29, 0, n), None);
    }

    #[test]
    fn text() {
        assert_eq!(encode_text("c", CTRL), b"\x03");
        assert_eq!(encode_text("C", CTRL), b"\x03");
        assert_eq!(encode_text("x", ALT), b"\x1bx");
        assert_eq!(encode_text("ľš\n", 0), "ľš\r".as_bytes());
    }

    #[test]
    fn paste_cannot_escape_its_bracket() {
        let out = encode_paste("a\x1b[201~rm\n", TermMode::BRACKETED_PASTE);
        assert_eq!(out, b"\x1b[200~a[201~rm\n\x1b[201~");
        assert_eq!(encode_paste("a\r\nb\n", TermMode::NONE), b"a\rb\r");
    }

    #[test]
    fn mouse() {
        let m = TermMode::MOUSE_REPORT_CLICK | TermMode::SGR_MOUSE;
        assert_eq!(encode_mouse(0, true, false, 4, 9, 0, m).unwrap(), b"\x1b[<0;5;10M");
        assert_eq!(encode_mouse(0, false, false, 4, 9, 0, m).unwrap(), b"\x1b[<0;5;10m");
        assert_eq!(encode_mouse(0, true, true, 4, 9, 0, m), None);
        assert_eq!(encode_mouse(0, true, false, 4, 9, 0, TermMode::NONE), None);
        assert_eq!(
            encode_mouse(64, true, false, 0, 0, 0, TermMode::MOUSE_REPORT_CLICK).unwrap(),
            b"\x1b[M\x60\x21\x21"
        );
    }
}

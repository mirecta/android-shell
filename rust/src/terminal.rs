//! The terminal's screen: feeds output through alacritty's emulator and
//! flattens what is visible into an integer array for the view to draw.

use std::sync::{Arc, Mutex};

use alacritty_terminal::event::{Event, EventListener, WindowSize};
use alacritty_terminal::grid::{Dimensions, Scroll};
use alacritty_terminal::index::{Column, Line, Point, Side};
use alacritty_terminal::selection::{Selection, SelectionType};
use alacritty_terminal::term::cell::{Cell, Flags};
use alacritty_terminal::term::{viewport_to_point, Config, TermMode, SEMANTIC_ESCAPE_CHARS};
use alacritty_terminal::vte::ansi::{Color, CursorShape, CursorStyle, NamedColor, Processor, Rgb};
use alacritty_terminal::Term;

/// 16 ANSI colors, then foreground, background, cursor, selection (0xRRGGBB).
pub type Theme = [u32; 20];

pub const DEFAULT_THEME: Theme = [
    0x1d1f21, 0xcc6666, 0xb5bd68, 0xf0c674, 0x81a2be, 0xb294bb, 0x8abeb7, 0xc5c8c6, 0x666666, 0xd54e53, 0xb9ca4a,
    0xe7c547, 0x7aa6da, 0xc397d8, 0x70c0b1, 0xeaeaea, 0xeaeaea, 0x101010, 0xeaeaea, 0x3a4a6a,
];

/// Collects the emulator's events until the feed that caused them is over.
#[derive(Clone, Default)]
struct Events(Arc<Mutex<Vec<Event>>>);

impl EventListener for Events {
    fn send_event(&self, event: Event) {
        self.0.lock().unwrap().push(event);
    }
}

/// What a feed asks of the outside world.
#[derive(Debug, PartialEq)]
pub enum Effect {
    /// Bytes to send back to the application.
    Reply(Vec<u8>),
    Title(String),
    Bell,
    /// OSC 52: the application put text on the clipboard.
    Copy(String),
}

#[derive(Clone, Copy)]
pub struct Size {
    pub cols: usize,
    pub rows: usize,
    pub cell_w: u16,
    pub cell_h: u16,
}

impl Dimensions for Size {
    fn total_lines(&self) -> usize {
        self.rows
    }
    fn screen_lines(&self) -> usize {
        self.rows
    }
    fn columns(&self) -> usize {
        self.cols
    }
}

/// Integers before the cells in [`Terminal::snapshot`].
pub const HEADER: usize = 12;
/// Integers per cell: code point, foreground, background, flags, underline color.
pub const CELL: usize = 5;

/// Cell flags beyond alacritty's own 16 bits.
pub const FLAG_LINK: i32 = 1 << 16;
/// Combining characters follow in the snapshot's tail.
pub const FLAG_EXTRA: i32 = 1 << 17;
/// The background is the default one and need not be painted.
pub const FLAG_DEFAULT_BG: i32 = 1 << 18;

pub struct Terminal {
    term: Term<Events>,
    parser: Processor,
    events: Events,
    size: Size,
    theme: Theme,
    scrollback: usize,
    cursor: CursorStyle,
}

impl Terminal {
    pub fn new(size: Size, scrollback: usize) -> Self {
        let events = Events::default();
        let cursor = CursorStyle { shape: CursorShape::Block, blinking: true };
        let term = Term::new(Self::config(scrollback, cursor), &size, events.clone());
        Self { term, parser: Processor::new(), events, size, theme: DEFAULT_THEME, scrollback, cursor }
    }

    fn config(scrollback: usize, cursor: CursorStyle) -> Config {
        // OSC 52 stays at its default: applications may set the clipboard but
        // not read it.
        Config {
            scrolling_history: scrollback,
            default_cursor_style: cursor,
            // Without the colon, so that a word can be a whole URL.
            semantic_escape_chars: SEMANTIC_ESCAPE_CHARS.replace(':', ""),
            ..Config::default()
        }
    }

    pub fn set_theme(&mut self, theme: Theme) {
        self.theme = theme;
    }

    /// `shape`: 0 block, 1 underline, 2 beam.
    pub fn set_cursor(&mut self, shape: i32, blinking: bool) {
        let shape = match shape {
            1 => CursorShape::Underline,
            2 => CursorShape::Beam,
            _ => CursorShape::Block,
        };
        self.cursor = CursorStyle { shape, blinking };
        self.term.set_options(Self::config(self.scrollback, self.cursor));
        self.events.0.lock().unwrap().clear();
    }

    pub fn size(&self) -> Size {
        self.size
    }

    pub fn mode(&self) -> TermMode {
        *self.term.mode()
    }

    pub fn resize(&mut self, size: Size) {
        self.size = size;
        self.term.resize(size);
    }

    pub fn feed(&mut self, bytes: &[u8]) -> Vec<Effect> {
        self.parser.advance(&mut self.term, bytes);
        self.take_effects()
    }

    /// When an application's synchronized update must be shown even if it
    /// never ends it.
    pub fn sync_deadline(&self) -> Option<std::time::Instant> {
        use alacritty_terminal::vte::ansi::Timeout;
        let timeout = self.parser.sync_timeout();
        timeout.pending_timeout().then(|| timeout.sync_timeout()).flatten()
    }

    pub fn end_sync(&mut self) -> Vec<Effect> {
        self.parser.stop_sync(&mut self.term);
        self.take_effects()
    }

    fn take_effects(&mut self) -> Vec<Effect> {
        let events = std::mem::take(&mut *self.events.0.lock().unwrap());
        let mut out = Vec::new();
        for event in events {
            out.push(match event {
                Event::PtyWrite(s) => Effect::Reply(s.into_bytes()),
                Event::ColorRequest(i, format) => Effect::Reply(format(self.indexed(i)).into_bytes()),
                Event::TextAreaSizeRequest(format) => Effect::Reply(
                    format(WindowSize {
                        num_lines: self.size.rows as u16,
                        num_cols: self.size.cols as u16,
                        cell_width: self.size.cell_w,
                        cell_height: self.size.cell_h,
                    })
                    .into_bytes(),
                ),
                Event::Title(t) => Effect::Title(t),
                Event::ResetTitle => Effect::Title(String::new()),
                Event::Bell => Effect::Bell,
                Event::ClipboardStore(_, text) => Effect::Copy(text),
                _ => continue,
            });
        }
        out
    }

    // --- Colors ---

    /// Color `i` of the terminal's table: 0-255, then the named ones.
    fn indexed(&self, i: usize) -> Rgb {
        if let Some(c) = self.term.colors()[i] {
            return c;
        }
        let t = |i: usize| {
            let v = self.theme[i];
            Rgb { r: (v >> 16) as u8, g: (v >> 8) as u8, b: v as u8 }
        };
        match i {
            0..=15 => t(i),
            16..=231 => {
                let level = |n: usize| if n == 0 { 0 } else { (n * 40 + 55) as u8 };
                let n = i - 16;
                Rgb { r: level(n / 36), g: level(n / 6 % 6), b: level(n % 6) }
            }
            232..=255 => {
                let v = ((i - 232) * 10 + 8) as u8;
                Rgb { r: v, g: v, b: v }
            }
            _ if i == NamedColor::Background as usize => t(17),
            _ if i == NamedColor::Cursor as usize => t(18),
            _ if (NamedColor::DimBlack as usize..=NamedColor::DimWhite as usize).contains(&i) => {
                dim(self.indexed(i - NamedColor::DimBlack as usize))
            }
            _ if i == NamedColor::DimForeground as usize => dim(self.indexed(NamedColor::Foreground as usize)),
            _ => t(16),
        }
    }

    fn color(&self, color: Color) -> Rgb {
        match color {
            Color::Spec(rgb) => rgb,
            Color::Indexed(i) => self.indexed(i as usize),
            Color::Named(n) => self.indexed(n as usize),
        }
    }

    // --- Drawing ---

    /// The visible screen: [`HEADER`] integers, `cols * rows` cells of
    /// [`CELL`] integers, then the combining characters as
    /// `count, (cell index, n, code points...)...`.
    ///
    /// Header: cols, rows, cursor column, cursor row (-1 if not visible),
    /// cursor shape (0 block, 1 underline, 2 beam, 3 hollow), blinking,
    /// lines scrolled back, history size, mode bits, background, cursor
    /// color, whether there is a selection.
    pub fn snapshot(&self, out: &mut Vec<i32>) {
        let (cols, rows) = (self.size.cols, self.size.rows);
        let content = self.term.renderable_content();
        let argb = |c: Rgb| (0xff00_0000 | (c.r as u32) << 16 | (c.g as u32) << 8 | c.b as u32) as i32;
        let default_bg = self.indexed(NamedColor::Background as usize);
        let selection_bg = {
            let v = self.theme[19];
            Rgb { r: (v >> 16) as u8, g: (v >> 8) as u8, b: v as u8 }
        };
        let offset = content.display_offset as i32;
        let cursor_row = content.cursor.point.line.0 + offset;
        let shape = match content.cursor.shape {
            CursorShape::Block => 0,
            CursorShape::Underline => 1,
            CursorShape::Beam => 2,
            CursorShape::HollowBlock => 3,
            CursorShape::Hidden => -1,
        };
        let visible = shape >= 0 && (0..rows as i32).contains(&cursor_row);

        out.clear();
        out.extend_from_slice(&[
            cols as i32,
            rows as i32,
            content.cursor.point.column.0 as i32,
            if visible { cursor_row } else { -1 },
            shape,
            self.term.cursor_style().blinking as i32,
            offset,
            self.term.grid().history_size() as i32,
            content.mode.bits() as i32,
            argb(default_bg),
            argb(self.indexed(NamedColor::Cursor as usize)),
            content.selection.is_some() as i32,
        ]);

        let mut extras: Vec<i32> = vec![0];
        for (i, cell) in content.display_iter.take(cols * rows).enumerate() {
            let f = cell.flags;
            let mut flags = f.bits() as i32;
            let mut fg = self.color(cell.fg);
            let mut bg = self.color(cell.bg);
            if f.contains(Flags::DIM) {
                fg = dim(fg);
            }
            let underline = cell.underline_color().map_or(fg, |c| self.color(c));
            if f.contains(Flags::INVERSE) {
                std::mem::swap(&mut fg, &mut bg);
            }
            if content.selection.is_some_and(|s| s.contains(cell.point)) {
                bg = selection_bg;
            }
            if f.contains(Flags::HIDDEN) {
                fg = bg;
            }
            if bg == default_bg {
                flags |= FLAG_DEFAULT_BG;
            }
            if cell.hyperlink().is_some() {
                flags |= FLAG_LINK;
            }
            if let Some(marks) = cell.zerowidth().filter(|m| !m.is_empty()) {
                flags |= FLAG_EXTRA;
                extras[0] += 1;
                extras.extend([i as i32, marks.len() as i32]);
                extras.extend(marks.iter().map(|&c| c as i32));
            }
            let c = if cell.c == '\t' { ' ' } else { cell.c };
            out.extend_from_slice(&[c as i32, argb(fg), argb(bg), flags, argb(underline)]);
        }
        out.extend_from_slice(&extras);
    }

    // --- Scrollback and selection ---

    pub fn scroll(&mut self, lines: i32) {
        self.term.scroll_display(Scroll::Delta(lines));
    }

    pub fn scroll_to_bottom(&mut self) {
        self.term.scroll_display(Scroll::Bottom);
    }

    fn point(&self, col: i32, row: i32) -> Point {
        let row = row.clamp(0, self.size.rows as i32 - 1) as usize;
        let col = col.clamp(0, self.size.cols as i32 - 1) as usize;
        viewport_to_point(self.term.grid().display_offset(), Point::new(row, Column(col)))
    }

    /// `kind`: 0 characters, 1 words, 2 lines.
    pub fn select_start(&mut self, kind: i32, col: i32, row: i32, right_half: bool) {
        let ty = match kind {
            1 => SelectionType::Semantic,
            2 => SelectionType::Lines,
            _ => SelectionType::Simple,
        };
        self.term.selection = Some(Selection::new(ty, self.point(col, row), side(right_half)));
    }

    pub fn select_update(&mut self, col: i32, row: i32, right_half: bool) {
        let point = self.point(col, row);
        if let Some(s) = &mut self.term.selection {
            s.update(point, side(right_half));
        }
    }

    pub fn select_clear(&mut self) {
        self.term.selection = None;
    }

    pub fn selected_text(&self) -> Option<String> {
        self.term.selection_to_string().filter(|s| !s.is_empty())
    }

    /// The link under a visible cell: an OSC 8 hyperlink, or a URL in the text.
    pub fn link_at(&self, col: i32, row: i32) -> Option<String> {
        let point = self.point(col, row);
        let grid = self.term.grid();
        if let Some(link) = grid[point].hyperlink() {
            return Some(link.uri().to_string());
        }
        // The whole logical line, over soft wraps.
        let last = Column(self.size.cols - 1);
        let wraps = |line: Line| grid[line][last].flags.contains(Flags::WRAPLINE);
        let mut start = point.line;
        while start > grid.topmost_line() && wraps(start - 1) {
            start -= 1;
        }
        let mut text: Vec<char> = Vec::new();
        let mut line = start;
        loop {
            text.extend((0..self.size.cols).map(|c| {
                let cell: &Cell = &grid[line][Column(c)];
                cell.c
            }));
            if line >= grid.bottommost_line() || !wraps(line) {
                break;
            }
            line += 1;
        }
        let at = (point.line.0 - start.0) as usize * self.size.cols + point.column.0;
        url_at(&text, at)
    }
}

fn side(right_half: bool) -> Side {
    if right_half {
        Side::Right
    } else {
        Side::Left
    }
}

fn dim(c: Rgb) -> Rgb {
    let d = |v: u8| (v as u16 * 2 / 3) as u8;
    Rgb { r: d(c.r), g: d(c.g), b: d(c.b) }
}

fn url_at(text: &[char], at: usize) -> Option<String> {
    let stops = |c: char| c.is_whitespace() || c.is_control() || "\"'<>`│|".contains(c);
    if stops(*text.get(at)?) {
        return None;
    }
    let from = text[..at].iter().rposition(|&c| stops(c)).map_or(0, |i| i + 1);
    let to = text[at..].iter().position(|&c| stops(c)).map_or(text.len(), |i| at + i);
    let word: String = text[from..to].iter().collect();
    let start = ["https://", "http://"].iter().filter_map(|s| word.find(s)).min()?;
    let mut url = word[start..].trim_end_matches(['.', ',', ';', ':', '!', '?']);
    // "(see https://x.y/z)": the bracket belongs to the sentence.
    for (open, close) in [('(', ')'), ('[', ']')] {
        if url.ends_with(close) && !url.contains(open) {
            url = &url[..url.len() - 1];
        }
    }
    Some(url.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn terminal(cols: usize, rows: usize) -> Terminal {
        Terminal::new(Size { cols, rows, cell_w: 10, cell_h: 20 }, 100)
    }

    fn cell(t: &Terminal, col: usize, row: usize) -> Vec<i32> {
        let mut v = Vec::new();
        t.snapshot(&mut v);
        let at = HEADER + (row * t.size.cols + col) * CELL;
        v[at..at + CELL].to_vec()
    }

    #[test]
    fn colors_and_styles() {
        let mut t = terminal(20, 3);
        t.feed(b"\x1b[31mr\x1b[38;5;196mi\x1b[38;2;1;2;3mt\x1b[0;1;3;4:3;58:2::9:8:7mu\x1b[0;7mv");
        assert_eq!(cell(&t, 0, 0)[1] as u32, 0xff000000 | DEFAULT_THEME[1]);
        assert_eq!(cell(&t, 1, 0)[1] as u32, 0xffff0000);
        assert_eq!(cell(&t, 2, 0)[1] as u32, 0xff010203);
        let u = cell(&t, 3, 0);
        let want = Flags::BOLD | Flags::ITALIC | Flags::UNDERCURL;
        assert_eq!(u[3] & 0xffff, want.bits() as i32);
        assert_eq!(u[4] as u32, 0xff090807);
        let v = cell(&t, 4, 0);
        assert_eq!(v[2] as u32, 0xff000000 | DEFAULT_THEME[16]);
        assert_eq!(v[3] & FLAG_DEFAULT_BG, 0);
    }

    #[test]
    fn wide_and_combining() {
        let mut t = terminal(10, 2);
        t.feed("世e\u{301}".as_bytes());
        assert!(cell(&t, 0, 0)[3] & Flags::WIDE_CHAR.bits() as i32 != 0);
        assert!(cell(&t, 2, 0)[3] & FLAG_EXTRA != 0);
        let mut v = Vec::new();
        t.snapshot(&mut v);
        assert_eq!(&v[HEADER + 20 * CELL..], &[1, 2, 1, 0x301]);
    }

    #[test]
    fn effects() {
        let mut t = terminal(20, 3);
        assert_eq!(t.feed(b"\x1b]0;hi\x07"), [Effect::Title("hi".into())]);
        assert_eq!(t.feed(b"\x07"), [Effect::Bell]);
        assert_eq!(t.feed(b"\x1b]52;c;YWJj\x07"), [Effect::Copy("abc".into())]);
        assert_eq!(t.feed(b"\x1b]52;c;?\x07"), []);
        assert_eq!(t.feed(b"\x1b[6n"), [Effect::Reply(b"\x1b[1;1R".to_vec())]);
        assert_eq!(
            t.feed(b"\x1b]11;?\x07"),
            [Effect::Reply(b"\x1b]11;rgb:1010/1010/1010\x07".to_vec())]
        );
    }

    #[test]
    fn selection_and_scrollback() {
        let mut t = terminal(10, 2);
        t.feed(b"one two\r\nb\r\nc");
        t.scroll(1);
        t.select_start(1, 5, 0, false);
        assert_eq!(t.selected_text().unwrap(), "two");
        t.select_start(0, 0, 0, false);
        t.select_update(2, 0, true);
        assert_eq!(t.selected_text().unwrap(), "one");
    }

    #[test]
    fn links() {
        let mut t = terminal(20, 4);
        t.feed(b"(https://example.com/a/b).\r\n\x1b]8;;http://h/\x07here\x1b]8;;\x07");
        assert_eq!(t.link_at(3, 0).unwrap(), "https://example.com/a/b");
        assert_eq!(t.link_at(2, 1).unwrap(), "https://example.com/a/b");
        assert_eq!(t.link_at(1, 2).unwrap(), "http://h/");
        assert_eq!(t.link_at(10, 2), None);
    }
}

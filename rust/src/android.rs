//! JNI bindings for `com.rustshell.client.Native`.

use std::path::PathBuf;
use std::sync::{Arc, Once};

use jni::objects::{GlobalRef, JClass, JIntArray, JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jobjectArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};

use crate::input;
use crate::keys::{self, Parsed};
use crate::session::{Host, HostEvent, Session, Target};
use crate::ssh::{Login, SshConfig};
use crate::terminal::{Size, Terminal, Theme};

struct JavaHost {
    vm: JavaVM,
    callback: GlobalRef,
}

impl JavaHost {
    fn call(&self, f: impl FnOnce(&mut JNIEnv<'_>, &JObject<'_>) -> jni::errors::Result<()>) {
        // Session threads end by themselves; attached as daemons they detach
        // when they do.
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else { return };
        let result = env.with_local_frame(16, |env| f(env, self.callback.as_obj()));
        if let Err(e) = result {
            log::error!("callback failed: {e}");
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
    }
}

impl Host for JavaHost {
    fn redraw(&self) {
        self.call(|env, cb| env.call_method(cb, "onRedraw", "()V", &[]).map(drop));
    }

    fn event(&self, event: HostEvent) {
        self.call(|env, cb| match event {
            HostEvent::Title(t) => {
                let t = env.new_string(t)?;
                env.call_method(cb, "onTitle", "(Ljava/lang/String;)V", &[JValue::Object(&t)]).map(drop)
            }
            HostEvent::Bell => env.call_method(cb, "onBell", "()V", &[]).map(drop),
            HostEvent::Copy(t) => {
                let t = env.new_string(t)?;
                env.call_method(cb, "onCopy", "(Ljava/lang/String;)V", &[JValue::Object(&t)]).map(drop)
            }
            HostEvent::Connected => env.call_method(cb, "onConnected", "()V", &[]).map(drop),
            HostEvent::HostKey { changed, host, algorithm, fingerprint } => {
                let (h, a, f) = (env.new_string(host)?, env.new_string(algorithm)?, env.new_string(fingerprint)?);
                env.call_method(
                    cb,
                    "onHostKey",
                    "(ZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                    &[JValue::Bool(changed as u8), JValue::Object(&h), JValue::Object(&a), JValue::Object(&f)],
                )
                .map(drop)
            }
            HostEvent::Prompt { title, prompts } => {
                let title = env.new_string(title)?;
                let texts = string_array(env, prompts.iter().map(|(t, _)| t.as_str()))?;
                let echo = env.new_boolean_array(prompts.len() as i32)?;
                let flags: Vec<jboolean> = prompts.iter().map(|(_, e)| *e as u8).collect();
                env.set_boolean_array_region(&echo, 0, &flags)?;
                env.call_method(
                    cb,
                    "onPrompt",
                    "(Ljava/lang/String;[Ljava/lang/String;[Z)V",
                    &[JValue::Object(&title), JValue::Object(&texts), JValue::Object(&echo)],
                )
                .map(drop)
            }
            HostEvent::Ended { message, error } => {
                let m = env.new_string(message)?;
                env.call_method(cb, "onEnded", "(Ljava/lang/String;Z)V", &[JValue::Object(&m), JValue::Bool(error as u8)])
                    .map(drop)
            }
        });
    }
}

fn string_array<'l, 'a>(
    env: &mut JNIEnv<'l>, items: impl ExactSizeIterator<Item = &'a str>,
) -> jni::errors::Result<JObjectArray<'l>> {
    let array = env.new_object_array(items.len() as i32, "java/lang/String", JObject::null())?;
    for (i, item) in items.enumerate() {
        let s = env.new_string(item)?;
        env.set_object_array_element(&array, i as i32, &s)?;
        env.delete_local_ref(s)?;
    }
    Ok(array)
}

fn string(env: &mut JNIEnv<'_>, s: &JString<'_>) -> Option<String> {
    if s.is_null() {
        return None;
    }
    env.get_string(s).ok().map(Into::into)
}

fn strings(env: &mut JNIEnv<'_>, array: &JObjectArray<'_>) -> Vec<String> {
    let n = env.get_array_length(array).unwrap_or(0);
    (0..n)
        .filter_map(|i| {
            let s: JString = env.get_object_array_element(array, i).ok()?.into();
            let text = string(env, &s);
            let _ = env.delete_local_ref(s);
            text
        })
        .collect()
}

/// The session behind a handle.
///
/// # Safety
/// `handle` must come from `create` and not have been released; the Kotlin
/// side keeps it in one place and zeroes it on release.
unsafe fn session<'a>(handle: jlong) -> &'a Arc<Session> {
    &*(handle as *const Arc<Session>)
}

fn size(cols: jint, rows: jint, cell_w: jint, cell_h: jint) -> Size {
    Size {
        cols: cols.clamp(2, 1000) as usize,
        rows: rows.clamp(1, 1000) as usize,
        cell_w: cell_w.clamp(1, 1000) as u16,
        cell_h: cell_h.clamp(1, 1000) as u16,
    }
}

macro_rules! export {
    ($name:ident ( $env:ident $(, $arg:ident : $ty:ty)* ) $(-> $ret:ty)? $body:block) => {
        #[no_mangle]
        pub extern "system" fn $name<'l>(
            #[allow(unused_mut, unused_variables)] mut $env: JNIEnv<'l>, _class: JClass<'l> $(, $arg: $ty)*
        ) $(-> $ret)? $body
    };
}

export!(Java_com_rustshell_client_Native_create(env, cols: jint, rows: jint, cell_w: jint, cell_h: jint,
    scrollback: jint, callback: JObject<'l>) -> jlong {
    static LOG: Once = Once::new();
    LOG.call_once(|| {
        android_logger::init_once(
            android_logger::Config::default().with_max_level(log::LevelFilter::Warn).with_tag("rust-shell"),
        );
    });
    let (Ok(vm), Ok(callback)) = (env.get_java_vm(), env.new_global_ref(callback)) else { return 0 };
    let terminal = Terminal::new(size(cols, rows, cell_w, cell_h), scrollback.clamp(0, 100_000) as usize);
    let session = Session::new(Arc::new(JavaHost { vm, callback }), terminal);
    Box::into_raw(Box::new(session)) as jlong
});

export!(Java_com_rustshell_client_Native_release(env, handle: jlong) {
    // SAFETY: called once per handle, see `session`. A running session
    // thread holds its own reference.
    let session = unsafe { Box::from_raw(handle as *mut Arc<Session>) };
    session.disconnect();
});

export!(Java_com_rustshell_client_Native_startShell(env, handle: jlong, program: JString<'l>, home: JString<'l>) {
    let program = string(&mut env, &program).unwrap_or_default();
    let home = string(&mut env, &home).unwrap_or_default();
    unsafe { session(handle) }.start(Target::Shell { program, home });
});

export!(Java_com_rustshell_client_Native_startSsh(env, handle: jlong, host: JString<'l>, port: jint,
    user: JString<'l>, password: JString<'l>, keys: JObjectArray<'l>, jumps: JObjectArray<'l>,
    command: JString<'l>, known_hosts: JString<'l>) {
    let target = Login {
        host: string(&mut env, &host).unwrap_or_default(),
        port: port.clamp(1, 65535) as u16,
        user: string(&mut env, &user).unwrap_or_default(),
        password: string(&mut env, &password),
        keys: strings(&mut env, &keys),
    };
    // Each one is host, port, user, password (or empty) and then its keys.
    let mut hops = Vec::new();
    for i in 0..env.get_array_length(&jumps).unwrap_or(0) {
        let Ok(jump) = env.get_object_array_element(&jumps, i) else { return };
        let mut fields = strings(&mut env, &JObjectArray::from(jump)).into_iter();
        let mut field = || fields.next().unwrap_or_default();
        hops.push(Login {
            host: field(),
            port: field().parse().unwrap_or(22),
            user: field(),
            password: Some(field()).filter(|p| !p.is_empty()),
            keys: fields.collect(),
        });
    }
    let config = SshConfig {
        target,
        jumps: hops,
        command: string(&mut env, &command).filter(|c| !c.trim().is_empty()),
        known_hosts: PathBuf::from(string(&mut env, &known_hosts).unwrap_or_default()),
    };
    unsafe { session(handle) }.start(Target::Ssh(config));
});

export!(Java_com_rustshell_client_Native_disconnect(env, handle: jlong) {
    unsafe { session(handle) }.disconnect();
});

export!(Java_com_rustshell_client_Native_answer(env, handle: jlong, answers: JObjectArray<'l>) {
    let answers = if answers.is_null() { None } else { Some(strings(&mut env, &answers)) };
    unsafe { session(handle) }.answer(answers);
});

export!(Java_com_rustshell_client_Native_resize(env, handle: jlong, cols: jint, rows: jint, cell_w: jint, cell_h: jint) {
    unsafe { session(handle) }.resize(size(cols, rows, cell_w, cell_h));
});

// Returns the length of the snapshot; `out` is filled only if it is large enough.
export!(Java_com_rustshell_client_Native_snapshot(env, handle: jlong, out: JIntArray<'l>) -> jint {
    thread_local!(static BUF: std::cell::RefCell<Vec<i32>> = const { std::cell::RefCell::new(Vec::new()) });
    BUF.with_borrow_mut(|buf| {
        unsafe { session(handle) }.snapshot(buf);
        if env.get_array_length(&out).unwrap_or(0) as usize >= buf.len() {
            let _ = env.set_int_array_region(&out, 0, buf);
        }
        buf.len() as jint
    })
});

export!(Java_com_rustshell_client_Native_setLook(env, handle: jlong, colors: JIntArray<'l>, cursor: jint, blink: jboolean) {
    let mut theme = [0i32; 20];
    if env.get_int_array_region(&colors, 0, &mut theme).is_err() {
        return;
    }
    let session = unsafe { session(handle) };
    {
        let mut t = session.terminal();
        t.set_theme(theme.map(|c| c as u32 & 0xff_ffff) as Theme);
        t.set_cursor(cursor, blink == JNI_TRUE);
    }
    session.changed();
});

// False if `keycode` is not a key this knows, and so perhaps text.
export!(Java_com_rustshell_client_Native_key(env, handle: jlong, keycode: jint, mods: jint) -> jboolean {
    let session = unsafe { session(handle) };
    let mode = session.terminal().mode();
    match input::encode_key(keycode, mods as u32, mode) {
        Some(bytes) => {
            session.type_bytes(bytes);
            JNI_TRUE
        }
        None => JNI_FALSE,
    }
});

export!(Java_com_rustshell_client_Native_text(env, handle: jlong, text: JString<'l>, mods: jint) {
    if let Some(text) = string(&mut env, &text) {
        unsafe { session(handle) }.type_bytes(input::encode_text(&text, mods as u32));
    }
});

export!(Java_com_rustshell_client_Native_paste(env, handle: jlong, text: JString<'l>) {
    if let Some(text) = string(&mut env, &text) {
        unsafe { session(handle) }.paste(&text);
    }
});

// False if the application did not ask for this kind of report.
export!(Java_com_rustshell_client_Native_mouse(env, handle: jlong, button: jint, pressed: jboolean, motion: jboolean,
    col: jint, row: jint, mods: jint) -> jboolean {
    let session = unsafe { session(handle) };
    let (mode, size) = { let t = session.terminal(); (t.mode(), t.size()) };
    let col = col.clamp(0, size.cols as i32 - 1) as usize;
    let row = row.clamp(0, size.rows as i32 - 1) as usize;
    match input::encode_mouse(button as u32, pressed == JNI_TRUE, motion == JNI_TRUE, col, row, mods as u32, mode) {
        Some(bytes) => {
            session.send(bytes);
            JNI_TRUE
        }
        None => JNI_FALSE,
    }
});

export!(Java_com_rustshell_client_Native_scroll(env, handle: jlong, lines: jint) {
    let session = unsafe { session(handle) };
    session.terminal().scroll(lines);
    session.changed();
});

export!(Java_com_rustshell_client_Native_selectStart(env, handle: jlong, kind: jint, col: jint, row: jint, right: jboolean) {
    let session = unsafe { session(handle) };
    session.terminal().select_start(kind, col, row, right == JNI_TRUE);
    session.changed();
});

export!(Java_com_rustshell_client_Native_selectUpdate(env, handle: jlong, col: jint, row: jint, right: jboolean) {
    let session = unsafe { session(handle) };
    session.terminal().select_update(col, row, right == JNI_TRUE);
    session.changed();
});

export!(Java_com_rustshell_client_Native_selectClear(env, handle: jlong) {
    let session = unsafe { session(handle) };
    session.terminal().select_clear();
    session.changed();
});

fn optional(env: &mut JNIEnv<'_>, text: Option<String>) -> jstring {
    text.and_then(|t| env.new_string(t).ok()).map_or(std::ptr::null_mut(), |s| s.into_raw())
}

export!(Java_com_rustshell_client_Native_selectedText(env, handle: jlong) -> jstring {
    let text = unsafe { session(handle) }.terminal().selected_text();
    optional(&mut env, text)
});

export!(Java_com_rustshell_client_Native_linkAt(env, handle: jlong, col: jint, row: jint) -> jstring {
    let link = unsafe { session(handle) }.terminal().link_at(col, row);
    optional(&mut env, link)
});

fn key_array(env: &mut JNIEnv<'_>, k: &keys::KeyInfo) -> jobjectArray {
    let items = [k.private.as_str(), &k.public, &k.algorithm, &k.fingerprint];
    string_array(env, items.into_iter()).map_or(std::ptr::null_mut(), |a| a.into_raw())
}

// [private, public, algorithm, fingerprint]; empty if a passphrase is needed;
// throws if it is not a private key.
export!(Java_com_rustshell_client_Native_parseKey(env, text: JString<'l>, passphrase: JString<'l>) -> jobjectArray {
    let text = string(&mut env, &text).unwrap_or_default();
    let passphrase = string(&mut env, &passphrase);
    match keys::parse(&text, passphrase.as_deref()) {
        Ok(Parsed::Key(k)) => key_array(&mut env, &k),
        Ok(Parsed::NeedsPassphrase) => {
            string_array(&mut env, std::iter::empty()).map_or(std::ptr::null_mut(), |a| a.into_raw())
        }
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", format!("{e:#}"));
            std::ptr::null_mut()
        }
    }
});

export!(Java_com_rustshell_client_Native_generateKey(env, comment: JString<'l>) -> jobjectArray {
    let comment = string(&mut env, &comment).unwrap_or_default();
    match keys::generate(&comment) {
        Ok(k) => key_array(&mut env, &k),
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalStateException", format!("{e:#}"));
            std::ptr::null_mut()
        }
    }
});

// The unsupported directives found, then name, host, user, port, key files
// (one per line), jump and command of each entry, one after another.
export!(Java_com_rustshell_client_Native_parseSshConfig(env, text: JString<'l>) -> jobjectArray {
    let text = string(&mut env, &text).unwrap_or_default();
    let config = crate::ssh_config::parse(&text);
    let mut fields = vec![config.ignored.join(", ")];
    for e in config.entries {
        fields.extend([e.name, e.host, e.user, e.port.to_string(), e.identities.join("\n"), e.jump, e.command]);
    }
    string_array(&mut env, fields.iter().map(String::as_str)).map_or(std::ptr::null_mut(), |a| a.into_raw())
});

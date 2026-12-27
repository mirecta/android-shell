//! Reads the host entries of an OpenSSH client configuration, so all servers
//! can be brought over from a computer at once.

#[derive(Debug, PartialEq, Clone, Default)]
pub struct Entry {
    pub name: String,
    pub host: String,
    pub user: String,
    pub port: u16,
    /// File names (without directories) of every `IdentityFile`.
    pub identities: Vec<String>,
    /// `ProxyJump` as written: `[user@]host[:port],…`; the hosts may be aliases.
    pub jump: String,
    pub command: String,
}

#[derive(Debug, Default)]
pub struct Config {
    pub entries: Vec<Entry>,
    /// Directives present that change which server is reached or how, but
    /// are not supported.
    pub ignored: Vec<&'static str>,
}

/// Every concrete `Host` alias, with values taken as ssh takes them: the
/// first match wins, `Host *` style blocks included.
pub fn parse(text: &str) -> Config {
    let mut ignored = Vec::new();
    let mut ignore = |what| {
        if !ignored.contains(&what) {
            ignored.push(what);
        }
    };
    // (patterns, options) of each block; what precedes the first applies to all.
    let mut blocks: Vec<(Vec<String>, Vec<(String, String)>)> = vec![(vec!["*".into()], vec![])];
    for line in text.trim_start_matches('\u{feff}').lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let Some(at) = line.find(|c: char| c.is_whitespace() || c == '=') else { continue };
        let key = line[..at].to_ascii_lowercase();
        let value = line[at..].trim_start_matches(|c: char| c.is_whitespace() || c == '=').trim();
        match key.as_str() {
            "host" => {
                let patterns = value.split_whitespace().map(|p| p.trim_matches('"').to_string()).collect();
                blocks.push((patterns, vec![]));
            }
            // Conditions this parser does not evaluate: match nothing.
            "match" => {
                ignore("Match");
                blocks.push((vec![], vec![]));
            }
            "include" => ignore("Include"),
            "proxycommand" if !value.eq_ignore_ascii_case("none") => ignore("ProxyCommand"),
            _ => blocks.last_mut().unwrap().1.push((key, value.trim_matches('"').to_string())),
        }
    }

    let mut out: Vec<Entry> = Vec::new();
    for alias in blocks.iter().flat_map(|(patterns, _)| patterns) {
        if alias.contains(['*', '?', '!']) || out.iter().any(|e| &e.name == alias) {
            continue;
        }
        let all = |key: &'static str| {
            blocks
                .iter()
                .filter(|(patterns, _)| matches(patterns, alias))
                .flat_map(|(_, options)| options)
                .filter(move |(k, _)| k == key)
                .map(|(_, v)| v.clone())
        };
        let get = |key| all(key).next();
        // `none` switches off what a later block would set.
        let unless_none = |key| get(key).filter(|v| !v.eq_ignore_ascii_case("none")).unwrap_or_default();
        // Unlike the rest, these add up.
        let mut identities: Vec<String> = Vec::new();
        for path in all("identityfile").filter(|p| !p.eq_ignore_ascii_case("none")) {
            let file = path.rsplit(['/', '\\']).next().unwrap().to_string();
            if !file.is_empty() && !identities.contains(&file) {
                identities.push(file);
            }
        }
        out.push(Entry {
            name: alias.clone(),
            host: get("hostname").map_or_else(|| alias.clone(), |h| h.replace("%h", alias)),
            user: get("user").unwrap_or_default(),
            port: get("port").and_then(|p| p.parse().ok()).unwrap_or(22),
            identities,
            jump: unless_none("proxyjump"),
            command: unless_none("remotecommand"),
        });
    }
    Config { entries: out, ignored }
}

fn matches(patterns: &[String], host: &str) -> bool {
    let mut any = false;
    for p in patterns {
        match p.strip_prefix('!') {
            Some(p) if glob(p.as_bytes(), host.as_bytes()) => return false,
            Some(_) => {}
            None => any |= glob(p.as_bytes(), host.as_bytes()),
        }
    }
    any
}

fn glob(p: &[u8], s: &[u8]) -> bool {
    match (p.first(), s.first()) {
        (None, None) => true,
        (Some(b'*'), _) => glob(&p[1..], s) || (!s.is_empty() && glob(p, &s[1..])),
        (Some(b'?'), Some(_)) => glob(&p[1..], &s[1..]),
        (Some(a), Some(b)) if a == b => glob(&p[1..], &s[1..]),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hosts() {
        let e = parse(
            "# c\nHost web web2\n  HostName 10.0.0.1\n  User root\nHost=nas\n Port = 2222\n\
             Host *.lan !x.lan\n User lan\nHost x.lan y.lan\nMatch host z\n User no\nHost *\n User me\n",
        )
        .entries;
        let get = |n: &str| e.iter().find(|e| e.name == n).unwrap().clone();
        assert_eq!(e.len(), 5);
        assert_eq!(get("web2"), Entry { name: "web2".into(), host: "10.0.0.1".into(), user: "root".into(), port: 22, ..Entry::default() });
        assert_eq!(get("nas"), Entry { name: "nas".into(), host: "nas".into(), user: "me".into(), port: 2222, ..Entry::default() });
        assert_eq!(get("x.lan").user, "me");
        assert_eq!(get("y.lan").user, "lan");
    }

    #[test]
    fn keys_jumps_and_commands() {
        let c = parse(
            "\u{feff}Include conf.d/*\nHost gate\n ProxyJump none\n IdentityFile ~/.ssh/gate_key\n\
             Host db\n IdentityFile \"/home/me/my keys/db\"\n RemoteCommand tmux new -A -s main\n\
             Host old\n ProxyCommand ssh -W %h:%p gate\n RemoteCommand none\n\
             Host *\n ProxyJump me@gate:2222\n IdentityFile ~/.ssh/id_ed25519\n",
        );
        let [gate, db, old] = &c.entries[..] else { panic!("{:?}", c.entries) };
        assert_eq!((gate.jump.as_str(), &gate.identities[..]), ("", &["gate_key".into(), "id_ed25519".into()][..]));
        assert_eq!((db.jump.as_str(), &db.identities[..]), ("me@gate:2222", &["db".into(), "id_ed25519".into()][..]));
        assert_eq!((db.command.as_str(), old.command.as_str()), ("tmux new -A -s main", ""));
        assert_eq!(c.ignored, ["Include", "ProxyCommand"]);
    }
}

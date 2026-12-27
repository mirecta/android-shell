//! Private keys: reading every common format, generating new ones.

use anyhow::{Context, Result};
use russh::keys::ssh_key::{private::Ed25519Keypair, LineEnding};
use russh::keys::{decode_secret_key, Error, HashAlg, PrivateKey};

pub struct KeyInfo {
    /// Unencrypted OpenSSH private key; the app seals it before storing.
    pub private: String,
    /// The `authorized_keys` line.
    pub public: String,
    pub algorithm: String,
    pub fingerprint: String,
}

pub enum Parsed {
    Key(KeyInfo),
    /// A passphrase is missing or wrong.
    NeedsPassphrase,
}

fn info(key: &PrivateKey) -> Result<KeyInfo> {
    Ok(KeyInfo {
        private: key.to_openssh(LineEnding::LF).context("encoding the key")?.to_string(),
        public: key.public_key().to_openssh().context("encoding the public key")?,
        algorithm: key.algorithm().to_string(),
        fingerprint: key.fingerprint(HashAlg::Sha256).to_string(),
    })
}

/// Reads an OpenSSH, PEM (PKCS#1, PKCS#8, SEC1) or PuTTY (.ppk) private key.
pub fn parse(text: &str, passphrase: Option<&str>) -> Result<Parsed> {
    let text = text.trim_start_matches('\u{feff}').replace("\r\n", "\n");
    let text = format!("{}\n", text.trim());
    let encrypted = is_encrypted(&text);
    match decode_secret_key(&text, passphrase) {
        Ok(key) if key.is_encrypted() => Ok(Parsed::NeedsPassphrase),
        Ok(key) => Ok(Parsed::Key(info(&key)?)),
        Err(Error::KeyIsEncrypted) => Ok(Parsed::NeedsPassphrase),
        // A wrong passphrase surfaces as any of several decoding errors.
        Err(_) if encrypted => Ok(Parsed::NeedsPassphrase),
        Err(e) => Err(e).context("not a usable private key"),
    }
}

fn is_encrypted(text: &str) -> bool {
    if text.contains("BEGIN OPENSSH PRIVATE KEY") {
        return PrivateKey::from_openssh(text).is_ok_and(|k| k.is_encrypted());
    }
    text.contains("Proc-Type: 4,ENCRYPTED")
        || text.contains("BEGIN ENCRYPTED PRIVATE KEY")
        || (text.starts_with("PuTTY-User-Key-File")
            && text.lines().any(|l| l.starts_with("Encryption:") && !l.contains("none")))
}

pub fn generate(comment: &str) -> Result<KeyInfo> {
    let mut seed = [0u8; 32];
    std::io::Read::read_exact(&mut std::fs::File::open("/dev/urandom")?, &mut seed)?;
    let mut key = PrivateKey::from(Ed25519Keypair::from_seed(&seed));
    key.set_comment(comment);
    info(&key)
}

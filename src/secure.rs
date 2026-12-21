//! Pairing and encryption for the phone remote (docs/phone-remote.md, protocol v2).
//!
//! Pairing runs SPAKE2 (RFC 9382, P-256, SHA-256, HKDF, HMAC) with the PIN as the password. The
//! PIN never crosses the network, and neither someone listening nor someone in the middle learns
//! anything to test guesses against: a wrong guess costs one of the few tries a PIN has. Both
//! sides end up with the same random key, which later encrypts every request and reply with
//! AES-256-GCM. Knowing the key is also what proves that the PC is the one that was paired.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Key, Nonce};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use p256::elliptic_curve::ops::Reduce;
use p256::elliptic_curve::sec1::{FromEncodedPoint, ToEncodedPoint};
use p256::elliptic_curve::Group;
use p256::{AffinePoint, EncodedPoint, ProjectivePoint, Scalar, U256};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::time::{Duration, Instant};

/// The SPAKE2 constants for P-256.
const M: &str = "02886e2f97ace46e55ba9dd7242579f2993b64e16ef3dcab95afd497333d8fa12f";
const N: &str = "03d8bbd6c639c62937b04d997f38c3770719c629d7014d49a24b4f98baa1292b49";
/// Identity of the phone in the transcript; the PC uses its ID.
const PHONE: &[u8] = b"phone";

/// A PIN works for one phone, a few tries and a few minutes.
const PIN_TRIES: u32 = 5;
const PIN_LIFETIME: Duration = Duration::from_secs(10 * 60);
const MAX_PHONES: usize = 20;
const NONCE_LEN: usize = 12;

/// A paired phone app, stored in `config.json`.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
pub struct Phone {
    pub id: String,
    pub name: String,
    /// 64 hex characters shared only with that app.
    pub key: String,
}

pub fn random<const LEN: usize>() -> [u8; LEN] {
    let mut out = [0u8; LEN];
    getrandom::getrandom(&mut out).expect("Windows random number generator");
    out
}

pub fn random_id() -> String {
    hex(&random::<16>())
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn unhex(text: &str) -> Option<Vec<u8>> {
    if text.len() % 2 != 0 || !text.is_ascii() {
        return None;
    }
    (0..text.len()).step_by(2).map(|i| u8::from_str_radix(&text[i..i + 2], 16).ok()).collect()
}

fn hkdf(salt: &[u8], secret: &[u8], info: &[u8]) -> [u8; 32] {
    let mut out = [0u8; 32];
    Hkdf::<Sha256>::new(Some(salt), secret).expand(info, &mut out).expect("32 bytes is a valid length");
    out
}

fn mac(key: &[u8], data: &[u8]) -> Hmac<Sha256> {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("any key length works");
    mac.update(data);
    mac
}

// ------------------------------------------------------------------ SPAKE2

fn scalar(bytes: &[u8; 32]) -> Scalar {
    <Scalar as Reduce<U256>>::reduce(U256::from_be_slice(bytes))
}

/// A valid point on the curve other than infinity, or nothing.
fn point(bytes: &[u8]) -> Option<ProjectivePoint> {
    let encoded = EncodedPoint::from_bytes(bytes).ok()?;
    let point: Option<AffinePoint> = AffinePoint::from_encoded_point(&encoded).into();
    let point = ProjectivePoint::from(point?);
    (!bool::from(point.is_identity())).then_some(point)
}

fn encode(point: ProjectivePoint) -> Vec<u8> {
    point.to_affine().to_encoded_point(false).as_bytes().to_vec()
}

/// What both sides derive from a finished exchange.
struct Agreed {
    transcript: Vec<u8>,
    shared: [u8; 16],
    confirm_a: [u8; 16],
    confirm_b: [u8; 16],
}

fn agree(a: &[u8], b: &[u8], pa: &[u8], pb: &[u8], k: &[u8], w: &Scalar) -> Agreed {
    let mut transcript = Vec::new();
    for part in [a, b, pa, pb, k, w.to_bytes().as_slice()] {
        transcript.extend_from_slice(&(part.len() as u64).to_le_bytes());
        transcript.extend_from_slice(part);
    }
    let hash = Sha256::digest(&transcript);
    let (ke, ka) = hash.split_at(16);
    let keys = hkdf(&[], ka, b"ConfirmationKeys");
    let half = |bytes: &[u8]| -> [u8; 16] { bytes.try_into().expect("half of 32 bytes") };
    Agreed { transcript, shared: half(ke), confirm_a: half(&keys[..16]), confirm_b: half(&keys[16..]) }
}

/// The PC's side (B): answers the phone's `pa` with `pb` and the agreed keys.
fn respond(w: &Scalar, y: &Scalar, a: &[u8], b: &[u8], pa: &[u8]) -> Option<(Vec<u8>, Agreed)> {
    let (m, n) = (point(&unhex(M)?)?, point(&unhex(N)?)?);
    let peer = point(pa)?;
    let pb = encode(ProjectivePoint::GENERATOR * *y + n * *w);
    let k = (peer - m * *w) * *y;
    if bool::from(k.is_identity()) {
        return None;
    }
    let agreed = agree(a, b, pa, &pb, &encode(k), w);
    Some((pb, agreed))
}

fn password(pin: &str, pc_id: &str) -> Scalar {
    scalar(&hkdf(b"PearLite pairing v2", pin.as_bytes(), pc_id.as_bytes()))
}

// ------------------------------------------------------------------ server state

struct Window {
    pin: String,
    tries: u32,
    until: Instant,
    pending: Option<Pending>,
}

struct Pending {
    session: String,
    name: String,
    agreed: Agreed,
}

struct Known {
    phone: Phone,
    /// Highest request number seen, so a recorded request can't be sent again.
    last: u64,
}

#[derive(Debug, PartialEq)]
pub enum PairError {
    /// No PIN is being shown, or it ran out of tries or time.
    Closed,
    WrongPin,
    Bad,
}

/// Everything secret the remote server holds.
pub struct Vault {
    pub pc_id: String,
    /// New at every start; part of every key, so old recordings are useless after a restart.
    pub boot: String,
    window: Option<Window>,
    phones: Vec<Known>,
}

impl Vault {
    pub fn new(pc_id: String, phones: Vec<Phone>) -> Self {
        let phones = phones.into_iter().map(|phone| Known { phone, last: 0 }).collect();
        Self { pc_id, boot: random_id(), window: None, phones }
    }

    /// Starts accepting one phone and returns the PIN to show.
    pub fn open_pairing(&mut self) -> String {
        // 64 random bits make the remainder even enough for six digits.
        let pin = format!("{:06}", u64::from_be_bytes(random()) % 1_000_000);
        self.open_with(pin.clone(), PIN_LIFETIME);
        pin
    }

    fn open_with(&mut self, pin: String, lifetime: Duration) {
        self.window = Some(Window { pin, tries: PIN_TRIES, until: Instant::now() + lifetime, pending: None });
    }

    pub fn forget_phones(&mut self) {
        self.phones.clear();
        self.window = None;
    }

    pub fn phones(&self) -> Vec<Phone> {
        self.phones.iter().map(|k| k.phone.clone()).collect()
    }

    /// First step. Counts as a try even if the phone never confirms, so guesses can't be free.
    pub fn pair_start(&mut self, name: &str, pa: &[u8]) -> Result<(String, Vec<u8>), PairError> {
        let window = self.window.as_mut().filter(|w| w.until > Instant::now()).ok_or(PairError::Closed)?;
        if window.tries == 0 {
            self.window = None;
            return Err(PairError::Closed);
        }
        let w = password(&window.pin, &self.pc_id);
        let (pb, agreed) =
            respond(&w, &scalar(&random()), PHONE, self.pc_id.as_bytes(), pa).ok_or(PairError::Bad)?;
        window.tries -= 1;
        let session = random_id();
        let name = name.chars().filter(|c| !c.is_control()).take(60).collect();
        window.pending = Some(Pending { session: session.clone(), name, agreed });
        Ok((session, pb))
    }

    /// Second step: the phone proves it knew the PIN, then the PC does. Returns the new phone and
    /// the PC's proof.
    pub fn pair_finish(&mut self, session: &str, proof: &[u8]) -> Result<(Phone, Vec<u8>), PairError> {
        let window = self.window.as_mut().filter(|w| w.until > Instant::now()).ok_or(PairError::Closed)?;
        let pending = window.pending.take().filter(|p| p.session == session).ok_or(PairError::Bad)?;
        let agreed = pending.agreed;
        if mac(&agreed.confirm_a, &agreed.transcript).verify_slice(proof).is_err() {
            if window.tries == 0 {
                self.window = None;
            }
            return Err(PairError::WrongPin);
        }
        let answer = mac(&agreed.confirm_b, &agreed.transcript).finalize().into_bytes().to_vec();
        self.window = None;
        let phone = Phone {
            id: random_id(),
            name: pending.name,
            key: hex(&hkdf(&[], &agreed.shared, b"PearLite device key")),
        };
        // Pairing the same app again replaces it.
        self.phones.retain(|k| k.phone.name != phone.name);
        if self.phones.len() >= MAX_PHONES {
            self.phones.remove(0);
        }
        self.phones.push(Known { phone: phone.clone(), last: 0 });
        Ok((phone, answer))
    }

    fn cipher(&self, phone: &str, direction: &str) -> Option<Aes256Gcm> {
        let known = self.phones.iter().find(|k| k.phone.id == phone)?;
        let key = hkdf(self.boot.as_bytes(), &unhex(&known.phone.key)?, direction.as_bytes());
        Some(Aes256Gcm::new(Key::<Aes256Gcm>::from_slice(&key)))
    }

    /// Decrypts request number `n`. Nothing for an unknown phone, a wrong key, a changed message
    /// or one that was already used.
    pub fn open(&mut self, phone: &str, n: u64, data: &[u8]) -> Option<Vec<u8>> {
        let (nonce, sealed) = data.split_at_checked(NONCE_LEN)?;
        let aad = format!("{phone}|{n}");
        let plain = self
            .cipher(phone, "phone to pc")?
            .decrypt(Nonce::from_slice(nonce), Payload { msg: sealed, aad: aad.as_bytes() })
            .ok()?;
        let known = self.phones.iter_mut().find(|k| k.phone.id == phone)?;
        if n <= known.last {
            return None;
        }
        known.last = n;
        Some(plain)
    }

    /// Encrypts the reply to request `n`, so it can't be passed off as the reply to another one.
    pub fn seal(&self, phone: &str, n: u64, plain: &[u8]) -> Option<Vec<u8>> {
        let nonce = random::<NONCE_LEN>();
        let aad = format!("{phone}|{n}");
        let sealed = self
            .cipher(phone, "pc to phone")?
            .encrypt(Nonce::from_slice(&nonce), Payload { msg: plain, aad: aad.as_bytes() })
            .ok()?;
        Some([nonce.as_slice(), &sealed].concat())
    }
}

/// The phone's side, for tests.
#[cfg(test)]
pub mod phone {
    use super::*;

    pub struct Client {
        pub id: String,
        pub key: String,
        pub boot: String,
    }

    pub struct Attempt {
        w: Scalar,
        x: Scalar,
        pub pa: Vec<u8>,
        pc_id: String,
    }

    pub fn begin(pin: &str, pc_id: &str) -> Attempt {
        let (w, x) = (password(pin, pc_id), scalar(&random()));
        let pa = encode(ProjectivePoint::GENERATOR * x + point(&unhex(M).unwrap()).unwrap() * w);
        Attempt { w, x, pa, pc_id: pc_id.into() }
    }

    impl Attempt {
        /// Proof to send, the proof to expect, and the key.
        pub fn finish(&self, pb: &[u8]) -> (Vec<u8>, Vec<u8>, String) {
            let k = (point(pb).unwrap() - point(&unhex(N).unwrap()).unwrap() * self.w) * self.x;
            let agreed = agree(PHONE, self.pc_id.as_bytes(), &self.pa, pb, &encode(k), &self.w);
            let proof = |key: &[u8]| mac(key, &agreed.transcript).finalize().into_bytes().to_vec();
            (proof(&agreed.confirm_a), proof(&agreed.confirm_b), hex(&hkdf(&[], &agreed.shared, b"PearLite device key")))
        }
    }

    impl Client {
        fn cipher(&self, direction: &str) -> Aes256Gcm {
            let key = hkdf(self.boot.as_bytes(), &unhex(&self.key).unwrap(), direction.as_bytes());
            Aes256Gcm::new(Key::<Aes256Gcm>::from_slice(&key))
        }

        pub fn seal(&self, n: u64, plain: &str) -> Vec<u8> {
            let nonce = random::<NONCE_LEN>();
            let aad = format!("{}|{n}", self.id);
            let sealed = self
                .cipher("phone to pc")
                .encrypt(Nonce::from_slice(&nonce), Payload { msg: plain.as_bytes(), aad: aad.as_bytes() })
                .unwrap();
            [nonce.as_slice(), &sealed].concat()
        }

        pub fn open(&self, n: u64, data: &[u8]) -> Option<Vec<u8>> {
            let aad = format!("{}|{n}", self.id);
            self.cipher("pc to phone")
                .decrypt(Nonce::from_slice(&data[..NONCE_LEN]), Payload { msg: &data[NONCE_LEN..], aad: aad.as_bytes() })
                .ok()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bytes(text: &str) -> Vec<u8> {
        unhex(text).unwrap()
    }

    fn fixed(text: &str) -> Scalar {
        scalar(&bytes(text).try_into().unwrap())
    }

    /// First test vector of RFC 9382, appendix B.
    #[test]
    fn matches_the_rfc() {
        let w = fixed("2ee57912099d31560b3a44b1184b9b4866e904c49d12ac5042c97dca461b1a5f");
        let y = fixed("dcb60106f276b02606d8ef0a328c02e4b629f84f89786af5befb0bc75b6e66be");
        let pa = bytes("04a56fa807caaa53a4d28dbb9853b9815c61a411118a6fe516a8798434751470f9010153ac33d0d5f2047ffdb1a3e42c9b4e6be662766e1eeb4116988ede5f912c");
        let (pb, agreed) = respond(&w, &y, b"server", b"client", &pa).unwrap();
        assert_eq!(hex(&pb), "0406557e482bd03097ad0cbaa5df82115460d951e3451962f1eaf4367a420676d09857ccbc522686c83d1852abfa8ed6e4a1155cf8f1543ceca528afb591a1e0b7");
        assert_eq!(hex(&agreed.shared), "0e0672dc86f8e45565d338b0540abe69");
        assert_eq!(hex(&agreed.confirm_a), "00c12546835755c86d8c0db7851ae86f");
        assert_eq!(hex(&agreed.confirm_b), "a9fa3406c3b781b93d804485430ca27a");
        let proof = |key: &[u8]| hex(&mac(key, &agreed.transcript).finalize().into_bytes());
        assert_eq!(proof(&agreed.confirm_a), "58ad4aa88e0b60d5061eb6b5dd93e80d9c4f00d127c65b3b35b1b5281fee38f0");
        assert_eq!(proof(&agreed.confirm_b), "d3e2e547f1ae04f2dbdbf0fc4b79f8ecff2dff314b5d32fe9fcef2fb26dc459b");
    }

    fn vault() -> Vault {
        let mut vault = Vault::new("pc".into(), Vec::new());
        vault.open_with("123456".into(), PIN_LIFETIME);
        vault
    }

    fn pair(vault: &mut Vault, pin: &str) -> Result<phone::Client, PairError> {
        let attempt = phone::begin(pin, "pc");
        let (session, pb) = vault.pair_start("Phone", &attempt.pa)?;
        let (proof, expected, key) = attempt.finish(&pb);
        let (phone, answer) = vault.pair_finish(&session, &proof)?;
        assert_eq!(answer, expected);
        assert_eq!(phone.key, key);
        Ok(phone::Client { id: phone.id, key, boot: vault.boot.clone() })
    }

    #[test]
    fn the_right_pin_pairs_one_phone() {
        let mut vault = vault();
        assert!(pair(&mut vault, "123456").is_ok());
        assert_eq!(vault.phones().len(), 1);
        assert_eq!(pair(&mut vault, "123456").err(), Some(PairError::Closed), "a PIN works once");
    }

    #[test]
    fn a_pin_has_five_tries() {
        let mut vault = vault();
        for _ in 0..5 {
            assert_eq!(pair(&mut vault, "000000").err(), Some(PairError::WrongPin));
        }
        assert_eq!(pair(&mut vault, "123456").err(), Some(PairError::Closed));
        // Starting without finishing costs a try too.
        vault.open_with("123456".into(), PIN_LIFETIME);
        for _ in 0..5 {
            assert!(vault.pair_start("Phone", &phone::begin("000000", "pc").pa).is_ok());
        }
        assert_eq!(pair(&mut vault, "123456").err(), Some(PairError::Closed));
    }

    #[test]
    fn pairing_needs_an_open_window() {
        let mut vault = Vault::new("pc".into(), Vec::new());
        assert_eq!(pair(&mut vault, "123456").err(), Some(PairError::Closed));
        vault.open_with("123456".into(), Duration::ZERO);
        assert_eq!(pair(&mut vault, "123456").err(), Some(PairError::Closed), "expired");
    }

    #[test]
    fn invalid_points_are_rejected() {
        let mut vault = vault();
        for bad in [vec![], vec![0], vec![4; 65], bytes(&M[..64])] {
            assert_eq!(vault.pair_start("Phone", &bad).err(), Some(PairError::Bad));
        }
    }

    #[test]
    fn messages_are_private_and_used_once() {
        let mut vault = vault();
        let client = pair(&mut vault, "123456").unwrap();
        let sealed = client.seal(7, "hello");
        assert!(!sealed.windows(5).any(|w| w == b"hello"));
        assert_eq!(vault.open(&client.id, 8, &sealed), None, "the number is protected");
        assert_eq!(vault.open(&client.id, 7, &sealed).as_deref(), Some(b"hello".as_slice()));
        assert_eq!(vault.open(&client.id, 7, &sealed), None, "replayed");
        assert_eq!(vault.open(&client.id, 6, &client.seal(6, "old")), None, "out of order");
        let mut changed = client.seal(9, "hello");
        *changed.last_mut().unwrap() ^= 1;
        assert_eq!(vault.open(&client.id, 9, &changed), None);
        assert_eq!(vault.open("nobody", 9, &client.seal(9, "x")), None);

        let reply = vault.seal(&client.id, 7, b"world").unwrap();
        assert_eq!(client.open(7, &reply).as_deref(), Some(b"world".as_slice()));
        assert_eq!(client.open(8, &reply), None, "a reply belongs to one request");
    }

    #[test]
    fn a_restart_makes_recordings_useless_and_forgetting_works() {
        let mut first = vault();
        let mut client = pair(&mut first, "123456").unwrap();
        let recorded = client.seal(1, "next");
        let mut restarted = Vault::new("pc".into(), first.phones());
        assert_eq!(restarted.open(&client.id, 1, &recorded), None);
        client.boot = restarted.boot.clone();
        assert!(restarted.open(&client.id, 1, &client.seal(1, "next")).is_some());
        restarted.forget_phones();
        assert_eq!(restarted.open(&client.id, 2, &client.seal(2, "next")), None);
    }

    #[test]
    fn pins_are_six_digits() {
        let mut vault = vault();
        for _ in 0..50 {
            let pin = vault.open_pairing();
            assert!(pin.len() == 6 && pin.bytes().all(|b| b.is_ascii_digit()));
        }
    }
}

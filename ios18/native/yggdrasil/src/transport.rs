//! TLS framing used by the Android Yggdrasil transport. All message envelopes remain encrypted and signed by Submarine.
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex, RwLock};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};
use rcgen::{CertificateParams, KeyPair, PKCS_ECDSA_P256_SHA256};
use rustls::{CertificateError, ClientConfig, DigitallySignedStruct, DistinguishedName, Error, ServerConfig, SignatureScheme};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{oneshot, Semaphore};
use tokio::time::timeout;
use tokio_rustls::{TlsAcceptor, TlsConnector, client::TlsStream};
use x509_parser::prelude::*;

pub(crate) const MAX_ENVELOPE: usize = 30 * 1024 * 1024;
pub(crate) type Fingerprint = [u8; 32];
pub(crate) type ReceiveCallback = extern "C" fn(u64, *const u8, *const u8, usize);
static REQUESTS: AtomicU64 = AtomicU64::new(1);

fn invalid() -> Error { Error::InvalidCertificate(CertificateError::ApplicationVerificationFailure) }

/// Android authenticates the root SPKI (one self-signed cert, or one delegated transfer leaf).
fn identity(chain: &[CertificateDer<'_>]) -> Result<Fingerprint, Error> {
    if !(1..=2).contains(&chain.len()) { return Err(invalid()); }
    let (rest, root) = parse_x509_certificate(chain.last().ok_or_else(invalid)?.as_ref()).map_err(|_| invalid())?;
    if !rest.is_empty() || !root.validity().is_valid() || root.public_key().algorithm.algorithm.to_id_string() != "1.2.840.10045.2.1" { return Err(invalid()); }
    if chain.len() == 2 {
        let (rest, leaf) = parse_x509_certificate(chain[0].as_ref()).map_err(|_| invalid())?;
        let cn = leaf.subject().iter_common_name().next().and_then(|value| value.as_str().ok());
        if !rest.is_empty() || !leaf.validity().is_valid() || cn != Some("Submarine Profile Transfer v1") ||
            leaf.issuer() != root.subject() || leaf.public_key().algorithm.algorithm.to_id_string() != "1.2.840.10045.2.1" ||
            leaf.verify_signature(Some(root.public_key())).is_err() { return Err(invalid()); }
    }
    Ok(Sha256::digest(root.public_key().raw).into())
}

#[derive(Debug)]
struct PeerVerifier {
    allowed: Arc<RwLock<HashSet<Fingerprint>>>,
    provider: Arc<rustls::crypto::CryptoProvider>,
}

impl PeerVerifier {
    fn verify(&self, leaf: &CertificateDer<'_>, chain: &[CertificateDer<'_>]) -> Result<(), Error> {
        let mut certificates = vec![leaf.clone()];
        certificates.extend_from_slice(chain);
        let fingerprint = identity(&certificates)?;
        if self.allowed.read().map(|allowed| allowed.contains(&fingerprint)).unwrap_or(false) { Ok(()) }
        else { Err(invalid()) }
    }
    fn signature(&self, message: &[u8], cert: &CertificateDer<'_>, dss: &DigitallySignedStruct, tls13: bool) -> Result<HandshakeSignatureValid, Error> {
        let algorithms = &self.provider.signature_verification_algorithms;
        if tls13 { rustls::crypto::verify_tls13_signature(message, cert, dss, algorithms) }
        else { rustls::crypto::verify_tls12_signature(message, cert, dss, algorithms) }
    }
    fn schemes(&self) -> Vec<SignatureScheme> { self.provider.signature_verification_algorithms.supported_schemes() }
}

impl ServerCertVerifier for PeerVerifier {
    fn verify_server_cert(&self, leaf: &CertificateDer<'_>, chain: &[CertificateDer<'_>], _name: &ServerName<'_>, _ocsp: &[u8], _now: UnixTime) -> Result<ServerCertVerified, Error> {
        self.verify(leaf, chain)?;
        Ok(ServerCertVerified::assertion())
    }
    fn verify_tls12_signature(&self, message: &[u8], cert: &CertificateDer<'_>, dss: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> { self.signature(message, cert, dss, false) }
    fn verify_tls13_signature(&self, message: &[u8], cert: &CertificateDer<'_>, dss: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> { self.signature(message, cert, dss, true) }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> { self.schemes() }
}

impl ClientCertVerifier for PeerVerifier {
    fn root_hint_subjects(&self) -> &[DistinguishedName] { &[] }
    fn verify_client_cert(&self, leaf: &CertificateDer<'_>, chain: &[CertificateDer<'_>], _now: UnixTime) -> Result<ClientCertVerified, Error> {
        self.verify(leaf, chain)?;
        Ok(ClientCertVerified::assertion())
    }
    fn verify_tls12_signature(&self, message: &[u8], cert: &CertificateDer<'_>, dss: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> { self.signature(message, cert, dss, false) }
    fn verify_tls13_signature(&self, message: &[u8], cert: &CertificateDer<'_>, dss: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> { self.signature(message, cert, dss, true) }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> { self.schemes() }
}

fn fingerprint_list(value: &str) -> HashSet<Fingerprint> {
    value.lines().filter_map(|line| hex::decode(line).ok()?.try_into().ok()).collect()
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct IdlePolicy { closed: u8, open: u8 }
impl IdlePolicy {
    fn new(closed: u8, open: u8) -> Self {
        let closed = closed.clamp(1, 30);
        Self { closed, open: open.clamp(closed, 30) }
    }
    fn negotiated(self, peer: Option<Self>) -> Self {
        peer.map(|remote| Self::new(self.closed.max(remote.closed), self.open.max(remote.open))).unwrap_or(self)
    }
}
struct IdleWindow { last_activity: Instant, both_closed_since: Option<Instant> }
impl IdleWindow {
    fn new(now: Instant) -> Self { Self { last_activity: now, both_closed_since: Some(now) } }
    fn activity(&mut self, now: Instant) { self.last_activity = now; }
    fn expired(&mut self, now: Instant, local_open: bool, remote_open: bool, policy: IdlePolicy, remote: Option<IdlePolicy>) -> bool {
        let policy = policy.negotiated(remote);
        if local_open || remote_open { self.both_closed_since = None; }
        else if self.both_closed_since.is_none() { self.both_closed_since = Some(now); }
        now.saturating_duration_since(self.last_activity) >= Duration::from_secs(u64::from(policy.open)*60) ||
            self.both_closed_since.is_some_and(|closed| now.saturating_duration_since(closed.max(self.last_activity)) >= Duration::from_secs(u64::from(policy.closed)*60))
    }
}
#[derive(Clone, Copy)]
struct Focus { peer: Option<Fingerprint>, policy: IdlePolicy }
impl Focus {
    fn initial() -> Self { Self { peer: None, policy: IdlePolicy::new(4, 15) } }
    fn open_for(self, peer: Fingerprint) -> bool { self.peer == Some(peer) }
}
struct CachedSocket {
    stream: TlsStream<TcpStream>,
    target: Fingerprint,
    idle: IdleWindow,
    remote_open: bool,
    remote_policy: Option<IdlePolicy>,
    shared_policy: bool,
    address_exchange: Option<bool>,
    sent_focus: u8,
    sent_policy: IdlePolicy,
    last_probe: Instant,
}

pub(crate) struct Transport {
    allowed: Arc<RwLock<HashSet<Fingerprint>>>,
    server: Arc<ServerConfig>,
    certificate: CertificateDer<'static>,
    signing_key: PrivatePkcs8KeyDer<'static>,
    provider: Arc<rustls::crypto::CryptoProvider>,
    proxy: u16,
    gate: [u8; 32],
    local_key: Fingerprint,
    callback: ReceiveCallback,
    pending: Mutex<HashMap<u64, oneshot::Sender<String>>>,
    inbound: Arc<Semaphore>,
    outbound: Arc<Semaphore>,
    focus: RwLock<Focus>,
    cached: Mutex<HashMap<Fingerprint, CachedSocket>>,
    verified: Mutex<HashMap<Fingerprint, Instant>>,
    quality: Mutex<HashMap<Fingerprint, (u64, Instant)>>,
    learned: Mutex<HashMap<Fingerprint, (Fingerprint, Instant)>>,
    operations: Mutex<HashMap<Fingerprint, Arc<Semaphore>>>,
    local_typing: Mutex<Option<(Fingerprint, Instant)>>,
    remote_typing: Mutex<HashMap<Fingerprint, Instant>>,
}

impl Transport {
    pub(crate) fn new(signing: Vec<u8>, contacts: &str, proxy: u16, gate: [u8; 32], local_key: Fingerprint, callback: ReceiveCallback) -> Option<Arc<Self>> {
        let signing_key = PrivatePkcs8KeyDer::from(signing);
        let pair = KeyPair::from_pkcs8_der_and_sign_algo(&signing_key, &PKCS_ECDSA_P256_SHA256).ok()?;
        let cert = CertificateParams::new(Vec::<String>::new()).ok()?.self_signed(&pair).ok()?;
        let certificate = cert.der().clone();
        let allowed = Arc::new(RwLock::new(fingerprint_list(contacts)));
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let verifier = Arc::new(PeerVerifier { allowed: allowed.clone(), provider: provider.clone() });
        let server = ServerConfig::builder_with_provider(provider.clone()).with_protocol_versions(&[&rustls::version::TLS13]).ok()?
            .with_client_cert_verifier(verifier).with_single_cert(vec![certificate.clone()], PrivateKeyDer::Pkcs8(signing_key.clone_key())).ok()?;
        Some(Arc::new(Self { allowed, server: Arc::new(server), certificate, signing_key, provider, proxy, gate, local_key,
            callback, pending: Mutex::new(HashMap::new()), inbound: Arc::new(Semaphore::new(8)), outbound: Arc::new(Semaphore::new(2)),
            focus: RwLock::new(Focus::initial()), cached: Mutex::new(HashMap::new()), verified: Mutex::new(HashMap::new()), quality: Mutex::new(HashMap::new()), learned: Mutex::new(HashMap::new()), operations: Mutex::new(HashMap::new()), local_typing: Mutex::new(None), remote_typing: Mutex::new(HashMap::new()) }))
    }

    pub(crate) fn update_contacts(&self, contacts: &str) {
        let next = fingerprint_list(contacts);
        if let Ok(mut allowed) = self.allowed.write() { *allowed = next.clone(); }
        if let Ok(mut cached) = self.cached.lock() { cached.retain(|peer, _| next.contains(peer)); }
        if let Ok(mut verified) = self.verified.lock() { verified.retain(|peer, _| next.contains(peer)); }
        if let Ok(mut learned) = self.learned.lock() { learned.retain(|peer, _| next.contains(peer)); }
        if let Ok(mut operations) = self.operations.lock() { operations.retain(|peer, _| next.contains(peer)); }
    }

    pub(crate) fn set_focus(&self, peer: &str, closed: u8, open: u8) {
        if let Ok(mut focus) = self.focus.write() {
            *focus = Focus { peer: hex::decode(peer).ok().and_then(|bytes| bytes.try_into().ok()), policy: IdlePolicy::new(closed, open) };
        }
    }

    fn focus(&self) -> Focus { self.focus.read().map(|value| *value).unwrap_or_else(|_| Focus::initial()) }
    fn allowed(&self, peer: Fingerprint) -> bool { self.allowed.read().map(|allowed| allowed.contains(&peer)).unwrap_or(false) }
    pub(crate) fn quality(&self, peer: Fingerprint) -> Option<(u64, u64)> {
        if !self.allowed(peer) { return None; }
        let values = self.quality.lock().ok()?;
        let (rtt, measured) = values.get(&peer)?;
        let age = measured.elapsed().as_millis() as u64;
        (age <= 60_000).then_some((*rtt, age))
    }

    fn verified(&self, peer: Fingerprint) { if let Ok(mut verified) = self.verified.lock() { verified.insert(peer, Instant::now()); } }
    pub(crate) fn is_active(&self, peer: Fingerprint) -> bool {
        self.verified.lock().ok().and_then(|values| values.get(&peer).copied()).is_some_and(|at| at.elapsed() < Duration::from_secs(75))
    }

    pub(crate) fn set_typing(&self, peer: Fingerprint, active: bool) {
        if let Ok(mut typing) = self.local_typing.lock() {
            if active && self.allowed(peer) { *typing = Some((peer, Instant::now())); }
            else if typing.is_some_and(|(id, _)| id == peer) { *typing = None; }
        }
    }

    fn focus_value(&self, peer: Fingerprint) -> u8 {
        if !self.focus().open_for(peer) { return 0; }
        if self.local_typing.lock().ok().and_then(|value| *value).is_some_and(|(id, at)| id == peer && at.elapsed() < Duration::from_secs(5)) { 2 } else { 1 }
    }

    fn observe_focus(&self, peer: Fingerprint, value: u8) {
        if let Ok(mut typing) = self.remote_typing.lock() {
            if value == 2 { typing.insert(peer, Instant::now()); } else { typing.remove(&peer); }
        }
    }

    pub(crate) fn peer_typing(&self, peer: Fingerprint) -> bool {
        self.allowed(peer) && self.remote_typing.lock().ok().and_then(|values| values.get(&peer).copied()).is_some_and(|at| at.elapsed() < Duration::from_secs(6))
    }

    pub(crate) fn learned_target(&self, peer: Fingerprint) -> Option<Fingerprint> {
        if !self.allowed(peer) { return None; }
        self.learned.lock().ok()?.get(&peer).filter(|(_, when)| when.elapsed() < Duration::from_secs(900)).map(|(key, _)| *key)
    }

    pub(crate) fn outbound_ready(&self, peer: Fingerprint) -> bool {
        self.allowed(peer) && self.cached.lock().map(|sockets| sockets.contains_key(&peer)).unwrap_or(false)
    }

    fn operation(&self, peer: Fingerprint) -> Option<tokio::sync::OwnedSemaphorePermit> {
        let semaphore = self.operations.lock().ok()?.entry(peer).or_insert_with(|| Arc::new(Semaphore::new(1))).clone();
        semaphore.try_acquire_owned().ok()
    }

    pub(crate) fn acknowledge(&self, request: u64, ack: String) {
        if let Ok(mut pending) = self.pending.lock() {
            if let Some(response) = pending.remove(&request) { let _ = response.send(ack); }
        }
    }

    pub(crate) async fn listen(self: Arc<Self>, listener: TcpListener) {
        while let Ok((socket, _)) = listener.accept().await {
            let Ok(slot) = self.inbound.clone().try_acquire_owned() else { continue };
            let owner = self.clone();
            tokio::spawn(async move { let _slot = slot; let _ = owner.receive(socket).await; });
        }
    }

    async fn write_endpoint(&self, stream: &mut (impl AsyncWriteExt + Unpin)) -> Option<()> {
        let address = format!("key:{}", hex::encode(self.local_key));
        stream.write_u16(address.len() as u16).await.ok()?;
        stream.write_all(address.as_bytes()).await.ok()?;
        stream.flush().await.ok()?;
        Some(())
    }

    async fn read_endpoint(&self, peer: Fingerprint, stream: &mut (impl AsyncReadExt + Unpin)) -> Option<()> {
        let length = timeout(Duration::from_secs(3), stream.read_u16()).await.ok()?.ok()? as usize;
        if !(2..=68).contains(&length) { return None; }
        let mut bytes = vec![0; length];
        timeout(Duration::from_secs(3), stream.read_exact(&mut bytes)).await.ok()?.ok()?;
        let address = std::str::from_utf8(&bytes).ok()?;
        // Embedded iOS routes are public keys; an external IPv6 address cannot be dialed by our overlay proxy.
        if let Some(key) = address.strip_prefix("key:").and_then(|value| hex::decode(value).ok()).and_then(|value| value.try_into().ok()) {
            if self.allowed(peer) { self.learned.lock().ok()?.insert(peer, (key, Instant::now())); }
        }
        Some(())
    }

    async fn receive(&self, mut socket: TcpStream) -> Option<()> {
        // Private local bridge preface, never sent on the Android wire. Bind the overlay source to TLS identity.
        let mut preface = [0; 64];
        timeout(Duration::from_secs(3), socket.read_exact(&mut preface)).await.ok()?.ok()?;
        if preface[..32] != self.gate { return None; }
        let target: Fingerprint = preface[32..].try_into().ok()?;
        let mut tls = timeout(Duration::from_secs(5), TlsAcceptor::from(self.server.clone()).accept(socket)).await.ok()?.ok()?;
        let peer = identity(tls.get_ref().1.peer_certificates()?).ok()?;
        if !self.allowed(peer) { return None; }
        self.learned.lock().ok()?.insert(peer, (target, Instant::now()));
        let mut idle = IdleWindow::new(Instant::now());
        let mut remote_open = false;
        let mut remote_policy = None;
        while self.allowed(peer) {
            let count = timeout(Duration::from_secs(75), tls.read_i32()).await.ok()?.ok()?;
            if !self.allowed(peer) { return None; }
            let focus = self.focus();
            if count == 0 || count == -1 {
                let value = timeout(Duration::from_secs(3), tls.read_u8()).await.ok()?.ok()?;
                let wants_address = count == -1 && value & 0x80 != 0;
                remote_open = value & 0x7f != 0;
                self.observe_focus(peer, value & 0x7f);
                if count == -1 {
                    let closed = timeout(Duration::from_secs(3), tls.read_u8()).await.ok()?.ok()?;
                    let open = timeout(Duration::from_secs(3), tls.read_u8()).await.ok()?.ok()?;
                    remote_policy = Some(IdlePolicy::new(closed, open));
                }
                if idle.expired(Instant::now(), focus.open_for(peer), remote_open, focus.policy, remote_policy) { return None; }
                tls.write_u8(self.focus_value(peer) | if wants_address { 0x80 } else { 0 }).await.ok()?;
                if count == -1 { tls.write_u8(focus.policy.closed).await.ok()?; tls.write_u8(focus.policy.open).await.ok()?; }
                tls.flush().await.ok()?;
                if wants_address {
                    self.write_endpoint(&mut tls).await?;
                    self.read_endpoint(peer, &mut tls).await?;
                }
                self.verified(peer);
                continue;
            }
            if count <= 0 || count as usize > MAX_ENVELOPE || idle.expired(Instant::now(), focus.open_for(peer), remote_open, focus.policy, remote_policy) { return None; }
            let request = REQUESTS.fetch_add(1, Ordering::Relaxed);
            let attachment = count as usize > 16 * 1024;
            if attachment { (self.callback)(request, peer.as_ptr(), std::ptr::null(), count as usize); }
            let mut sealed = vec![0; count as usize];
            let received = matches!(timeout(Duration::from_secs(25), tls.read_exact(&mut sealed)).await, Ok(Ok(_)));
            if !received || !self.allowed(peer) {
                if attachment { (self.callback)(request, peer.as_ptr(), std::ptr::null(), 0); }
                return None;
            }
            let (sender, receiver) = oneshot::channel();
            self.pending.lock().ok()?.insert(request, sender);
            (self.callback)(request, peer.as_ptr(), sealed.as_ptr(), sealed.len());
            let ack = timeout(Duration::from_secs(if attachment { 10 } else { 2 }), receiver).await;
            self.pending.lock().ok()?.remove(&request);
            let ack = ack.ok()?.ok()?;
            if !valid_ack(&ack) { return None; }
            idle.activity(Instant::now());
            let focus = self.focus();
            tls.write_u16(ack.len() as u16).await.ok()?;
            tls.write_all(ack.as_bytes()).await.ok()?;
            // Android's optional marker 3 announces reusable TLS and negotiated idle settings.
            tls.write_all(&[3, self.focus_value(peer), focus.policy.closed, focus.policy.open]).await.ok()?;
            tls.flush().await.ok()?;
            self.verified(peer);
        }
        Some(())
    }

    fn retain(&self, peer: Fingerprint, socket: CachedSocket) {
        if !self.allowed(peer) { return; }
        if let Ok(mut cached) = self.cached.lock() {
            cached.insert(peer, socket);
            if cached.len() > 4 {
                if let Some(oldest) = cached.iter().filter(|(id, _)| **id != peer).min_by_key(|(_, entry)| entry.idle.last_activity).map(|(id, _)| *id) { cached.remove(&oldest); }
            }
        }
    }

    pub(crate) async fn maintain(self: Arc<Self>) {
        loop {
            tokio::time::sleep(Duration::from_secs(2)).await;
            let now = Instant::now();
            let focus = self.focus();
            let due = if let Ok(mut cached) = self.cached.lock() {
                cached.retain(|peer, conn| !conn.idle.expired(now, focus.open_for(*peer), conn.remote_open, focus.policy, conn.remote_policy));
                let due: Vec<_> = cached.iter().filter(|(peer, socket)| {
                    let local = focus.open_for(**peer);
                    socket.sent_focus != self.focus_value(**peer) || socket.sent_policy != focus.policy ||
                        now.duration_since(socket.last_probe) >= Duration::from_secs(if self.focus_value(**peer) == 2 || self.peer_typing(**peer) { 2 } else if local || socket.remote_open { 10 } else { 45 })
                }).map(|(peer, _)| *peer).collect();
                due.into_iter().filter_map(|peer| { let permit = self.operation(peer)?; cached.remove(&peer).map(|socket| (peer, socket, permit)) }).collect::<Vec<_>>()
            } else { Vec::new() };
            for (peer, mut socket, permit) in due {
                let owner = self.clone();
                tokio::spawn(async move {
                    let _permit = permit;
                    if timeout(Duration::from_secs(3), owner.refresh(peer, &mut socket)).await.ok().flatten().is_some() {
                        owner.retain(peer, socket);
                    }
                });
            }
            if let Ok(mut verified) = self.verified.lock() { verified.retain(|_, at| at.elapsed() < Duration::from_secs(75)); }
        }
    }

    async fn refresh(&self, peer: Fingerprint, socket: &mut CachedSocket) -> Option<()> {
        if !self.allowed(peer) { return None; }
        let focus = self.focus();
        let started = Instant::now();
        socket.stream.write_i32(if socket.shared_policy { -1 } else { 0 }).await.ok()?;
        let request_address = socket.shared_policy && socket.address_exchange != Some(false) && focus.open_for(peer);
        socket.stream.write_u8(self.focus_value(peer) | if request_address { 0x80 } else { 0 }).await.ok()?;
        if socket.shared_policy { socket.stream.write_all(&[focus.policy.closed, focus.policy.open]).await.ok()?; }
        socket.stream.flush().await.ok()?;
        let value = socket.stream.read_u8().await.ok()?;
        let measured = Instant::now();
        if let Ok(mut quality) = self.quality.lock() { quality.insert(peer, (measured.duration_since(started).as_millis() as u64, measured)); }
        socket.remote_open = value & 0x7f != 0;
        self.observe_focus(peer, value & 0x7f);
        if socket.shared_policy { socket.remote_policy = Some(IdlePolicy::new(socket.stream.read_u8().await.ok()?, socket.stream.read_u8().await.ok()?)); }
        if request_address {
            let supported = value & 0x80 != 0;
            socket.address_exchange = Some(supported);
            if supported {
                self.read_endpoint(peer, &mut socket.stream).await?;
                self.write_endpoint(&mut socket.stream).await?;
            }
        }
        socket.sent_focus = self.focus_value(peer);
        socket.sent_policy = focus.policy;
        socket.last_probe = Instant::now();
        self.verified(peer);
        Some(())
    }

    pub(crate) async fn send(&self, target: Fingerprint, peer: Fingerprint, envelope: Vec<u8>, event: String) -> bool {
        if envelope.is_empty() || envelope.len() > MAX_ENVELOPE || !valid_ack(&event) || !self.allowed(peer) { return false; }
        let Some(_peer_slot) = self.operation(peer) else { return false; };
        let Ok(_slot) = self.outbound.clone().try_acquire_owned() else { return false; };
        timeout(Duration::from_secs(25), self.exchange(target, peer, &envelope, &event)).await.ok().flatten().is_some()
    }

    pub(crate) async fn connect(&self, target: Fingerprint, peer: Fingerprint) -> bool {
        if !self.allowed(peer) { return false; }
        let Some(_peer_slot) = self.operation(peer) else { return false; };
        if self.cached.lock().ok().is_some_and(|sockets| sockets.get(&peer).is_some_and(|socket| socket.target == target)) { return true; }
        timeout(Duration::from_secs(20), async {
            let mut socket = self.open(target, peer).await?;
            socket.shared_policy = true;
            self.refresh(peer, &mut socket).await?;
            self.retain(peer, socket);
            Some(())
        }).await.ok().flatten().is_some()
    }

    async fn open(&self, target: Fingerprint, peer: Fingerprint) -> Option<CachedSocket> {
        let mut raw = TcpStream::connect((std::net::Ipv4Addr::LOCALHOST, self.proxy)).await.ok()?;
        raw.write_all(&self.gate).await.ok()?;
        raw.write_all(&target).await.ok()?;
        if timeout(Duration::from_secs(12), raw.read_u8()).await.ok()?.ok()? != 1 { return None; }
        let verifier = Arc::new(PeerVerifier { allowed: Arc::new(RwLock::new(HashSet::from([peer]))), provider: self.provider.clone() });
        let config = ClientConfig::builder_with_provider(self.provider.clone()).with_protocol_versions(&[&rustls::version::TLS13]).ok()?
            .dangerous().with_custom_certificate_verifier(verifier)
            .with_client_auth_cert(vec![self.certificate.clone()], PrivateKeyDer::Pkcs8(self.signing_key.clone_key())).ok()?;
        let name = ServerName::try_from("localhost").ok()?;
        let stream = timeout(Duration::from_secs(5), TlsConnector::from(Arc::new(config)).connect(name, raw)).await.ok()?.ok()?;
        let now = Instant::now();
        let focus = self.focus();
        Some(CachedSocket { stream, target, idle: IdleWindow::new(now), remote_open: false, remote_policy: None,
            shared_policy: false, address_exchange: None, sent_focus: self.focus_value(peer), sent_policy: focus.policy, last_probe: now })
    }

    async fn exchange(&self, target: Fingerprint, peer: Fingerprint, envelope: &[u8], event: &str) -> Option<()> {
        let cached = self.cached.lock().ok()?.remove(&peer);
        if let Some(mut socket) = cached {
            let focus = self.focus();
            if socket.target == target && !socket.idle.expired(Instant::now(), focus.open_for(peer), socket.remote_open, focus.policy, socket.remote_policy) {
                if let Some(reusable) = self.send_frame(peer, &mut socket, envelope, event).await {
                    if reusable { self.retain(peer, socket); }
                    return Some(());
                }
            }
        }
        if !self.allowed(peer) { return None; }
        let mut socket = self.open(target, peer).await?;
        if self.send_frame(peer, &mut socket, envelope, event).await? { self.retain(peer, socket); }
        Some(())
    }

    async fn send_frame(&self, peer: Fingerprint, socket: &mut CachedSocket, envelope: &[u8], event: &str) -> Option<bool> {
        socket.stream.write_u32(envelope.len() as u32).await.ok()?;
        socket.stream.write_all(envelope).await.ok()?;
        socket.stream.flush().await.ok()?;
        let count = timeout(Duration::from_secs(12), socket.stream.read_u16()).await.ok()?.ok()? as usize;
        if count != event.len() { return None; }
        let mut ack = vec![0; count];
        socket.stream.read_exact(&mut ack).await.ok()?;
        if ack != event.as_bytes() { return None; }
        socket.idle.activity(Instant::now());
        self.verified(peer);
        let marker = timeout(Duration::from_millis(350), socket.stream.read_u8()).await.ok().and_then(Result::ok);
        if marker != Some(2) && marker != Some(3) { return Some(false); }
        let reusable = timeout(Duration::from_secs(3), async {
            let value = socket.stream.read_u8().await.ok()?;
        socket.remote_open = value != 0;
        self.observe_focus(peer, value);
            socket.shared_policy = marker == Some(3);
            socket.remote_policy = if socket.shared_policy {
                Some(IdlePolicy::new(socket.stream.read_u8().await.ok()?, socket.stream.read_u8().await.ok()?))
            } else { None };
            socket.last_probe = Instant::now();
            // A focus frame follows promptly, so both clients learn the selected timeout.
            self.refresh(peer, socket).await
        }).await.ok().flatten().is_some();
        Some(reusable)
    }
}

fn valid_ack(ack: &str) -> bool {
    ack.len() == 36 && ack.bytes().enumerate().all(|(index, ch)| {
        if [8, 13, 18, 23].contains(&index) { ch == b'-' } else { ch.is_ascii_hexdigit() && !ch.is_ascii_uppercase() }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use rcgen::PublicKeyData;
    const EVENT: &str = "00000000-0000-0000-0000-000000000001";
    static RECEIVER: Mutex<Option<Arc<Transport>>> = Mutex::new(None);
    static PACKETS: AtomicU64 = AtomicU64::new(0);
    static TRANSFERS: AtomicU64 = AtomicU64::new(0);
    extern "C" fn receive(request: u64, _peer: *const u8, envelope: *const u8, length: usize) {
        if envelope.is_null() {
            if length > 16 * 1024 { TRANSFERS.fetch_add(1, Ordering::Relaxed); }
            return;
        }
        let envelope = unsafe { std::slice::from_raw_parts(envelope, length) };
        if envelope == b"authenticated-packet" || (envelope.len() == 32_768 && envelope.iter().all(|byte| *byte == 7)) {
            PACKETS.fetch_add(1, Ordering::Relaxed);
            if let Some(receiver) = RECEIVER.lock().unwrap().as_ref() {
                receiver.acknowledge(request, EVENT.to_owned());
            }
        }
    }

    #[test]
    fn idle_policy_uses_longer_peer_window_and_keepalive_does_not_reset_it() {
        let start = Instant::now();
        let mut idle = IdleWindow::new(start);
        let local = IdlePolicy::new(4, 15);
        let peer = IdlePolicy::new(10, 20);
        assert!(!idle.expired(start + Duration::from_secs(4*60), false, false, local, Some(peer)));
        assert!(idle.expired(start + Duration::from_secs(10*60), false, false, local, Some(peer)));
        let mut idle = IdleWindow::new(start);
        assert!(!idle.expired(start + Duration::from_secs(15*60), true, false, local, Some(peer)));
        assert!(idle.expired(start + Duration::from_secs(20*60), true, false, local, Some(peer)));
    }

    #[tokio::test]
    async fn tls_pins_peer_identity_and_acknowledges_packet() {
        let first = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256).unwrap();
        let second = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256).unwrap();
        let first_id: Fingerprint = Sha256::digest(first.subject_public_key_info()).into();
        let second_id: Fingerprint = Sha256::digest(second.subject_public_key_info()).into();
        let receiver_socket = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let receiver_addr = receiver_socket.local_addr().unwrap();
        let sender_socket = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let sender_addr = sender_socket.local_addr().unwrap();
        let proxy = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let proxy_port = proxy.local_addr().unwrap().port();
        let gate = [11; 32];
        let sender = Transport::new(first.serialize_der(), &hex::encode(second_id), proxy_port, gate, [42; 32], receive).unwrap();
        let receiver = Transport::new(second.serialize_der(), &hex::encode(first_id), proxy_port, gate, [24; 32], receive).unwrap();
        *RECEIVER.lock().unwrap() = Some(receiver.clone());
        PACKETS.store(0, Ordering::Relaxed);
        TRANSFERS.store(0, Ordering::Relaxed);
        let receive_task = tokio::spawn(receiver.clone().listen(receiver_socket));
        let sender_task = tokio::spawn(sender.clone().listen(sender_socket));
        let proxy_task = tokio::spawn(async move {
            while let Ok((mut socket, _)) = proxy.accept().await {
                tokio::spawn(async move {
                    let mut preface = [0; 64];
                    if socket.read_exact(&mut preface).await.is_err() || preface[..32] != gate { return; }
                    let reverse = preface[32..] == [42; 32];
                    let Ok(mut upstream) = TcpStream::connect(if reverse { sender_addr } else { receiver_addr }).await else { return; };
                    if upstream.write_all(&[gate, if reverse { [24; 32] } else { [42; 32] }].concat()).await.is_err() { return; }
                    if socket.write_u8(1).await.is_ok() { super::super::bridge(socket, upstream).await; }
                });
            }
        });
        assert!(sender.send([0; 32], second_id, b"authenticated-packet".to_vec(), EVENT.to_owned()).await);
        assert_eq!(PACKETS.load(Ordering::Relaxed), 1);
        let receiving = RECEIVER.lock().unwrap().as_ref().unwrap().clone();
        assert!(receiving.is_active(first_id));
        assert!(!receiving.outbound_ready(first_id));
        assert_eq!(receiving.learned_target(first_id), Some([42; 32]));
        sender.set_focus(&hex::encode(second_id), 4, 15);
        receiving.set_focus(&hex::encode(first_id), 4, 15);
        assert!(receiving.connect([42; 32], first_id).await, "receiver prepares reverse TLS using learned address");
        assert!(receiving.outbound_ready(first_id));
        assert_eq!(sender.learned_target(second_id), Some([24; 32]));
        assert_eq!(receiving.cached.lock().unwrap().get(&first_id).unwrap().address_exchange, Some(true));
        *RECEIVER.lock().unwrap() = Some(sender.clone());
        receiving.set_focus(&hex::encode(first_id), 4, 15);
        receiving.set_typing(first_id, true);
        for _ in 0..25 {
            assert!(receiving.send([42; 32], first_id, b"authenticated-packet".to_vec(), EVENT.to_owned()).await);
        }
        assert!(sender.peer_typing(second_id));
        receiving.cached.lock().unwrap().remove(&first_id);
        assert!(!receiving.outbound_ready(first_id));
        assert!(receiving.connect([42; 32], first_id).await);
        *RECEIVER.lock().unwrap() = Some(receiver.clone());
        PACKETS.store(1, Ordering::Relaxed);
        assert!(sender.cached.lock().unwrap().contains_key(&second_id));
        sender.set_focus(&hex::encode(second_id), 10, 20);
        assert!(sender.send([0; 32], second_id, b"authenticated-packet".to_vec(), EVENT.to_owned()).await);
        assert_eq!(PACKETS.load(Ordering::Relaxed), 2);
        assert!(sender.cached.lock().unwrap().contains_key(&second_id));
        assert!(sender.send([0; 32], second_id, vec![7; 32_768], EVENT.to_owned()).await);
        assert_eq!(TRANSFERS.load(Ordering::Relaxed), 1);
        assert_eq!(PACKETS.load(Ordering::Relaxed), 3);
        let wrong_id = [9; 32];
        sender.update_contacts(&hex::encode(wrong_id));
        assert!(!sender.send([0; 32], wrong_id, b"authenticated-packet".to_vec(), EVENT.to_owned()).await);
        assert_eq!(PACKETS.load(Ordering::Relaxed), 3);
        sender.update_contacts(&hex::encode(second_id));
        RECEIVER.lock().unwrap().as_ref().unwrap().update_contacts("");
        assert!(!sender.send([0; 32], second_id, b"authenticated-packet".to_vec(), EVENT.to_owned()).await);
        assert_eq!(PACKETS.load(Ordering::Relaxed), 3);
        proxy_task.abort(); receive_task.abort(); sender_task.abort();
        RECEIVER.lock().unwrap().take();
    }
}

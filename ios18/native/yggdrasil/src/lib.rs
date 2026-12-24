mod transport;

use ed25519_dalek::SigningKey;
use std::ffi::{CStr, c_char};
use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddrV4};
use std::sync::{Arc, Mutex};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::runtime::{Builder, Runtime};
use tokio::sync::Semaphore;
use tokio::time::timeout;
use ygg_stream::{Addr, TcpStack};
use yggdrasil::config::Config;
use yggdrasil::core::Core;

const SERVICE: u16 = 47474;
const MEDIA_SERVICE: u16 = 47475;
const MEDIA_TAG: usize = 16;
const MAX_MEDIA_PACKET: usize = 1500;
const BRIDGE_IDLE: Duration = Duration::from_secs(100);

async fn forward_until_idle(
    mut reader: impl AsyncRead + Unpin,
    mut writer: impl AsyncWrite + Unpin,
) -> std::io::Result<()> {
    let mut buffer = [0; 8192];
    loop {
        let count = timeout(BRIDGE_IDLE, reader.read(&mut buffer)).await??;
        if count == 0 {
            return timeout(BRIDGE_IDLE, writer.shutdown()).await?;
        }
        timeout(BRIDGE_IDLE, writer.write_all(&buffer[..count])).await??;
    }
}

async fn bridge(first: impl AsyncRead + AsyncWrite, second: impl AsyncRead + AsyncWrite) {
    let (first_in, first_out) = tokio::io::split(first);
    let (second_in, second_out) = tokio::io::split(second);
    let _ = tokio::try_join!(
        forward_until_idle(first_in, second_out),
        forward_until_idle(second_in, first_out),
    );
}
struct BridgeRuntime {
    runtime: Runtime,
    media: tokio::sync::mpsc::Sender<MediaCommand>,
    media_activity: HashMap<[u8; MEDIA_TAG], Arc<MediaActivity>>,
    transport: Option<Arc<transport::Transport>>,
}

enum MediaCommand {
    Open {
        call: [u8; MEDIA_TAG],
        peer: [u8; 32],
        target: SocketAddrV4,
        activity: Arc<MediaActivity>,
        reply: std::sync::mpsc::SyncSender<u16>,
    },
    Close([u8; MEDIA_TAG]),
}

struct MediaActivity {
    started: Instant,
    sent: AtomicU32,
    received: AtomicU32,
}

impl MediaActivity {
    fn new() -> Self {
        Self { started: Instant::now(), sent: AtomicU32::new(0), received: AtomicU32::new(0) }
    }

    fn now(&self) -> u32 { self.started.elapsed().as_millis() as u32 }

    fn record(&self, packet: &[u8], outgoing: bool) {
        // RFC 5761 demultiplexing: checks, DTLS and RTCP are not media payload.
        if packet.len() >= 12 && packet[0] >> 6 == 2 && !(192..=223).contains(&packet[1]) {
            let last = if outgoing { &self.sent } else { &self.received };
            last.store(self.now().saturating_add(1), Ordering::Relaxed);
        }
    }

    fn recent(&self) -> bool {
        let now = self.now();
        [&self.sent, &self.received].iter().any(|last| {
            let at = last.load(Ordering::Relaxed);
            at > 0 && now.saturating_sub(at - 1) <= 4000
        })
    }
}

struct MediaSession {
    peer: Addr,
    socket: Arc<UdpSocket>,
    activity: Arc<MediaActivity>,
    outbound: tokio::task::JoinHandle<()>,
}

impl Drop for MediaSession {
    fn drop(&mut self) { self.outbound.abort(); }
}

static BRIDGE: Mutex<Option<BridgeRuntime>> = Mutex::new(None);
static ONLINE: AtomicBool = AtomicBool::new(false);

// The caller passes fixed-length byte buffers and NUL-terminated UTF-8 strings.
unsafe fn bytes<const N: usize>(value: *const u8) -> Option<[u8; N]> {
    if value.is_null() { return None; }
    let mut result = [0; N];
    unsafe { std::ptr::copy_nonoverlapping(value, result.as_mut_ptr(), N) };
    Some(result)
}

unsafe fn string(value: *const c_char) -> Option<String> {
    if value.is_null() { return None; }
    unsafe { CStr::from_ptr(value) }.to_str().ok().map(str::to_owned)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_start(
    seed: *const u8, incoming: u16, bootstrap: *const c_char, gate: *const u8,
    warm_routes: *const c_char, public_key_out: *mut u8,
) -> u16 {
    std::panic::catch_unwind(|| {
        let seed = unsafe { bytes::<32>(seed) }?;
        let key = SigningKey::from_bytes(&seed);
        if incoming == 0 || public_key_out.is_null() { return None; }
        let peers = unsafe { string(bootstrap) }?;
        let warm_routes = unsafe { string(warm_routes) }?;
        let warm_targets: Vec<[u8; 32]> = warm_routes.lines().take(6)
            .filter_map(|line| hex::decode(line).ok()?.try_into().ok()).collect();
        let gate = unsafe { bytes::<32>(gate) }?;
        let mut bridge = BRIDGE.lock().ok()?;
        if bridge.is_some() { return None; }
        let runtime = Builder::new_multi_thread().worker_threads(2).enable_all().build().ok()?;
        let proxy = runtime.block_on(TcpListener::bind((Ipv4Addr::LOCALHOST, 0))).ok()?;
        let port = proxy.local_addr().ok()?.port();
        let config = Config {
            peers: peers.lines().take(4).map(str::to_owned).collect(),
            listen: Vec::new(), node_info_privacy: true, ..Config::default()
        };
        let public_key = key.verifying_key().to_bytes();
        let (media, media_requests) = tokio::sync::mpsc::channel(8);
        runtime.spawn(run(key, config, proxy, incoming, gate, warm_targets, Some(media_requests), false));
        *bridge = Some(BridgeRuntime { runtime, media, media_activity: HashMap::new(), transport: None });
        unsafe { std::ptr::copy_nonoverlapping(public_key.as_ptr(), public_key_out, 32) };
        Some(port)
    }).ok().flatten().unwrap_or(0)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_start_transport(
    seed: *const u8, signing: *const u8, signing_length: usize, bootstrap: *const c_char,
    gate: *const u8, warm_routes: *const c_char, contacts: *const c_char,
    callback: Option<transport::ReceiveCallback>, public_key_out: *mut u8,
) -> bool {
    std::panic::catch_unwind(|| {
        let seed = unsafe { bytes::<32>(seed) }?;
        let key = SigningKey::from_bytes(&seed);
        if signing.is_null() || !(32..=512).contains(&signing_length) || public_key_out.is_null() { return None; }
        let signing = unsafe { std::slice::from_raw_parts(signing, signing_length) }.to_vec();
        let peers = unsafe { string(bootstrap) }?;
        let warm_routes = unsafe { string(warm_routes) }?;
        let warm_targets: Vec<[u8; 32]> = warm_routes.lines().take(6)
            .filter_map(|line| hex::decode(line).ok()?.try_into().ok()).collect();
        let contacts = unsafe { string(contacts) }?;
        let gate = unsafe { bytes::<32>(gate) }?;
        let mut bridge = BRIDGE.lock().ok()?;
        if bridge.is_some() { return None; }
        let runtime = Builder::new_multi_thread().worker_threads(2).enable_all().build().ok()?;
        let proxy = runtime.block_on(TcpListener::bind((Ipv4Addr::LOCALHOST, 0))).ok()?;
        let port = proxy.local_addr().ok()?.port();
        let listener = runtime.block_on(TcpListener::bind((Ipv4Addr::LOCALHOST, 0))).ok()?;
        let incoming = listener.local_addr().ok()?.port();
        let transport = transport::Transport::new(signing, &contacts, port, gate, key.verifying_key().to_bytes(), callback?)?;
        let config = Config {
            peers: peers.lines().take(4).map(str::to_owned).collect(), listen: Vec::new(),
            node_info_privacy: true, ..Config::default()
        };
        let public_key = key.verifying_key().to_bytes();
        let (media, media_requests) = tokio::sync::mpsc::channel(8);
        runtime.spawn(run(key, config, proxy, incoming, gate, warm_targets, Some(media_requests), true));
        runtime.spawn(transport.clone().listen(listener));
        runtime.spawn(transport.clone().maintain());
        *bridge = Some(BridgeRuntime { runtime, media, media_activity: HashMap::new(), transport: Some(transport) });
        unsafe { std::ptr::copy_nonoverlapping(public_key.as_ptr(), public_key_out, 32) };
        Some(true)
    }).ok().flatten().unwrap_or(false)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_set_idle(peer: *const c_char, closed: u8, open: u8) {
    let Some(peer) = (unsafe { string(peer) }) else { return; };
    if let Ok(bridge) = BRIDGE.lock() {
        if let Some(transport) = bridge.as_ref().and_then(|bridge| bridge.transport.as_ref()) { transport.set_focus(&peer, closed, open); }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_peer_active(peer: *const u8) -> bool {
    let Some(peer) = (unsafe { bytes::<32>(peer) }) else { return false; };
    BRIDGE.lock().ok().and_then(|bridge| bridge.as_ref().and_then(|value| value.transport.as_ref()).map(|transport| transport.is_active(peer))).unwrap_or(false)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_peer_outbound_ready(peer: *const u8) -> bool {
    let Some(peer) = (unsafe { bytes::<32>(peer) }) else { return false; };
    BRIDGE.lock().ok().and_then(|bridge| bridge.as_ref().and_then(|value| value.transport.as_ref()).map(|transport| transport.outbound_ready(peer))).unwrap_or(false)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_set_typing(peer: *const u8, active: bool) {
    let Some(peer) = (unsafe { bytes::<32>(peer) }) else { return; };
    if let Ok(bridge) = BRIDGE.lock() {
        if let Some(transport) = bridge.as_ref().and_then(|value| value.transport.as_ref()) { transport.set_typing(peer, active); }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_peer_typing(peer: *const u8) -> bool {
    let Some(peer) = (unsafe { bytes::<32>(peer) }) else { return false; };
    BRIDGE.lock().ok().and_then(|bridge| bridge.as_ref().and_then(|value| value.transport.as_ref()).map(|transport| transport.peer_typing(peer))).unwrap_or(false)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_peer_quality(peer: *const u8, rtt: *mut u64, age: *mut u64) -> bool {
    let Some(peer) = (unsafe { bytes::<32>(peer) }) else { return false; };
    if rtt.is_null() || age.is_null() { return false; }
    let sample = BRIDGE.lock().ok().and_then(|bridge| bridge.as_ref().and_then(|value| value.transport.as_ref()).and_then(|transport| transport.quality(peer)));
    if let Some((milliseconds, elapsed)) = sample {
        unsafe { *rtt = milliseconds; *age = elapsed; }
        true
    } else { false }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_peer_target(peer: *const u8, target: *mut u8) -> bool {
    let Some(peer) = (unsafe { bytes::<32>(peer) }) else { return false; };
    if target.is_null() { return false; }
    let learned = BRIDGE.lock().ok().and_then(|bridge| bridge.as_ref().and_then(|value| value.transport.as_ref()).and_then(|transport| transport.learned_target(peer)));
    if let Some(key) = learned {
        unsafe { std::ptr::copy_nonoverlapping(key.as_ptr(), target, 32) };
        true
    } else { false }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_connect_peer(target: *const u8, peer: *const u8) -> bool {
    std::panic::catch_unwind(|| {
        let target = unsafe { bytes::<32>(target) }?;
        let peer = unsafe { bytes::<32>(peer) }?;
        let (handle, transport) = {
            let bridge = BRIDGE.lock().ok()?;
            let bridge = bridge.as_ref()?;
            (bridge.runtime.handle().clone(), bridge.transport.clone()?)
        };
        Some(handle.block_on(transport.connect(target, peer)))
    }).ok().flatten().unwrap_or(false)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_set_contacts(contacts: *const c_char) {
    let Some(contacts) = (unsafe { string(contacts) }) else { return; };
    if let Ok(bridge) = BRIDGE.lock() {
        if let Some(transport) = bridge.as_ref().and_then(|bridge| bridge.transport.as_ref()) {
            transport.update_contacts(&contacts);
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_ack(request: u64, ack: *const c_char) {
    let Some(ack) = (unsafe { string(ack) }) else { return; };
    if let Ok(bridge) = BRIDGE.lock() {
        if let Some(transport) = bridge.as_ref().and_then(|bridge| bridge.transport.as_ref()) {
            transport.acknowledge(request, ack);
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_send_message(
    target: *const u8, peer: *const u8, envelope: *const u8, length: usize, event: *const c_char,
) -> bool {
    std::panic::catch_unwind(|| {
        let target = unsafe { bytes::<32>(target) }?;
        let peer = unsafe { bytes::<32>(peer) }?;
        let event = unsafe { string(event) }?;
        if envelope.is_null() || !(1..=transport::MAX_ENVELOPE).contains(&length) { return None; }
        let envelope = unsafe { std::slice::from_raw_parts(envelope, length) }.to_vec();
        let (handle, transport) = {
            let bridge = BRIDGE.lock().ok()?;
            let bridge = bridge.as_ref()?;
            (bridge.runtime.handle().clone(), bridge.transport.clone()?)
        };
        Some(handle.block_on(transport.send(target, peer, envelope, event)))
    }).ok().flatten().unwrap_or(false)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_probe_peer(seed: *const u8, peer: *const c_char) -> i64 {
    std::panic::catch_unwind(|| {
        let seed = unsafe { bytes::<32>(seed) }?;
        let peer = unsafe { string(peer) }?;
        let runtime = Builder::new_current_thread().enable_all().build().ok()?;
        runtime.block_on(probe_peer(SigningKey::from_bytes(&seed), peer))
    }).ok().flatten().unwrap_or(-1)
}

async fn probe_peer(key: SigningKey, peer: String) -> Option<i64> {
    let core = Core::new(key, Config {
        peers: vec![peer], listen: Vec::new(), node_info_privacy: true, ..Config::default()
    });
    core.init_links().await;
    let started = tokio::time::Instant::now();
    core.start().await;
    let result = timeout(Duration::from_secs(8), async {
        loop {
            if core.get_peers().await.iter().any(|peer| peer.up) {
                return started.elapsed().as_millis() as i64;
            }
            tokio::time::sleep(Duration::from_millis(40)).await;
        }
    }).await.ok();
    let _ = timeout(Duration::from_millis(200), core.close()).await;
    result
}

#[unsafe(no_mangle)]
pub extern "C" fn submarine_ygg_connected() -> bool {
    ONLINE.load(Ordering::Relaxed)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_open_media(
    call: *const u8, peer: *const u8, host: *const c_char, port: u16,
) -> u16 {
    std::panic::catch_unwind(|| {
        let call = unsafe { bytes::<MEDIA_TAG>(call) }?;
        let peer = unsafe { bytes::<32>(peer) }?;
        let host = unsafe { string(host) }?;
        let ip: Ipv4Addr = host.parse().ok()?;
        if port == 0 { return None; }
        let (reply, result) = std::sync::mpsc::sync_channel(1);
        let media = BRIDGE.lock().ok()?.as_ref()?.media.clone();
        let activity = Arc::new(MediaActivity::new());
        media.try_send(MediaCommand::Open {
            call, peer, target: SocketAddrV4::new(ip, port), activity: activity.clone(), reply,
        }).ok()?;
        let port = result.recv_timeout(Duration::from_secs(2)).ok()?;
        let mut bridge = BRIDGE.lock().ok()?;
        let bridge = bridge.as_mut().filter(|bridge| bridge.media.same_channel(&media))?;
        bridge.media_activity.insert(call, activity);
        Some(port)
    }).ok().flatten().unwrap_or(0)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_media_active(call: *const u8) -> bool {
    (|| {
        let call = unsafe { bytes::<MEDIA_TAG>(call) }?;
        let bridge = BRIDGE.lock().ok()?;
        Some(bridge.as_ref()?.media_activity.get(&call)?.recent())
    })().unwrap_or(false)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn submarine_ygg_close_media(call: *const u8) {
    if let Some(call) = unsafe { bytes::<MEDIA_TAG>(call) } {
        if let Ok(mut bridge) = BRIDGE.lock() {
            if let Some(bridge) = bridge.as_mut() {
                bridge.media_activity.remove(&call);
                let _ = bridge.media.try_send(MediaCommand::Close(call));
            }
        }
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn submarine_ygg_stop() {
    if let Ok(mut bridge) = BRIDGE.lock() {
        if let Some(runtime) = bridge.take() {
            runtime.runtime.shutdown_timeout(Duration::from_secs(2));
        }
        ONLINE.store(false, Ordering::Relaxed);
    }
}

async fn run(key: SigningKey, config: Config, proxy: TcpListener, incoming: u16, gate: [u8;32], warm_targets: Vec<[u8; 32]>,
    media_requests: Option<tokio::sync::mpsc::Receiver<MediaCommand>>, authenticated_preface: bool,
) {
    let core = Core::new(key, config);
    core.init_links().await;
    core.start().await;
    let monitor=core.clone();
    let mut warm_targets = warm_targets;
    tokio::spawn(async move {
        loop {
            let online = monitor.get_peers().await.iter().any(|peer| peer.up);
            ONLINE.store(online,Ordering::Relaxed);
            if online && !warm_targets.is_empty() {
                for target in warm_targets.drain(..) {
                    if target != *monitor.public_key() {
                        monitor.send_lookup(Addr::from(target)).await;
                    }
                }
            }
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
    });
    let stack = Arc::new(TcpStack::new(core.packet_conn()));
    let media=media_requests.map(|requests| tokio::spawn(relay_media(core.clone(),stack.clone(),requests)));
    let mut listener = stack.listen(SERVICE).await;
    let inbound = Arc::new(Semaphore::new(8));
    let outbound = Arc::new(Semaphore::new(8));
    loop {
        tokio::select! {
            received = listener.accept() => {
                let Ok(stream) = received else { break };
                let Ok(slot) = inbound.clone().try_acquire_owned() else { continue };
                tokio::spawn(async move {
                    let _slot = slot;
                    let Ok(mut socket) = TcpStream::connect((Ipv4Addr::LOCALHOST,incoming)).await else { return };
                    if authenticated_preface {
                        if socket.write_all(&gate).await.is_err() || socket.write_all(&stream.remote_key().0).await.is_err() { return; }
                    }
                    bridge(stream,socket).await;
                });
            }
            connected = proxy.accept() => {
                let Ok((mut socket,_)) = connected else { break };
                let Ok(slot) = outbound.clone().try_acquire_owned() else { continue };
                let stack = stack.clone();
                let core = core.clone();
                tokio::spawn(async move {
                    let _slot = slot;
                    let mut credential = [0;32];
                    if !matches!(timeout(Duration::from_millis(500),socket.read_exact(&mut credential)).await, Ok(Ok(_))) ||
                        credential!=gate { return }
                    let mut key = [0;32];
                    if !matches!(timeout(Duration::from_millis(500),socket.read_exact(&mut key)).await, Ok(Ok(_))) { return }
                    let target = Addr::from(key);
                    core.send_lookup(target).await;
                    let stream = match stack.connect(target,SERVICE).await {
                        Ok(stream) => stream,
                        Err(_) => {
                            #[cfg(test)]
                            eprintln!("Route failed with {} connected peer(s)",
                                core.get_peers().await.iter().filter(|peer| peer.up).count());
                            let _ = socket.write_u8(0).await;
                            return;
                        }
                    };
                    if socket.write_u8(1).await.is_err() { return; }
                    bridge(socket,stream).await;
                });
            }
        }
    }
    if let Some(media)=media { media.abort(); }
    stack.close().await;
}

async fn relay_media(core: Arc<Core>, stack: Arc<TcpStack>, mut requests: tokio::sync::mpsc::Receiver<MediaCommand>) {
    let mut inbound=stack.listen_datagram(MEDIA_SERVICE).await;
    let mut sessions=std::collections::HashMap::<[u8;MEDIA_TAG],MediaSession>::new();
    loop {
        tokio::select! {
            request=requests.recv() => match request {
                Some(MediaCommand::Open {call,peer,target,activity,reply}) => {
                    if sessions.len()>=2 || sessions.contains_key(&call) { continue; }
                    let Ok(socket)=UdpSocket::bind(SocketAddrV4::new(*target.ip(),0)).await else { continue };
                    if socket.connect(target).await.is_err() { continue; }
                    let Ok(bound)=socket.local_addr() else { continue };
                    if reply.send(bound.port()).is_err() { continue; }
                    let peer=Addr::from(peer);
                    core.send_lookup(peer).await;
                    let socket=Arc::new(socket);
                    let sender=socket.clone();
                    let overlay=stack.clone();
                    let sent_activity=activity.clone();
                    let outbound=tokio::spawn(async move {
                        let mut data=[0;MAX_MEDIA_PACKET+1];
                        while let Ok(size)=sender.recv(&mut data).await {
                            if !(1..=MAX_MEDIA_PACKET).contains(&size) { continue; }
                            let mut packet=Vec::with_capacity(MEDIA_TAG+size);
                            packet.extend_from_slice(&call);
                            packet.extend_from_slice(&data[..size]);
                            if overlay.send_datagram(&peer,MEDIA_SERVICE,packet).await.is_ok() {
                                sent_activity.record(&data[..size], true);
                            }
                        }
                    });
                    sessions.insert(call,MediaSession {peer,socket,activity,outbound});
                }
                Some(MediaCommand::Close(call)) => { sessions.remove(&call); }
                None => break,
            },
            received=inbound.recv() => {
                let Ok((packet,peer))=received else { break };
                if !(MEDIA_TAG+1..=MEDIA_TAG+MAX_MEDIA_PACKET).contains(&packet.len()) { continue; }
                let tag: [u8;MEDIA_TAG]=packet[..MEDIA_TAG].try_into().expect("checked packet length");
                if let Some(session)=sessions.get(&tag).filter(|session| session.peer==peer) {
                    let media=&packet[MEDIA_TAG..];
                    if session.socket.send(media).await.is_ok() {
                        session.activity.record(media, false);
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn probe_requires_a_yggdrasil_handshake() {
        let reservation = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let uri = format!("tcp://{}", reservation.local_addr().unwrap());
        drop(reservation);
        let peer = Core::new(SigningKey::from_bytes(&[10; 32]), Config {
            listen: vec![uri.clone()], ..Config::default()
        });
        peer.init_links().await;
        peer.start().await;
        assert!(probe_peer(SigningKey::from_bytes(&[11; 32]), uri).await.is_some());
        let _ = peer.close().await;
    }

    #[tokio::test]
    async fn media_relay_forwards_both_directions_for_the_bound_call() {
        let reservation=TcpListener::bind((Ipv4Addr::LOCALHOST,0)).await.unwrap();
        let uri=format!("tcp://{}",reservation.local_addr().unwrap());
        drop(reservation);
        let first_key=SigningKey::from_bytes(&[12;32]);
        let second_key=SigningKey::from_bytes(&[13;32]);
        let first_id=first_key.verifying_key().to_bytes();
        let second_id=second_key.verifying_key().to_bytes();
        let first=Core::new(first_key,Config { listen:vec![uri.clone()],..Config::default() });
        let second=Core::new(second_key,Config { peers:vec![uri],listen:Vec::new(),..Config::default() });
        first.init_links().await;
        first.start().await;
        second.init_links().await;
        second.start().await;
        let first_stack=Arc::new(TcpStack::new(first.packet_conn()));
        let second_stack=Arc::new(TcpStack::new(second.packet_conn()));
        let (first_tx,first_rx)=tokio::sync::mpsc::channel(2);
        let (second_tx,second_rx)=tokio::sync::mpsc::channel(2);
        let first_task=tokio::spawn(relay_media(first.clone(),first_stack.clone(),first_rx));
        let second_task=tokio::spawn(relay_media(second.clone(),second_stack.clone(),second_rx));
        let media_a=UdpSocket::bind((Ipv4Addr::LOCALHOST,0)).await.unwrap();
        let media_b=UdpSocket::bind((Ipv4Addr::LOCALHOST,0)).await.unwrap();
        let tag=[14;MEDIA_TAG];
        let first_activity=Arc::new(MediaActivity::new());
        let second_activity=Arc::new(MediaActivity::new());
        let (first_reply,first_port)=std::sync::mpsc::sync_channel(1);
        let (second_reply,second_port)=std::sync::mpsc::sync_channel(1);
        first_tx.send(MediaCommand::Open {call:tag,peer:second_id,
            target:SocketAddrV4::new(Ipv4Addr::LOCALHOST,media_a.local_addr().unwrap().port()),activity:first_activity.clone(),reply:first_reply}).await.unwrap();
        second_tx.send(MediaCommand::Open {call:tag,peer:first_id,
            target:SocketAddrV4::new(Ipv4Addr::LOCALHOST,media_b.local_addr().unwrap().port()),activity:second_activity.clone(),reply:second_reply}).await.unwrap();
        let first_port=tokio::task::spawn_blocking(move || first_port.recv_timeout(Duration::from_secs(2)).unwrap()).await.unwrap();
        let second_port=tokio::task::spawn_blocking(move || second_port.recv_timeout(Duration::from_secs(2)).unwrap()).await.unwrap();
        media_a.connect((Ipv4Addr::LOCALHOST,first_port)).await.unwrap();
        media_b.connect((Ipv4Addr::LOCALHOST,second_port)).await.unwrap();
        timeout(Duration::from_secs(10),async {
            while !second.get_peers().await.iter().any(|peer| peer.up) {
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
            let mut buffer=[0;32];
            let size=loop {
                media_a.send(b"media-a").await.unwrap();
                if let Ok(result)=timeout(Duration::from_millis(250),media_b.recv(&mut buffer)).await {
                    break result.unwrap();
                }
            };
            assert_eq!(&buffer[..size],b"media-a");
            assert!(!first_activity.recent() && !second_activity.recent());
            let rtp=[0x80,96,0,1,0,0,0,1,0,0,0,1,42];
            media_b.send(&rtp).await.unwrap();
            let size=media_a.recv(&mut buffer).await.unwrap();
            assert_eq!(&buffer[..size],&rtp);
            while !(first_activity.recent() && second_activity.recent()) {
                tokio::task::yield_now().await;
            }
        }).await.expect("UDP packets should cross the Yggdrasil relay in both directions");
        first_task.abort();
        second_task.abort();
        first_stack.close().await;
        second_stack.close().await;
    }

    #[tokio::test]
    async fn two_clients_exchange_bytes_through_a_bootstrap_node() {
        let reservation = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let relay_uri = format!("tcp://{}", reservation.local_addr().unwrap());
        drop(reservation);
        let relay = Core::new(
            SigningKey::from_bytes(&[1; 32]),
            Config { listen: vec![relay_uri.clone()], ..Config::default() },
        );
        relay.init_links().await;
        relay.start().await;

        let config = Config { peers: vec![relay_uri], listen: Vec::new(), ..Config::default() };
        let exchange = tokio::spawn(assert_exchange(config, [2; 32], [3; 32]));
        timeout(Duration::from_secs(8), async {
            while relay.get_peers().await.iter().filter(|peer| peer.up).count() != 2 {
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        }).await.expect("both clients must join the bootstrap node");
        exchange.await.unwrap();
        let _ = relay.close().await;
    }

    #[tokio::test]
    #[ignore = "requires public Yggdrasil peers in SUBMARINE_YGG_TEST_PEERS"]
    async fn two_clients_exchange_bytes_through_public_peers() {
        let peers = std::env::var("SUBMARINE_YGG_TEST_PEERS").unwrap();
        let config = Config {
            peers: peers.lines().map(str::to_owned).collect(),
            listen: Vec::new(),
            node_info_privacy: true,
            ..Config::default()
        };
        let seed = |name| hex::decode(std::env::var(name).unwrap()).unwrap().try_into().unwrap();
        assert_exchange(config, seed("SUBMARINE_YGG_TEST_SEED_A"), seed("SUBMARINE_YGG_TEST_SEED_B")).await;
    }

    #[tokio::test]
    #[ignore = "requires another device running the complementary public route test"]
    async fn exchange_between_devices() {
        let env = |name| std::env::var(name).unwrap();
        let seed: [u8; 32] = hex::decode(env("SUBMARINE_YGG_TEST_SEED")).unwrap().try_into().unwrap();
        let target: [u8; 32] = hex::decode(env("SUBMARINE_YGG_TEST_TARGET")).unwrap().try_into().unwrap();
        let role = env("SUBMARINE_YGG_TEST_ROLE");
        let local = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let proxy = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let proxy_addr = proxy.local_addr().unwrap();
        let gate = [9; 32];
        let config = Config {
            peers: env("SUBMARINE_YGG_TEST_PEERS").lines().map(str::to_owned).collect(),
            listen: Vec::new(),
            ..Config::default()
        };
        let node = tokio::spawn(run(SigningKey::from_bytes(&seed), config, proxy, local.local_addr().unwrap().port(), gate, vec![target], None, false));
        timeout(Duration::from_secs(45), async {
            if role == "receive" {
                let (mut socket, _) = local.accept().await.unwrap();
                let mut payload = [0; 7];
                socket.read_exact(&mut payload).await.unwrap();
                assert_eq!(&payload, b"message");
                socket.write_all(b"ack").await.unwrap();
                tokio::time::sleep(Duration::from_secs(1)).await;
            } else {
                let mut socket = open_route(proxy_addr, gate, target).await;
                socket.write_all(b"message").await.unwrap();
                let mut ack = [0; 3];
                socket.read_exact(&mut ack).await.unwrap();
                assert_eq!(&ack, b"ack");
            }
        }).await.expect("the two devices must exchange a message and acknowledgment");
        node.abort();
    }

    async fn open_route(address: std::net::SocketAddr, gate: [u8; 32], target: [u8; 32]) -> TcpStream {
        for _ in 0..3 {
            let mut socket = TcpStream::connect(address).await.unwrap();
            socket.write_all(&gate).await.unwrap();
            socket.write_all(&target).await.unwrap();
            if socket.read_u8().await.unwrap() == 1 { return socket; }
        }
        panic!("the native route must be available");
    }

    async fn assert_exchange(config: Config, first: [u8; 32], second: [u8; 32]) {
        let first = SigningKey::from_bytes(&first);
        let second = SigningKey::from_bytes(&second);
        let target = second.verifying_key().to_bytes();
        let receiver = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let outbound = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let other_proxy = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let endpoint = outbound.local_addr().unwrap();
        let receiver_port = receiver.local_addr().unwrap().port();
        let gate = [4; 32];
        let sender = tokio::spawn(run(first, config.clone(), outbound, receiver_port, gate, vec![target], None, false));
        let recipient = tokio::spawn(run(second, config, other_proxy, receiver_port, gate, Vec::new(), None, false));

        timeout(Duration::from_secs(45), async {
            let mut socket = open_route(endpoint, gate, target).await;
            socket.write_all(b"message").await.unwrap();
            let (mut incoming, _) = receiver.accept().await.unwrap();
            let mut message = [0; 7];
            incoming.read_exact(&mut message).await.unwrap();
            assert_eq!(&message, b"message");
            incoming.write_all(b"ack").await.unwrap();
            let mut ack = [0; 3];
            socket.read_exact(&mut ack).await.unwrap();
            assert_eq!(&ack, b"ack");
        }).await.expect("the bridge must deliver a message and its acknowledgment");

        sender.abort();
        recipient.abort();
    }
}

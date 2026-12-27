//! Which key exchange the release HTTPS clients offer and agree on, measured by
//! local TLS servers. The clients are the shipped ones: only the root
//! certificate, proxy or time limit is replaced for one request where a test
//! needs it, never the crypto provider or its groups.
use super::*;
use crate::{
    git_location::Location,
    git_setup::{Visibility, visibility},
};
use rustls::{
    CertificateError, HandshakeKind, NamedGroup, ProtocolVersion, ServerConfig, ServerConnection,
    SupportedProtocolVersion,
    crypto::{
        SupportedKxGroup,
        aws_lc_rs::{self, kx_group},
    },
    pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer},
    server::{ClientHello, ResolvesServerCert},
    sign::CertifiedKey,
    version::{TLS12, TLS13},
};
use std::{
    io::Write,
    net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream},
    sync::{Arc, Mutex},
    thread::{self, JoinHandle},
    time::Instant,
};
use ureq::tls::{Certificate, RootCerts, TlsConfig};

const LOOPBACK: Ipv4Addr = Ipv4Addr::LOCALHOST;
/// Loopback too, but the fixture certificate names only 127.0.0.1 and localhost.
const UNNAMED: Ipv4Addr = Ipv4Addr::new(127, 0, 0, 2);
const TLS13_ONLY: &[&SupportedProtocolVersion] = &[&TLS13];
const TLS12_ONLY: &[&SupportedProtocolVersion] = &[&TLS12];

/// Presents the fixture certificate and keeps the groups of the ClientHello.
#[derive(Debug)]
struct Recorder {
    key: Arc<CertifiedKey>,
    offered: Mutex<Vec<NamedGroup>>,
}
impl ResolvesServerCert for Recorder {
    fn resolve(&self, hello: ClientHello<'_>) -> Option<Arc<CertifiedKey>> {
        *self.offered.lock().unwrap() = hello.named_groups().unwrap_or_default().to_vec();
        Some(self.key.clone())
    }
}

/// What one connection looked like from the server.
struct Seen {
    offered: Vec<NamedGroup>,
    agreed: Option<NamedGroup>,
    version: Option<ProtocolVersion>,
    retried: bool,
    /// The request line; none if the client gave up during the handshake.
    request: Option<String>,
}

fn accept(listener: &TcpListener) -> TcpStream {
    listener.set_nonblocking(true).unwrap();
    let started = Instant::now();
    loop {
        match listener.accept() {
            Ok((tcp, _)) => {
                tcp.set_nonblocking(false).unwrap();
                tcp.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
                tcp.set_write_timeout(Some(Duration::from_secs(5))).unwrap();
                return tcp;
            }
            Err(_) if started.elapsed() < Duration::from_secs(10) => {
                thread::sleep(Duration::from_millis(2));
            }
            Err(_) => panic!("no client connected"),
        }
    }
}
fn head(stream: &mut impl Read) -> Option<String> {
    let mut bytes = vec![];
    while !bytes.ends_with(b"\r\n\r\n") {
        let mut byte = [0];
        stream.read_exact(&mut byte).ok()?;
        bytes.push(byte[0]);
    }
    String::from_utf8(bytes).ok()
}

/// A TLS server for one connection that knows only these groups and versions.
fn server(
    host: Ipv4Addr,
    groups: &[&'static dyn SupportedKxGroup],
    versions: &'static [&'static SupportedProtocolVersion],
) -> (SocketAddr, JoinHandle<Seen>) {
    let provider = rustls::crypto::CryptoProvider {
        kx_groups: groups.to_vec(),
        ..aws_lc_rs::default_provider()
    };
    let key = CertifiedKey::from_der(
        vec![CertificateDer::from(
            include_bytes!("../tests/fixtures/loopback-server.der").to_vec(),
        )],
        PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(
            include_bytes!("../tests/fixtures/loopback-public-test-key.der").to_vec(),
        )),
        &provider,
    )
    .unwrap();
    let recorder = Arc::new(Recorder {
        key: Arc::new(key),
        offered: Mutex::default(),
    });
    let config = ServerConfig::builder_with_provider(Arc::new(provider))
        .with_protocol_versions(versions)
        .unwrap()
        .with_no_client_auth()
        .with_cert_resolver(recorder.clone());
    let listener = TcpListener::bind((host, 0)).unwrap();
    let address = listener.local_addr().unwrap();
    let worker = thread::spawn(move || {
        let tcp = accept(&listener);
        let connection = ServerConnection::new(Arc::new(config)).unwrap();
        let mut stream = rustls::StreamOwned::new(connection, tcp);
        let request = head(&mut stream);
        if request.is_some() {
            stream
                .write_all(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
                .unwrap();
            stream.conn.send_close_notify();
            stream.flush().unwrap();
        }
        let offered = recorder.offered.lock().unwrap().clone();
        Seen {
            offered,
            agreed: stream
                .conn
                .negotiated_key_exchange_group()
                .map(|group| group.name()),
            version: stream.conn.protocol_version(),
            retried: stream.conn.handshake_kind() == Some(HandshakeKind::FullWithHelloRetryRequest),
            request: request.and_then(|head| head.lines().next().map(str::to_owned)),
        }
    });
    (address, worker)
}
fn fixture_ca() -> TlsConfig {
    TlsConfig::builder()
        .root_certs(RootCerts::new_with_certs(&[Certificate::from_der(
            include_bytes!("../tests/fixtures/loopback-ca.der"),
        )]))
        .build()
}
/// One request by the Snippets Cloud client, trusting the fixture's CA.
fn get(address: SocketAddr, proxy: Option<ureq::Proxy>) -> std::result::Result<u16, ureq::Error> {
    agent(true)
        .get(format!("https://{address}/probe"))
        .config()
        .tls_config(fixture_ca())
        .proxy(proxy)
        .build()
        .call()
        .map(|response| response.status().as_u16())
}
fn assert_hybrid_first(offered: &[NamedGroup]) {
    assert_eq!(offered.first(), Some(&NamedGroup::X25519MLKEM768));
    for classical in [
        NamedGroup::X25519,
        NamedGroup::secp256r1,
        NamedGroup::secp384r1,
    ] {
        assert!(offered.contains(&classical), "{classical:?} is not offered");
    }
}

#[test]
fn a_server_with_the_hybrid_group_gets_a_quantum_safe_key_exchange() {
    for groups in [
        &[kx_group::X25519MLKEM768][..],
        // A usual server: the hybrid group beside the classical ones.
        &[
            kx_group::X25519MLKEM768,
            kx_group::X25519,
            kx_group::SECP256R1,
        ][..],
    ] {
        let (address, worker) = server(LOOPBACK, groups, TLS13_ONLY);
        assert_eq!(get(address, None).unwrap(), 200);
        let seen = worker.join().unwrap();
        assert_hybrid_first(&seen.offered);
        assert_eq!(seen.agreed, Some(NamedGroup::X25519MLKEM768));
        assert_eq!(seen.version, Some(ProtocolVersion::TLSv1_3));
        assert!(!seen.retried, "the hybrid share is in the first message");
        assert_eq!(seen.request.as_deref(), Some("GET /probe HTTP/1.1"));
    }
}

#[test]
fn a_classical_server_still_works() {
    // rustls sends key shares for the hybrid group and P-384, its first classical
    // group. A server that knows neither asks for its own with a
    // HelloRetryRequest: one more round trip, not a failure.
    for (group, retried) in [
        (kx_group::X25519, true),
        (kx_group::SECP256R1, true),
        (kx_group::SECP384R1, false),
    ] {
        let (address, worker) = server(LOOPBACK, &[group], TLS13_ONLY);
        assert_eq!(get(address, None).unwrap(), 200, "{group:?}");
        let seen = worker.join().unwrap();
        assert_hybrid_first(&seen.offered);
        assert_eq!(seen.agreed, Some(group.name()));
        assert_eq!(seen.retried, retried, "{group:?}");
    }
    // TLS 1.2 has no hybrid groups at all.
    let (address, worker) = server(
        LOOPBACK,
        &[kx_group::X25519, kx_group::SECP256R1],
        TLS12_ONLY,
    );
    assert_eq!(get(address, None).unwrap(), 200);
    let seen = worker.join().unwrap();
    assert_eq!(seen.version, Some(ProtocolVersion::TLSv1_2));
    assert_eq!(seen.agreed, Some(NamedGroup::X25519));
}

/// Both release clients with their own root certificates: the hybrid group comes
/// first, and a certificate from an unknown CA ends the connection before a
/// request is sent, whatever the server's groups are.
#[test]
fn an_untrusted_certificate_is_refused_with_either_key_exchange() {
    for groups in [&[kx_group::X25519MLKEM768][..], &[kx_group::X25519][..]] {
        let (address, worker) = server(LOOPBACK, groups, TLS13_ONLY);
        let url = ServerURL::parse(&format!("https://{address}")).unwrap();
        assert!(matches!(CloudClient::discover(url), Err(Failure::Network)));
        let seen = worker.join().unwrap();
        assert_hybrid_first(&seen.offered);
        assert_eq!(seen.request, None);

        let (address, worker) = server(LOOPBACK, groups, TLS13_ONLY);
        let location = Location::parse(&format!("https://{address}/me/open.git"), false).unwrap();
        assert_eq!(visibility(&location, false), Visibility::Unknown);
        let seen = worker.join().unwrap();
        assert_hybrid_first(&seen.offered);
        assert_eq!(seen.request, None);
    }
}

#[test]
fn a_certificate_for_another_host_is_refused_with_either_key_exchange() {
    for groups in [&[kx_group::X25519MLKEM768][..], &[kx_group::X25519][..]] {
        let (address, worker) = server(UNNAMED, groups, TLS13_ONLY);
        let error = match get(address, None).unwrap_err() {
            ureq::Error::Rustls(error) => error,
            ureq::Error::Io(error) => *error.into_inner().unwrap().downcast().unwrap(),
            other => panic!("unexpected failure: {other}"),
        };
        assert!(
            matches!(
                error,
                rustls::Error::InvalidCertificate(
                    CertificateError::NotValidForName
                        | CertificateError::NotValidForNameContext { .. }
                )
            ),
            "{error}"
        );
        assert_eq!(worker.join().unwrap().request, None);
    }
}

/// The larger hybrid ClientHello passes a CONNECT proxy, which sees only the
/// tunnel's address.
#[test]
fn the_hybrid_group_is_agreed_through_a_connect_proxy() {
    let (address, worker) = server(LOOPBACK, aws_lc_rs::DEFAULT_KX_GROUPS, TLS13_ONLY);
    let listener = TcpListener::bind((LOOPBACK, 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let tunnel = thread::spawn(move || {
        let mut client = accept(&listener);
        let request = head(&mut client).unwrap();
        let mut upstream = TcpStream::connect(address).unwrap();
        client
            .write_all(b"HTTP/1.1 200 Connection established\r\n\r\n")
            .unwrap();
        let (mut from_client, mut to_upstream) =
            (client.try_clone().unwrap(), upstream.try_clone().unwrap());
        let outgoing = thread::spawn(move || std::io::copy(&mut from_client, &mut to_upstream));
        let _ = std::io::copy(&mut upstream, &mut client);
        let _ = client.shutdown(std::net::Shutdown::Both);
        let _ = outgoing.join().unwrap();
        request
    });
    let proxy = ureq::Proxy::new(&format!("http://127.0.0.1:{port}")).unwrap();
    assert_eq!(get(address, Some(proxy)).unwrap(), 200);
    let seen = worker.join().unwrap();
    assert_hybrid_first(&seen.offered);
    assert_eq!(seen.agreed, Some(NamedGroup::X25519MLKEM768));
    let request = tunnel.join().unwrap();
    assert!(
        request.starts_with(&format!("CONNECT {address} HTTP/1.1\r\n")),
        "{request}"
    );
}

/// A server that keeps sending, but never finishes the handshake, can't hold
/// the request past its overall time limit.
#[test]
fn the_overall_time_limit_covers_the_handshake() {
    let listener = TcpListener::bind((LOOPBACK, 0)).unwrap();
    let address = listener.local_addr().unwrap();
    let worker = thread::spawn(move || {
        let mut tcp = accept(&listener);
        // The start of a 16,000-byte handshake record, then one byte at a time.
        let mut next = tcp.write_all(&[0x16, 0x03, 0x03, 0x3e, 0x80]);
        let started = Instant::now();
        while next.is_ok() && started.elapsed() < Duration::from_secs(8) {
            thread::sleep(Duration::from_millis(50));
            next = tcp.write_all(&[0]);
        }
    });
    let started = Instant::now();
    let error = agent(true)
        .get(format!("https://{address}/probe"))
        .config()
        .tls_config(fixture_ca())
        .proxy(None)
        .timeout_global(Some(Duration::from_millis(500)))
        .build()
        .call()
        .unwrap_err();
    assert!(
        matches!(error, ureq::Error::Timeout(ureq::Timeout::Global)),
        "{error}"
    );
    assert!(started.elapsed() < Duration::from_secs(4));
    worker.join().unwrap();
}

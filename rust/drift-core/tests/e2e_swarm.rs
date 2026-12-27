use drift_core::{
    create_torrent, CreateTorrentOptions, EncryptionMode, Session, SessionConfig, TorrentState,
    WebUiServer, WebUiSettings,
};
use std::fs;
use std::net::SocketAddr;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

#[tokio::test]
async fn loopback_e2e_plain_and_mse_require_and_magnet_metadata() {
    let seed_tmp = tempfile::tempdir().unwrap();
    let seed_state = tempfile::tempdir().unwrap();
    let leech_tmp = tempfile::tempdir().unwrap();
    let leech_state = tempfile::tempdir().unwrap();

    // Create deterministic 80 KB payload spanning 5 pieces (16 KiB each).
    let file_name = "sample.bin";
    let payload: Vec<u8> = (0..80_000u32).map(|i| ((i * 31) % 256) as u8).collect();
    let src_file = seed_tmp.path().join(file_name);
    fs::write(&src_file, &payload).unwrap();

    let (torrent_bytes, meta, magnet) = create_torrent(
        &src_file,
        CreateTorrentOptions {
            piece_length: 16_384,
            trackers: vec![],
            comment: Some("E2E".into()),
            is_private: false,
            name_override: None,
        },
        |_| {},
    )
    .unwrap();

    // Start seeder with MSE/PE EncryptionMode::Require!
    let seeder = Session::start(SessionConfig {
        default_save_dir: seed_tmp.path().to_path_buf(),
        state_dir: seed_state.path().to_path_buf(),
        listen_port: 0,
        encryption: EncryptionMode::Require,
        enable_dht: false,
        enable_pex: true,
        anonymous_mode: false,
        https_only_trackers: false,
        ..Default::default()
    })
    .await
    .unwrap();

    let ih = seeder
        .add_torrent_bytes(&torrent_bytes, None, None, false, true)
        .await
        .unwrap();
    seeder.recheck(&ih).unwrap();
    let s_det = seeder.torrent_detail(&ih).unwrap();
    assert!((s_det.summary.progress - 1.0).abs() < 0.001, "seeder should have 100%");

    // Start leecher using MAGNET LINK ONLY + MSE/PE EncryptionMode::Require!
    let leecher = Session::start(SessionConfig {
        default_save_dir: leech_tmp.path().to_path_buf(),
        state_dir: leech_state.path().to_path_buf(),
        listen_port: 0,
        encryption: EncryptionMode::Require,
        enable_dht: false,
        enable_pex: true,
        anonymous_mode: true,
        https_only_trackers: false,
        ..Default::default()
    })
    .await
    .unwrap();

    let ih2 = leecher
        .add_magnet(&magnet, None, true, true)
        .await
        .unwrap();
    assert_eq!(ih, ih2);
    let seed_addr: SocketAddr = format!("127.0.0.1:{}", seeder.listen_port).parse().unwrap();
    leecher.add_peer(&ih2, seed_addr).unwrap();

    // Wait up to 15 seconds for BEP 9 metadata + encrypted piece transfer to finish.
    let mut completed = false;
    for _ in 0..60 {
        tokio::time::sleep(Duration::from_millis(250)).await;
        if let Some(d) = leecher.torrent_detail(&ih2) {
            if d.summary.progress >= 0.9999 && d.summary.completed_bytes == meta.total_length {
                completed = true;
                assert!(d.peers.iter().all(|p| p.encrypted));
                break;
            }
        }
    }
    assert!(completed, "magnet + MSE/PE encrypted transfer did not complete in time");

    let downloaded = fs::read(leech_tmp.path().join(file_name)).unwrap();
    assert_eq!(downloaded, payload, "downloaded bytes must match source exactly");

    // Verify localhost Range streaming on the downloaded file.
    let stream_url = leecher.stream_url(&ih2, 0).unwrap();
    let port = leecher.streaming.port;
    let path = stream_url.split(&format!(":{port}")).nth(1).unwrap();
    let mut sock = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    sock.write_all(
        format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=1000-1127\r\n\r\n")
            .as_bytes(),
    )
    .await
    .unwrap();
    let mut resp = Vec::new();
    sock.read_to_end(&mut resp).await.unwrap();
    let split = resp.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
    assert!(String::from_utf8_lossy(&resp[..split]).starts_with("HTTP/1.1 206 Partial Content"));
    assert_eq!(&resp[split + 4..], &payload[1000..1128]);

    // Verify VPN kill switch immediately blocks active torrent state.
    leecher.set_vpn_blocked(true);
    let snap = leecher.snapshot();
    assert!(snap.vpn_blocked);
    assert_eq!(snap.torrents[0].state, TorrentState::BlockedByVpn);
    assert_eq!(snap.torrents[0].connected_peers, 0);

    // Verify WebUI auth + cookie + brute-force lockout.
    let mut webui = WebUiServer::start(
        leecher.clone(),
        WebUiSettings {
            enabled: true,
            bind_addr: "127.0.0.1".into(),
            port: 0,
            username: "admin".into(),
            password_hash: drift_core::hash_password("drift-pass-123"),
        },
    )
    .await
    .unwrap();
    let wp = webui.bound_port;

    // Unauthenticated /api/status -> 401
    let r = raw_http(wp, "GET /api/status HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").await;
    assert!(r.starts_with("HTTP/1.1 401"));

    // Valid login -> 200 with HttpOnly cookie
    let body = r#"{"username":"admin","password":"drift-pass-123"}"#;
    let r_login = raw_http(
        wp,
        &format!(
            "POST /api/login HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
            body.len()
        ),
    )
    .await;
    assert!(r_login.starts_with("HTTP/1.1 200"));
    assert!(r_login.contains("HttpOnly; SameSite=Strict"));
    let cookie = r_login
        .lines()
        .find_map(|l| l.strip_prefix("Set-Cookie: "))
        .unwrap()
        .split(';')
        .next()
        .unwrap();

    let r_status = raw_http(
        wp,
        &format!("GET /api/status HTTP/1.1\r\nHost: 127.0.0.1\r\nCookie: {cookie}\r\n\r\n"),
    )
    .await;
    assert!(r_status.starts_with("HTTP/1.1 200"));
    assert!(r_status.contains(&ih2));

    // 5 failed logins -> 6th attempt gets 429 lockout
    let bad = r#"{"username":"admin","password":"nope"}"#;
    let bad_req = format!(
        "POST /api/login HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{bad}",
        bad.len()
    );
    for _ in 0..5 {
        let rr = raw_http(wp, &bad_req).await;
        assert!(rr.starts_with("HTTP/1.1 401"));
    }
    let locked = raw_http(wp, &bad_req).await;
    assert!(locked.starts_with("HTTP/1.1 429"));

    webui.stop();
    leecher.shutdown();
    seeder.shutdown();
}

async fn raw_http(port: u16, req: &str) -> String {
    let mut s = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    s.write_all(req.as_bytes()).await.unwrap();
    let mut out = String::new();
    s.read_to_string(&mut out).await.unwrap();
    out
}

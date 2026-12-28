use drift_core::{
    create_torrent, CreateTorrentOptions, EncryptionMode, Session, SessionConfig, TorrentMeta,
    TorrentState, TorrentVersion, WebUiServer, WebUiSettings,
};
use std::fs;
use std::net::SocketAddr;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

#[tokio::test]
async fn loopback_e2e_plain_and_mse_require_magnet_vpn_recovery_and_webui_qbt() {
    let seed_tmp = tempfile::tempdir().unwrap();
    let seed_state = tempfile::tempdir().unwrap();
    let leech_tmp = tempfile::tempdir().unwrap();
    let leech_state = tempfile::tempdir().unwrap();

    // Deterministic 80 KB payload spanning 5 pieces (16 KiB each).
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
            version: TorrentVersion::V1,
        },
        |_| {},
    )
    .unwrap();

    let seeder = Session::start(SessionConfig {
        default_save_dir: seed_tmp.path().to_path_buf(),
        state_dir: seed_state.path().to_path_buf(),
        listen_port: 0,
        encryption: EncryptionMode::Require,
        enable_dht: false,
        enable_pex: true,
        enable_lsd: false,
        enable_upnp: false,
        enable_utp: false,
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
    // Wait for async recheck to complete.
    let mut verified = false;
    for _ in 0..40 {
        tokio::time::sleep(Duration::from_millis(50)).await;
        if let Some(d) = seeder.torrent_detail(&ih) {
            if d.summary.state != TorrentState::Checking && (d.summary.progress - 1.0).abs() < 0.001 {
                verified = true;
                break;
            }
        }
    }
    assert!(verified, "seeder async recheck did not reach 100%");

    let leecher = Session::start(SessionConfig {
        default_save_dir: leech_tmp.path().to_path_buf(),
        state_dir: leech_state.path().to_path_buf(),
        listen_port: 0,
        encryption: EncryptionMode::Require,
        enable_dht: false,
        enable_pex: true,
        enable_lsd: false,
        enable_upnp: false,
        enable_utp: false,
        anonymous_mode: true,
        https_only_trackers: false,
        ..Default::default()
    })
    .await
    .unwrap();

    let ih2 = leecher.add_magnet(&magnet, None, true, true).await.unwrap();
    assert_eq!(ih, ih2);
    let seed_addr: SocketAddr = format!("127.0.0.1:{}", seeder.listen_port).parse().unwrap();
    leecher.add_peer(&ih2, seed_addr).unwrap();

    // Wait for BEP 9 metadata + encrypted piece transfer to finish.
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

    // Verify localhost Range streaming.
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

    // Verify VPN kill switch drops peers AND recovery clears stop_tx cleanly.
    leecher.set_vpn_blocked(true);
    let snap = leecher.snapshot();
    assert!(snap.vpn_blocked);
    assert_eq!(snap.torrents[0].state, TorrentState::BlockedByVpn);
    assert_eq!(snap.torrents[0].connected_peers, 0);

    leecher.set_vpn_blocked(false);
    let snap_after = leecher.snapshot();
    assert!(!snap_after.vpn_blocked);
    assert_ne!(snap_after.torrents[0].state, TorrentState::BlockedByVpn);

    // Verify WebUI auth, DNS rebinding rejection, save_dir jail, qBittorrent v2 API, and lockout.
    let mut webui = WebUiServer::start(
        leecher.clone(),
        WebUiSettings {
            enabled: true,
            bind_addr: "127.0.0.1".into(),
            port: 0,
            username: "admin".into(),
            password_hash: drift_core::hash_password("drift-pass-123"),
            use_tls: false,
        },
    )
    .await
    .unwrap();
    let wp = webui.bound_port;

    let r_rebind = raw_http(wp, "GET /api/status HTTP/1.1\r\nHost: evil.attacker.example\r\n\r\n").await;
    assert!(r_rebind.starts_with("HTTP/1.1 403"));

    let r = raw_http(wp, &format!("GET /api/status HTTP/1.1\r\nHost: 127.0.0.1:{wp}\r\n\r\n")).await;
    assert!(r.starts_with("HTTP/1.1 401"));

    // qBittorrent v2 login
    let qbt_body = "username=admin&password=drift-pass-123";
    let r_qbt = raw_http(
        wp,
        &format!(
            "POST /api/v2/auth/login HTTP/1.1\r\nHost: 127.0.0.1:{wp}\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: {}\r\n\r\n{qbt_body}",
            qbt_body.len()
        ),
    )
    .await;
    assert!(r_qbt.starts_with("HTTP/1.1 200"));
    assert!(r_qbt.ends_with("Ok."));
    let qbt_cookie = r_qbt
        .lines()
        .find_map(|l| l.strip_prefix("Set-Cookie: "))
        .unwrap()
        .split(';')
        .next()
        .unwrap();

    let r_info = raw_http(
        wp,
        &format!("GET /api/v2/torrents/info HTTP/1.1\r\nHost: 127.0.0.1:{wp}\r\nCookie: {qbt_cookie}\r\n\r\n"),
    )
    .await;
    assert!(r_info.starts_with("HTTP/1.1 200"));
    assert!(r_info.contains(&ih2));

    // Native API save_dir jail rejects traversal outside default_save_dir
    let jail_body = r#"{"magnet":"magnet:?xt=urn:btih:1111111111111111111111111111111111111111","save_dir":"/tmp/escape"}"#;
    let r_jail = raw_http(
        wp,
        &format!(
            "POST /api/torrents/add HTTP/1.1\r\nHost: 127.0.0.1:{wp}\r\nCookie: {qbt_cookie}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{jail_body}",
            jail_body.len()
        ),
    )
    .await;
    assert!(r_jail.starts_with("HTTP/1.1 403"), "expected 403 for escaped save_dir, got: {r_jail}");

    // 5 failed logins -> 6th attempt gets 429 lockout
    let bad = r#"{"username":"admin","password":"nope"}"#;
    let bad_req = format!(
        "POST /api/login HTTP/1.1\r\nHost: 127.0.0.1:{wp}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{bad}",
        bad.len()
    );
    for _ in 0..5 {
        let rr = raw_http(wp, &bad_req).await;
        assert!(rr.starts_with("HTTP/1.1 401"));
    }
    let locked = raw_http(wp, &bad_req).await;
    assert!(locked.starts_with("HTTP/1.1 429"));

    webui.stop_and_wait().await;
    assert!(!leecher.recent_logs().is_empty());
    leecher.shutdown();
    seeder.shutdown();
}

#[tokio::test]
async fn webseed_e2e_and_bep52_hybrid_create_parse() {
    let srv_dir = tempfile::tempdir().unwrap();
    let dst_dir = tempfile::tempdir().unwrap();
    let dst_state = tempfile::tempdir().unwrap();
    let payload: Vec<u8> = (0..40_000u32).map(|i| (i % 199) as u8).collect();
    let file_path = srv_dir.path().join("ws.bin");
    fs::write(&file_path, &payload).unwrap();

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let data = payload.clone();
    let srv = tokio::spawn(async move {
        for _ in 0..8 {
            let Ok(Ok((mut s, _))) = tokio::time::timeout(Duration::from_secs(6), listener.accept()).await else {
                break;
            };
            let mut buf = [0u8; 2048];
            let Ok(n) = s.read(&mut buf).await else { continue };
            let req = String::from_utf8_lossy(&buf[..n]);
            let range = req
                .lines()
                .find_map(|l| l.strip_prefix("Range: bytes="))
                .unwrap_or("0-0")
                .trim();
            let (st_s, en_s) = range.split_once('-').unwrap_or(("0", "0"));
            let st: usize = st_s.parse().unwrap_or(0);
            let en: usize = en_s.parse().unwrap_or(data.len() - 1).min(data.len() - 1);
            let slice = &data[st..=en];
            let hdr = format!(
                "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes {st}-{en}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                data.len(),
                slice.len()
            );
            let _ = s.write_all(hdr.as_bytes()).await;
            let _ = s.write_all(slice).await;
        }
    });

    let (tbytes, meta, _) = create_torrent(
        &file_path,
        CreateTorrentOptions {
            piece_length: 16_384,
            version: TorrentVersion::Hybrid,
            ..Default::default()
        },
        |_| {},
    )
    .unwrap();
    assert_eq!(meta.version, TorrentVersion::Hybrid);
    assert!(meta.info_hash_v2.is_some());

    // Inject web seed URL into a reparsed v1+ws torrent.
    let mut meta_ws = TorrentMeta::from_bencode(&tbytes).unwrap();
    meta_ws.web_seeds = vec![format!("http://127.0.0.1:{port}/ws.bin")];
    let ws_tbytes = meta_ws.to_bencode();

    // Verify default SSRF guard blocks loopback WebSeed URLs.
    let gate = drift_core::proxy::NetworkGate::new();
    let blocked = drift_core::webseed::fetch_piece(
        &format!("http://127.0.0.1:{port}/ws.bin"),
        &meta_ws,
        0,
        &gate,
        false,
        false,
        true,
    )
    .await;
    assert!(blocked.is_err(), "expected WebSeed SSRF guard to block loopback");

    let sess = Session::start(SessionConfig {
        default_save_dir: dst_dir.path().to_path_buf(),
        state_dir: dst_state.path().to_path_buf(),
        listen_port: 0,
        enable_dht: false,
        enable_lsd: false,
        enable_upnp: false,
        enable_utp: false,
        enable_web_seeds: true,
        allow_private_web_seeds: true,
        ..Default::default()
    })
    .await
    .unwrap();
    let ih = sess
        .add_torrent_bytes(&ws_tbytes, None, None, false, true)
        .await
        .unwrap();

    let mut done = false;
    for _ in 0..40 {
        tokio::time::sleep(Duration::from_millis(250)).await;
        if let Some(d) = sess.torrent_detail(&ih) {
            if d.summary.progress >= 0.9999 {
                done = true;
                break;
            }
        }
    }
    assert!(done, "BEP 19 WebSeed download did not complete in time");
    assert_eq!(fs::read(dst_dir.path().join("ws.bin")).unwrap(), payload);
    sess.shutdown();
    srv.abort();
}

async fn raw_http(port: u16, req: &str) -> String {
    let mut s = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    s.write_all(req.as_bytes()).await.unwrap();
    let mut out = String::new();
    s.read_to_string(&mut out).await.unwrap();
    out
}

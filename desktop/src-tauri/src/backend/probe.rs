use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const FALLBACK_PORTS: &[u16] = &[19527, 29527, 39527];

pub(super) fn generate_shutdown_token() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let pid = std::process::id() as u128;
    let stack_addr = (&nanos as *const u128) as usize as u128;
    let mix1 = nanos ^ (pid.wrapping_mul(0x9E37_79B9_7F4A_7C15));
    let mix2 = stack_addr.wrapping_mul(0xBF58_476D_1CE4_E5B9) ^ (nanos >> 17);
    format!("{:016x}{:016x}", mix1 as u64, mix2 as u64)
}

fn is_port_available(port: u16) -> bool {
    if port == 0 {
        return false;
    }
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    // 先探测 127.0.0.1 是否有现有监听（覆盖 0.0.0.0 与 127.0.0.1 监听，且不触发 Windows 防火墙弹窗）
    if TcpStream::connect_timeout(&addr, Duration::from_millis(50)).is_ok() {
        return false;
    }
    // 再验证本地回环绑定（过滤 Windows Hyper-V 保留端口段或独占占用）
    TcpListener::bind(("127.0.0.1", port)).is_ok()
}

fn choose_available_port_with_candidates(
    preferred: u16,
    fallbacks: &[u16],
    env_override: Option<u16>,
) -> u16 {
    if let Some(p) = env_override {
        if is_port_available(p) {
            return p;
        }
    }
    if is_port_available(preferred) {
        return preferred;
    }
    for &candidate in fallbacks {
        if candidate != preferred && is_port_available(candidate) {
            return candidate;
        }
    }
    TcpListener::bind(("127.0.0.1", 0))
        .ok()
        .and_then(|l| l.local_addr().ok().map(|a| a.port()))
        .unwrap_or(preferred)
}

pub(super) fn choose_available_port(preferred: u16) -> u16 {
    let env_override = std::env::var("ZEQI_PORT")
        .ok()
        .and_then(|s| s.trim().parse::<u16>().ok())
        .filter(|&p| p > 0);
    choose_available_port_with_candidates(preferred, FALLBACK_PORTS, env_override)
}

fn parse_health_response_version(raw: &str) -> Option<String> {
    let (head, body) = raw.split_once("\r\n\r\n").or_else(|| raw.split_once("\n\n"))?;
    if !head.contains(" 200 ") {
        return None;
    }
    let json_start = body.find('{')?;
    let json_end = body.rfind('}')?;
    if json_end < json_start {
        return None;
    }
    let val: serde_json::Value = serde_json::from_str(&body[json_start..=json_end]).ok()?;
    if val.get("status").and_then(|v| v.as_str()) != Some("UP") {
        return None;
    }
    if val.get("service").and_then(|v| v.as_str()) != Some("ZeQi") {
        return None;
    }
    if val.get("ready").and_then(|v| v.as_bool()) == Some(false) {
        return None;
    }
    Some(
        val.get("version")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_string(),
    )
}

pub(super) fn http_check_health_version(port: u16) -> Option<String> {
    let addr: SocketAddr = ([127, 0, 0, 1], port).into();
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_millis(350)).ok()?;
    let _ = stream.set_read_timeout(Some(Duration::from_millis(600)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(400)));
    let req = format!(
        "GET /api/health HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n"
    );
    if stream.write_all(req.as_bytes()).is_err() {
        return None;
    }
    let mut data = Vec::with_capacity(1024);
    let mut chunk = [0u8; 512];
    while data.len() < 4096 {
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => data.extend_from_slice(&chunk[..n]),
            Err(_) => break,
        }
    }
    if data.is_empty() {
        return None;
    }
    let text = String::from_utf8_lossy(&data);
    parse_health_response_version(&text)
}

/// 仅接受本机后端的明确状态行。断线、超时或错误均不能被当成已安全收尾。
pub(super) fn exit_step(port: u16, token: &str, owner: &str, step: &str) -> Option<bool> {
    if !matches!(step, "prepare" | "stop" | "status" | "cancel" | "commit")
        || owner.len() != 32 || !owner.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    let addr: SocketAddr = ([127, 0, 0, 1], port).into();
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_millis(750)).ok()?;
    stream.set_read_timeout(Some(Duration::from_secs(3))).ok()?;
    stream.set_write_timeout(Some(Duration::from_secs(1))).ok()?;
    let path = if step == "commit" { String::new() } else { format!("/{step}") };
    let req = format!(
        "POST /api/system/shutdown{path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nX-ZeQi-Shutdown-Token: {token}\r\nX-ZeQi-Exit-Id: {owner}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    );
    stream.write_all(req.as_bytes()).ok()?;
    let mut header = [0u8; 13];
    stream.read_exact(&mut header).ok()?;
    match &header {
        b"HTTP/1.1 200 " => Some(true),
        b"HTTP/1.1 202 " => Some(false),
        _ => None,
    }
}

pub(super) fn http_post_shutdown(port: u16, token: &str) -> bool {
    let addr: SocketAddr = ([127, 0, 0, 1], port).into();
    let Ok(mut stream) = TcpStream::connect_timeout(&addr, Duration::from_millis(500)) else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(Duration::from_millis(1200)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(500)));
    let req = format!(
        "POST /api/system/shutdown HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nX-ZeQi-Shutdown-Token: {token}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    );
    if stream.write_all(req.as_bytes()).is_err() {
        return false;
    }
    let mut buf = [0u8; 256];
    match stream.read(&mut buf) {
        Ok(n) if n > 0 => String::from_utf8_lossy(&buf[..n]).contains(" 200 "),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use std::net::TcpListener;

    use super::{choose_available_port_with_candidates, parse_health_response_version};

    #[test]
    fn exit_check_distinguishes_busy_ready_and_unreachable() {
        use std::io::{Read, Write};
        for (code, expected) in [(200, Some(true)), (202, Some(false)), (409, None), (403, None)] {
            let socket = TcpListener::bind(("127.0.0.1", 0)).unwrap();
            let port = socket.local_addr().unwrap().port();
            let responder = std::thread::spawn(move || {
                let (mut peer, _) = socket.accept().unwrap();
                let mut buf = [0; 512];
                let len = peer.read(&mut buf).unwrap();
                let request = String::from_utf8_lossy(&buf[..len]);
                assert!(request.starts_with("POST /api/system/shutdown/prepare HTTP/1.1"));
                assert!(request.contains("X-ZeQi-Exit-Id: "));
                assert!(request.contains("X-ZeQi-Shutdown-Token: test\r\n"));
                write!(peer, "HTTP/1.1 {code} result\r\nContent-Length: 0\r\n\r\n").unwrap();
            });
            assert_eq!(super::exit_step(port, "test", &super::generate_shutdown_token(), "prepare"), expected);
            responder.join().unwrap();
        }
        assert_eq!(super::exit_step(0, "test", "invalid", "stop"), None);
    }

    #[test]
    fn choose_port_falls_back_deterministically_then_ephemeral() {
        // 1. 占用一个临时首选端口，确认自动命中首个空闲候选端口
        let busy_preferred = TcpListener::bind(("127.0.0.1", 0)).expect("bind preferred");
        let p_preferred = busy_preferred.local_addr().unwrap().port();

        let free_probe = TcpListener::bind(("127.0.0.1", 0)).expect("bind free candidate");
        let p_candidate = free_probe.local_addr().unwrap().port();
        drop(free_probe);

        let chosen = choose_available_port_with_candidates(p_preferred, &[p_candidate], None);
        assert_eq!(chosen, p_candidate);

        // 2. 首选端口与所有候选端口均被占用时，回退至系统分配的随机可用高位端口
        let busy_candidate = TcpListener::bind(("127.0.0.1", 0)).expect("bind busy candidate");
        let p_busy_candidate = busy_candidate.local_addr().unwrap().port();

        let ephemeral =
            choose_available_port_with_candidates(p_preferred, &[p_busy_candidate], None);
        assert_ne!(ephemeral, 0);
        assert_ne!(ephemeral, p_preferred);
        assert_ne!(ephemeral, p_busy_candidate);

        // 3. 显式环境变量覆盖（空闲时优先采用）
        let free_env = TcpListener::bind(("127.0.0.1", 0)).expect("bind env port");
        let p_env = free_env.local_addr().unwrap().port();
        drop(free_env);

        let chosen_env =
            choose_available_port_with_candidates(p_preferred, &[p_busy_candidate], Some(p_env));
        assert_eq!(chosen_env, p_env);
    }

    #[test]
    fn parse_health_response_extracts_version_only_for_healthy_zeqi() {
        let ok = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{\"status\":\"UP\",\"service\":\"ZeQi\",\"version\":\"1.4.1\"}";
        assert_eq!(parse_health_response_version(ok).as_deref(), Some("1.4.1"));

        let down = "HTTP/1.1 200 OK\r\n\r\n{\"status\":\"DOWN\",\"service\":\"ZeQi\",\"version\":\"1.4.1\"}";
        assert!(parse_health_response_version(down).is_none());

        let other = "HTTP/1.1 500 Internal Server Error\r\n\r\n{\"status\":\"UP\",\"service\":\"ZeQi\",\"version\":\"1.4.1\"}";
        assert!(parse_health_response_version(other).is_none());

        let starting = "HTTP/1.1 200 OK\r\n\r\n{\"status\":\"UP\",\"service\":\"ZeQi\",\"version\":\"1.4.1\",\"ready\":false}";
        assert!(parse_health_response_version(starting).is_none());
    }
}

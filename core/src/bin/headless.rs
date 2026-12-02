//! `tessura-headless` — run the receiver without a window.
//!
//! Usage: tessura-headless [--port 54820] [--staging-dir DIR] [--extract-dir DIR] [--token HEX]

use std::path::PathBuf;
use std::sync::Arc;

use tessura_core::pairing::PairingInfo;
use tessura_core::server::ReceiverServer;
use tessura_core::state::ReceiverState;
use tessura_core::{default_base_dir, resolve_tools_dir, DEFAULT_PORT};

fn main() -> std::io::Result<()> {
    let mut port = DEFAULT_PORT;
    let mut staging = default_base_dir().join("Staging");
    let mut extract = default_base_dir().join("Extracted");
    let mut token: Option<String> = None;

    let mut args = std::env::args().skip(1);
    while let Some(a) = args.next() {
        let mut val = || args.next().unwrap_or_else(|| die(&format!("{a} needs a value")));
        match a.as_str() {
            "--port" => port = val().parse().unwrap_or_else(|_| die("--port must be a number")),
            "--staging-dir" => staging = PathBuf::from(val()),
            "--extract-dir" => extract = PathBuf::from(val()),
            "--token" => token = Some(val()),
            "-h" | "--help" => {
                println!("tessura-headless [--port N] [--staging-dir DIR] [--extract-dir DIR] [--token HEX]");
                return Ok(());
            }
            other => die(&format!("unknown argument: {other}")),
        }
    }

    let rt = tokio::runtime::Runtime::new()?;
    rt.block_on(async move {
        let pairing = PairingInfo::new(port, token);
        let state = ReceiverState::new(
            staging,
            extract,
            pairing.token.clone(),
            resolve_tools_dir(),
            Some(Arc::new(|kind: &str, payload: serde_json::Value| {
                if kind != "extraction_log" && kind != "part_progress" {
                    println!("[{kind}] {payload}");
                }
            })),
            None,
        );
        state.resume_interrupted();
        let mut server = ReceiverServer::start_with_fallback(state, "0.0.0.0", port).await?;
        let pairing = PairingInfo { port: server.addr.port(), ..pairing };
        println!("Tessura receiver listening on {}:{}", pairing.host, pairing.port);
        println!("Pairing QR JSON: {}", pairing.to_json());
        tokio::signal::ctrl_c().await?;
        server.stop();
        Ok(())
    })
}

fn die(msg: &str) -> ! {
    eprintln!("tessura-headless: {msg}");
    std::process::exit(2)
}

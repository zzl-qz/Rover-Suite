use rover_rust_runner::plugin::PluginRegistry;
use rover_rust_runner::runner::{serve, SocketTarget};
use std::env;
use std::process;
use std::sync::Arc;

fn main() {
    let args: Vec<String> = env::args().collect();
    let mut socket_arg: Option<String> = None;
    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--socket" | "-s" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("missing value for --socket");
                    process::exit(2);
                }
                socket_arg = Some(args[i].clone());
            }
            "--help" | "-h" => {
                println!(
                    "Usage: rover-rust-runner --socket <unix:///path.sock | tcp://host:port>"
                );
                return;
            }
            other => {
                eprintln!("unknown argument: {}", other);
                process::exit(2);
            }
        }
        i += 1;
    }

    let raw_socket = socket_arg
        .or_else(|| env::var("ROVER_EXT_SOCKET").ok())
        .unwrap_or_else(|| "unix:///tmp/rover-rust.sock".to_string());

    let target = match SocketTarget::parse(&raw_socket) {
        Ok(t) => t,
        Err(err) => {
            eprintln!("invalid socket: {}", err);
            process::exit(2);
        }
    };

    let registry = Arc::new(PluginRegistry::with_builtins());
    if let Err(err) = serve(&target, registry) {
        eprintln!("runner exited with error: {}", err);
        process::exit(1);
    }
}

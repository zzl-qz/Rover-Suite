use std::process::ExitCode;

use roverctl::cli;
use roverctl::error::EXIT_OK;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().collect();
    let result = cli::parse_from_env(&args).and_then(|parsed| roverctl::dispatch(&parsed));

    match result {
        Ok(()) => ExitCode::from(EXIT_OK as u8),
        Err(err) => {
            if !err.message.is_empty() {
                eprintln!("error: {}", err.message);
            }
            ExitCode::from(err.exit_code.clamp(1, 255) as u8)
        }
    }
}

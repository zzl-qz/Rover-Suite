pub mod cli;
pub mod commands;
pub mod error;
pub mod http;
pub mod json;
pub mod output;

use cli::{Command, ParsedCli};
use error::CliError;
use output::Style;

/// Executes a parsed CLI invocation and returns `Ok(())` on exit code 0.
pub fn dispatch(parsed: &ParsedCli) -> Result<(), CliError> {
    let style = Style::detect(parsed.global.no_color);
    match &parsed.command {
        Command::Help(topic) => {
            print!("{}", cli::help_text(topic.as_deref()));
            Ok(())
        }
        Command::Version => {
            println!("{}", cli::version_string());
            Ok(())
        }
        Command::Diff(args) => commands::diff::run(args, &parsed.global, style),
        Command::Apply(args) => commands::apply::run(args, &parsed.global, style),
        Command::Doctor(args) => commands::doctor::run(args, &parsed.global, style),
        Command::Bench(args) => commands::bench::run(args, &parsed.global, style),
    }
}

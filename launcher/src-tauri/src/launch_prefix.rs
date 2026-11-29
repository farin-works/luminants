//! Steam-style launch options: environment, wrappers, %command%, game arguments.
//! The launcher never invokes a shell or interprets a command substitution.

#[derive(Debug, Default, PartialEq, Eq)]
pub(crate) struct LaunchPrefix {
    pub(crate) env: Vec<(String, String)>,
    pub(crate) wrapper: Vec<String>,
    pub(crate) game_args: Vec<String>,
}

// Minecraft options that must come from the verified launch plan/settings.
const PROTECTED_GAME_OPTIONS: &[&str] = &[
    "--username",
    "--uuid",
    "--accesstoken",
    "--clientid",
    "--xuid",
    "--usertype",
    "--userproperties",
    "--profileproperties",
    "--version",
    "--versiontype",
    "--gamedir",
    "--assetsdir",
    "--assetindex",
    "--classpath",
    "--nativesdirectory",
    "--launchername",
    "--launcherversion",
    "--width",
    "--height",
    "--fullscreen",
];

fn valid_game_option(arg: &str) -> bool {
    !arg.is_empty()
        && !PROTECTED_GAME_OPTIONS.contains(
            &arg.split('=')
                .next()
                .unwrap_or("")
                .to_ascii_lowercase()
                .as_str(),
        )
}

fn tokens(input: &str) -> Result<Vec<String>, String> {
    let mut result = Vec::new();
    let mut word = String::new();
    let mut started = false;
    let mut quote: Option<char> = None;
    let mut chars = input.chars().peekable();
    while let Some(ch) = chars.next() {
        if quote == Some(ch) {
            quote = None;
        } else if quote.is_none() && matches!(ch, '\'' | '"') {
            quote = Some(ch);
            started = true;
        } else if ch == '\\' && quote != Some('\'') {
            if chars
                .peek()
                .is_some_and(|next| matches!(next, '\\' | '\'' | '"') || next.is_whitespace())
            {
                word.push(chars.next().expect("peeked next character"));
            } else {
                word.push(ch);
            }
            started = true;
        } else if quote.is_none() && ch.is_whitespace() {
            if started {
                result.push(std::mem::take(&mut word));
                started = false;
            }
        } else {
            word.push(ch);
            started = true;
        }
    }
    if quote.is_some() {
        return Err("Unclosed quote in launch prefix".into());
    }
    if started {
        result.push(word);
    }
    Ok(result)
}

fn valid_env_key(key: &str) -> bool {
    let mut chars = key.bytes();
    matches!(chars.next(), Some(b'A'..=b'Z' | b'a'..=b'z' | b'_'))
        && chars.all(|ch| ch.is_ascii_alphanumeric() || ch == b'_')
}

pub(crate) fn parse(input: &str) -> Result<LaunchPrefix, String> {
    if input.trim().is_empty() {
        return Ok(LaunchPrefix::default());
    }
    if input.len() > 2048 || input.contains(['\0', '\r', '\n']) {
        return Err("Launch prefix is too long or contains invalid characters".into());
    }
    let mut parts = tokens(input)?;
    let marker_index = parts
        .iter()
        .position(|part| part == "%command%")
        .ok_or("Launch options must contain %command%")?;
    if parts.len() > 32
        || parts
            .iter()
            .skip(marker_index + 1)
            .any(|part| part == "%command%")
    {
        return Err("Launch options must contain exactly one %command%".into());
    }
    let game_args = parts.split_off(marker_index + 1);
    parts.pop();
    if !game_args.iter().all(|arg| valid_game_option(arg)) {
        return Err("Launch options cannot override managed Minecraft arguments".into());
    }
    let mut result = LaunchPrefix {
        game_args,
        ..LaunchPrefix::default()
    };
    for token in parts {
        if token.is_empty() {
            return Err("Empty command or argument in launch prefix".into());
        }
        if result.wrapper.is_empty() {
            if let Some((key, value)) = token.split_once('=') {
                if !valid_env_key(key) {
                    return Err(format!("Invalid environment variable name: {key}"));
                }
                if [
                    "JAVA_TOOL_OPTIONS",
                    "_JAVA_OPTIONS",
                    "JDK_JAVA_OPTIONS",
                    "CLASSPATH",
                ]
                .contains(&key.to_ascii_uppercase().as_str())
                {
                    return Err(format!("Environment variable {key} cannot be overridden"));
                }
                result.env.push((key.to_owned(), value.to_owned()));
                continue;
            }
        }
        result.wrapper.push(token);
    }
    Ok(result)
}

pub(crate) fn command(java: &str, prefix: &LaunchPrefix) -> tokio::process::Command {
    let mut command = if let Some((wrapper, args)) = prefix.wrapper.split_first() {
        let mut command = tokio::process::Command::new(wrapper);
        command.args(args).arg(java);
        command
    } else {
        tokio::process::Command::new(java)
    };
    for (key, value) in &prefix.env {
        command.env(key, value);
    }
    command
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn supports_env_only_and_wrappers() {
        assert_eq!(parse("").unwrap(), LaunchPrefix::default());
        assert_eq!(parse("%command%").unwrap(), LaunchPrefix::default());
        assert_eq!(parse("prime-run %command%").unwrap().wrapper, ["prime-run"]);
        assert_eq!(
            parse("MANGOHUD=1 gamemoderun %command%").unwrap(),
            LaunchPrefix {
                env: vec![("MANGOHUD".into(), "1".into())],
                wrapper: vec!["gamemoderun".into()],
                game_args: vec![],
            }
        );
        assert_eq!(
            parse("KEY=\"value with spaces\" \"/opt/my wrapper/run\" --flag %command%").unwrap(),
            LaunchPrefix {
                env: vec![("KEY".into(), "value with spaces".into())],
                wrapper: vec!["/opt/my wrapper/run".into(), "--flag".into()],
                game_args: vec![],
            }
        );
    }

    #[test]
    fn does_not_expand_variables_or_shell_syntax() {
        assert_eq!(
            parse("PATH=$HOME/bin echo ';' %command%").unwrap().wrapper,
            ["echo", ";"]
        );
        assert_eq!(
            parse("KEY=value\\ with\\ spaces %command%").unwrap().env,
            [("KEY".into(), "value with spaces".into())]
        );
    }

    #[test]
    fn creates_process_with_environment_wrapper_then_java() {
        let prefix = parse("MANGOHUD=1 gamescope -f -- %command% --option 1").unwrap();
        assert_eq!(prefix.game_args, ["--option", "1"]);
        let command = command("/opt/java 25/bin/java", &prefix);
        let process = command.as_std();
        assert_eq!(process.get_program(), "gamescope");
        assert_eq!(
            process.get_args().collect::<Vec<_>>(),
            ["-f", "--", "/opt/java 25/bin/java"]
        );
        let env = process.get_envs().collect::<Vec<_>>();
        assert_eq!(env, [("MANGOHUD".as_ref(), Some("1".as_ref()))]);
    }

    #[test]
    fn preserves_direct_java_launch_without_prefix() {
        let command = command("/opt/java/bin/java", &parse("").unwrap());
        assert_eq!(command.as_std().get_program(), "/opt/java/bin/java");
        assert_eq!(command.as_std().get_args().count(), 0);
    }

    #[test]
    fn accepts_options_after_the_substituted_command() {
        let parsed =
            parse("MANGOHUD=1 prime-run %command% --option 1 --quickPlaySingleplayer world")
                .unwrap();
        assert_eq!(parsed.wrapper, ["prime-run"]);
        assert_eq!(parsed.env, [("MANGOHUD".into(), "1".into())]);
        assert_eq!(
            parsed.game_args,
            ["--option", "1", "--quickPlaySingleplayer", "world"]
        );
        let parsed = parse("%command% --label 'value with spaces'").unwrap();
        assert_eq!(parsed.game_args, ["--label", "value with spaces"]);
    }

    #[test]
    fn rejects_ambiguous_or_unsafe_prefixes() {
        for bad in [
            "prime-run",
            "%command% %command%",
            "%command% --username other",
            "%command% --accessToken=other",
            "%command% --gameDir=/tmp/elsewhere",
            "%command% --fullscreen",
            "KEY=\"unterminated %command%",
            "JAVA_TOOL_OPTIONS=-javaagent:x.jar %command%",
            "CLASSPATH=other %command%",
            "BAD-NAME=value %command%",
            "prime-run '' %command%",
            &"x".repeat(2049),
        ] {
            assert!(parse(bad).is_err(), "accepted: {bad}");
        }
    }
}

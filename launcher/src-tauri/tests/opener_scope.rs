//! Verify the actual Tauri opener scope with the same glob matcher used by
//! tauri-plugin-opener. Keep links narrowly scoped to official destinations.

use glob::Pattern;
use serde_json::Value;

fn permitted_url_patterns() -> Vec<Pattern> {
    let capability: Value =
        serde_json::from_str(include_str!("../capabilities/default.json")).unwrap();
    assert_eq!(capability["windows"], serde_json::json!(["main"]));
    let permissions = capability["permissions"].as_array().unwrap();

    // Broad opener permissions bypass the explicit URL scope.
    for permission in permissions {
        if let Some(name) = permission.as_str() {
            assert_ne!(name, "opener:default");
            assert_ne!(name, "opener:allow-open-url");
        }
    }

    let scopes: Vec<_> = permissions
        .iter()
        .filter(|permission| permission["identifier"] == "opener:allow-open-url")
        .collect();
    assert_eq!(scopes.len(), 1, "exactly one scoped opener permission");

    scopes[0]["allow"]
        .as_array()
        .unwrap()
        .iter()
        .map(|entry| {
            let literal = entry["url"].as_str().unwrap();
            assert!(literal.starts_with("https://"));
            assert!(!literal.contains('*'), "URL wildcard would broaden access");
            // Glob syntax treats ? as a wildcard. Bracket escaping keeps the
            // query separator on /skins literal without changing the UI URL.
            assert!(!literal.contains("?lang="));
            Pattern::new(literal).expect("opener pattern must parse")
        })
        .collect()
}

#[test]
fn account_and_social_links_open_but_untrusted_urls_do_not() {
    let patterns = permitted_url_patterns();
    let allowed = [
        "https://ely.by/",
        "https://ely.by/skins?lang=ru",
        "https://example.com/",
        "https://t.me/arkfarin",
        "https://github.com/arkfarin",
        "https://www.youtube.com/@MrBeast",
        "https://discord.gg/mABggDeew",
        "https://www.minecraft.net/",
        "https://fabricmc.net/",
    ];
    for link in allowed {
        assert!(
            patterns.iter().any(|pattern| pattern.matches(link)),
            "expected opener to allow {link}"
        );
    }

    let denied = [
        "http://ely.by/",
        "https://ely.by.evil.example/",
        "https://ely.by/skinsXlang=ru",
        "https://ely.by/skins?lang=en",
        "https://ely.by/other",
        "https://example.com/phishing",
        "file:///etc/passwd",
        "javascript:alert(1)",
    ];
    for link in denied {
        assert!(
            patterns.iter().all(|pattern| !pattern.matches(link)),
            "untrusted URL unexpectedly permitted: {link}"
        );
    }
}

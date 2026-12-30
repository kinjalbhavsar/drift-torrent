// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Kinjal Bhavsar

use regex::RegexBuilder;

const MAX_RSS_REGEX_LEN: usize = 512;
const MAX_RSS_REGEX_COMPILED_BYTES: usize = 256 * 1024;
const MAX_RSS_TITLE_LEN: usize = 1024;

fn compile_rss_regex(pattern: &str) -> Result<regex::Regex, String> {
    let trimmed = pattern.trim();
    if trimmed.len() > MAX_RSS_REGEX_LEN {
        return Err(format!("Exceeds {MAX_RSS_REGEX_LEN} characters"));
    }
    RegexBuilder::new(trimmed)
        .case_insensitive(true)
        .size_limit(MAX_RSS_REGEX_COMPILED_BYTES)
        .dfa_size_limit(MAX_RSS_REGEX_COMPILED_BYTES)
        .build()
        .map_err(|e| e.to_string())
}

/// Validates an RSS filter regex using Rust's linear-time `regex` engine.
/// Returns `None` when valid (or blank), or `Some(error_message)` when invalid or too complex.
pub fn validate_rss_regex(pattern: &str) -> Option<String> {
    let trimmed = pattern.trim();
    if trimmed.is_empty() {
        return None;
    }
    compile_rss_regex(trimmed).err()
}

/// Matches a feed title against optional include/exclude regexes in guaranteed linear time.
/// Fails closed (`false`) if either non-blank pattern fails validation/compilation.
pub fn matches_rss_filter(title: &str, include_regex: &str, exclude_regex: &str) -> bool {
    let bounded = if title.len() > MAX_RSS_TITLE_LEN {
        let mut end = MAX_RSS_TITLE_LEN;
        while end > 0 && !title.is_char_boundary(end) {
            end -= 1;
        }
        &title[..end]
    } else {
        title
    };
    let inc = include_regex.trim();
    if !inc.is_empty() {
        let Ok(re) = compile_rss_regex(inc) else {
            return false;
        };
        if !re.is_match(bounded) {
            return false;
        }
    }
    let exc = exclude_regex.trim();
    if !exc.is_empty() {
        let Ok(re) = compile_rss_regex(exc) else {
            return false;
        };
        if re.is_match(bounded) {
            return false;
        }
    }
    true
}

/// Evaluates include/exclude regexes against a batch of feed titles, compiling each pattern once.
/// Fails closed (all `false`) if either non-blank pattern fails validation/compilation.
pub fn filter_rss_titles(titles: &[String], include_regex: &str, exclude_regex: &str) -> Vec<bool> {
    if titles.is_empty() {
        return Vec::new();
    }
    let inc = include_regex.trim();
    let inc_re = if !inc.is_empty() {
        match compile_rss_regex(inc) {
            Ok(r) => Some(r),
            Err(_) => return vec![false; titles.len()],
        }
    } else {
        None
    };
    let exc = exclude_regex.trim();
    let exc_re = if !exc.is_empty() {
        match compile_rss_regex(exc) {
            Ok(r) => Some(r),
            Err(_) => return vec![false; titles.len()],
        }
    } else {
        None
    };
    titles
        .iter()
        .map(|title| {
            let bounded = if title.len() > MAX_RSS_TITLE_LEN {
                let mut end = MAX_RSS_TITLE_LEN;
                while end > 0 && !title.is_char_boundary(end) {
                    end -= 1;
                }
                &title[..end]
            } else {
                title.as_str()
            };
            let inc_ok = inc_re.as_ref().map(|r| r.is_match(bounded)).unwrap_or(true);
            let exc_hit = exc_re.as_ref().map(|r| r.is_match(bounded)).unwrap_or(false);
            inc_ok && !exc_hit
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn valid_groups_and_tv_patterns_compile_and_match() {
        assert_eq!(validate_rss_regex("S\\d+E\\d+.*1080p"), None);
        assert_eq!(validate_rss_regex("(ab)+"), None);
        assert_eq!(validate_rss_regex("(ab){2,}"), None);
        assert_eq!(validate_rss_regex("ubuntu.*24\\.04.*amd64"), None);
        assert!(matches_rss_filter("Show.S02E05.1080p.WEB", "S\\d+E\\d+.*1080p", "720p"));
        assert!(!matches_rss_filter("Show.S02E05.720p.WEB", "S\\d+E\\d+.*1080p", "720p"));
        assert!(matches_rss_filter("ababab", "(ab)+", ""));
    }

    #[test]
    fn redos_patterns_run_in_linear_time_and_invalid_fail_closed() {
        // Linear-time engine handles classic catastrophic backtracking patterns instantly.
        assert_eq!(validate_rss_regex("(a+)+$"), None);
        assert!(!matches_rss_filter(&format!("{}!", "a".repeat(200)), "(a+)+$", ""));
        assert!(validate_rss_regex("[unclosed").is_some());
        assert!(!matches_rss_filter("Ubuntu 24.04", "[unclosed", ""));
        assert!(validate_rss_regex("(?<n>a)\\k<n>").is_some()); // backrefs rejected by regex crate
    }

    #[test]
    fn batch_filter_matches_once_and_fails_closed() {
        let titles = vec![
            "Show.S01E02.1080p.WEB".to_string(),
            "Show.S01E02.1080p.CAM".to_string(),
            "Show.S01E02.720p.WEB".to_string(),
        ];
        assert_eq!(
            filter_rss_titles(&titles, "S\\d+E\\d+.*1080p", "CAM"),
            vec![true, false, false]
        );
        assert_eq!(filter_rss_titles(&[], "1080p", ""), Vec::<bool>::new());
        assert_eq!(
            filter_rss_titles(&titles, "[unclosed", ""),
            vec![false, false, false]
        );
    }
}

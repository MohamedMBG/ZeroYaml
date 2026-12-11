package io.zeroyaml.controlplane.execution;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Masks recognized credentials in Job output before it is stored.
 *
 * <p>The Runner applies the same rules to each output stream before chunking,
 * so a credential that spans chunks or writes is already masked when it
 * arrives (see {@code runner/internal/joblogs/redact.go}). This class is the
 * Control Plane's own check at the trust boundary: it applies the rules to
 * every chunk independently, so output from a Runner that did not mask is
 * still masked before storage, except for a credential split across two
 * chunks. Keep both rule sets identical.</p>
 *
 * <p>Rules recognize credentials that ZeroYAML itself handles or that
 * commonly reach build output: URL user information, HTTP authorization
 * values, bearer tokens, GitHub tokens, and PEM private keys. Values that do
 * not match a rule, such as a password printed on its own, are not
 * recognized. Each match is replaced by {@link #MASK}, and every rule only
 * matches at least as many bytes as it writes, so masking never grows a chunk
 * beyond the contract's 4096 bytes. Content is matched as ISO-8859-1, which
 * maps every byte to one character, so non-UTF-8 output keeps its other bytes
 * unchanged.</p>
 */
final class JobLogRedaction {

	static final String MASK = "***";

	/** Whitespace as both rule sets define it; Go and Java differ on {@code \s}. */
	private static final String SPACE = "\\t\\n\\x0B\\f\\r ";

	// Order matters: a private key block is masked whole before any other rule
	// could match inside it, and an authorization value is masked before the
	// shorter bearer rule sees it.
	private static final List<Rule> RULES = List.of(
			new Rule("(?s)-----BEGIN [A-Z0-9 ]{0,40}PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]{0,40}PRIVATE KEY-----|\\z)", MASK),
			new Rule("(?i)\\b([a-z][a-z0-9+.-]{0,31}://)[^" + SPACE + "/?#@\"'<>]{3,}+@", "$1" + MASK + "@"),
			new Rule("(?i)(\\bauthorization[\\t ]{0,8}[:=][\\t ]{0,8}(?:(?:bearer|basic|token)[\\t ]{1,8})?)[^"
					+ SPACE + "\"',;]{3,}+", "$1" + MASK),
			// RFC 6750 b64token, which covers base64url JSON Web Tokens.
			new Rule("(?i)(\\bbearer[\\t ]{1,8})[A-Za-z0-9._~+/-]{16,}+=*", "$1" + MASK),
			new Rule("\\b(?:gh[pousr]_[A-Za-z0-9]{36,}+|github_pat_[A-Za-z0-9_]{22,}+)\\b", MASK));

	private JobLogRedaction() {
	}

	/** Returns the record with recognized credentials masked; final markers carry no content. */
	static JobLogRecord redact(JobLogRecord record) {
		if (record.endOfOutput()) {
			return record;
		}
		var original = new String(record.content(), StandardCharsets.ISO_8859_1);
		var masked = mask(original);
		return masked.equals(original) ? record : record.withContent(masked.getBytes(StandardCharsets.ISO_8859_1));
	}

	static String mask(String text) {
		var masked = text;
		for (var rule : RULES) {
			masked = rule.pattern().matcher(masked).replaceAll(rule.replacement());
		}
		return masked;
	}

	private record Rule(Pattern pattern, String replacement) {
		Rule(String regex, String replacement) {
			this(Pattern.compile(regex), replacement);
		}
	}
}

package io.zeroyaml.controlplane.execution;

import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Masks recognized credentials in Job output before it is stored.
 *
 * <p>The Runner applies the same rules to whole lines of each output stream
 * before chunking, so a credential that spans chunks or writes is already
 * masked when it arrives (see {@code runner/internal/joblogs/redact.go}). This
 * class is the Control Plane's own check at the trust boundary. It sees one
 * chunk at a time, so it cannot recognize a credential split across two;
 * {@link GrpcJobLogService} therefore refuses records from a Runner that did
 * not mask them. Keep both rule sets identical.</p>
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

	// The credential is always the first group. Order matters: a private key
	// block is recognized before any other rule could match inside it. An
	// authorization value extends to the end of its line, because schemes are
	// open-ended and some, such as Digest, carry several quoted parameters.
	private static final List<Pattern> RULES = List.of(
			Pattern.compile("(?s)(-----BEGIN [A-Z0-9 ]{0,40}PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]{0,40}PRIVATE KEY-----|\\z))"),
			Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]{0,31}://([^" + SPACE + "/?#@\"'<>]{3,}+)@"),
			Pattern.compile("(?i)authorization[\"'\\\\]{0,4}[\\t ]{0,8}(?:=>|[:=])[\\t ]{0,8}([^\\r\\n]{3,}+)"),
			// RFC 6750 b64token, which covers base64url JSON Web Tokens.
			Pattern.compile("(?i)\\bbearer[\\t ]{1,8}([A-Za-z0-9._~+/-]{16,}+=*)"),
			Pattern.compile("\\b(gh[pousr]_[A-Za-z0-9]{36,}+|github_pat_[A-Za-z0-9_]{22,}+)\\b"));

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
		var covered = new BitSet(text.length());
		// Each rule sees what earlier rules matched as mask characters of the same length.
		var remaining = new StringBuilder(text);
		for (var rule : RULES) {
			var matches = rule.matcher(remaining.toString());
			while (matches.find()) {
				covered.set(matches.start(1), matches.end(1));
				for (int index = matches.start(1); index < matches.end(1); index++) {
					remaining.setCharAt(index, MASK.charAt(0));
				}
			}
		}
		var masked = new StringBuilder(text.length());
		for (int index = 0; index < text.length();) {
			if (covered.get(index)) {
				masked.append(MASK);
				index = covered.nextClearBit(index);
			} else {
				masked.append(text.charAt(index++));
			}
		}
		return masked.toString();
	}
}

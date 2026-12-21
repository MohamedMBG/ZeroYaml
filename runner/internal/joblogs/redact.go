package joblogs

import (
	"bytes"
	"net/url"
	"regexp"
	"slices"
	"strings"
	"time"
)

// Mask replaces every recognized credential in captured output.
const Mask = "***"

// MaxLineBytes bounds the partial line a SecretFilter holds per stream. No
// rule can tell whether a cut line ends inside a credential, so a longer line
// is never split: omittedLine replaces it.
const MaxLineBytes = 64 << 10

const omittedLine = "[output line omitted: too long to mask safely]"

// Whitespace as both rule sets define it; Go and Java differ on \s.
const ruleSpace = `\t\n\x0B\f\r `

// credentialRules each recognize one kind of credential, which is always the
// first group. The patterns match
// control-plane/src/main/java/io/zeroyaml/controlplane/execution/JobLogRedaction.java,
// which applies them again to each received chunk before storage; keep both
// sets identical. Every group matches at least len(Mask) bytes, so the rules
// never grow output.
//
// Order matters: a private key block is recognized before any other rule could
// match inside it. An authorization value extends to the end of its line,
// because schemes are open-ended and some, such as Digest, carry several
// quoted parameters. Text after the header on the same line is lost with it.
var credentialRules = []*regexp.Regexp{
	regexp.MustCompile(`(?s)(-----BEGIN [A-Z0-9 ]{0,40}PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]{0,40}PRIVATE KEY-----|\z))`),
	regexp.MustCompile(`(?i)\b[a-z][a-z0-9+.\-]{0,31}://([^` + ruleSpace + `/?#@"'<>]{3,})@`),
	regexp.MustCompile(`(?i)authorization["'\\]{0,4}[\t ]{0,8}(?:=>|[:=])[\t ]{0,8}([^\r\n]{3,})`),
	// RFC 6750 b64token, which covers base64url JSON Web Tokens.
	regexp.MustCompile(`(?i)\bbearer[\t ]{1,8}([A-Za-z0-9._~+/\-]{16,}=*)`),
	regexp.MustCompile(`\b(gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{22,})\b`),
}

var (
	privateKeyBegin = regexp.MustCompile(`-----BEGIN [A-Z0-9 ]{0,40}PRIVATE KEY-----`)
	privateKeyEnd   = regexp.MustCompile(`-----END [A-Z0-9 ]{0,40}PRIVATE KEY-----`)
)

// maxKeyMarkerBytes is the longest match of privateKeyBegin.
const maxKeyMarkerBytes = len("-----BEGIN ") + 40 + len("PRIVATE KEY-----")

// SecretFilter masks credentials in one output stream before its bytes reach
// the capture, so they are never sent to the Control Plane.
//
// It holds back the current partial line and masks each line as a whole, so a
// credential written in several pieces is still recognized. A line longer than
// MaxLineBytes is replaced by a notice and marks the output truncated. A
// private key block spans lines: once a line opens one, every following line is
// masked until a line closes it, or until Flush if none does. A partial line
// waits for its terminator or Flush, so output without a line ending, such as
// a prompt, can reach the capture late; it keeps the time its first byte was
// observed. Known credential values, such as the password in the repository
// location, are masked wherever they appear.
//
// Raw bytes are charged to the Job's shared budget before they are masked, so
// the work per Job is bounded even when masking shrinks the output.
//
// A SecretFilter belongs to one stream and is not safe for concurrent use;
// the Docker follower writes each stream from one goroutine.
type SecretFilter struct {
	next       StreamWriter
	secrets    [][]byte
	line       []byte
	observedAt time.Time
	inKey      bool
	omitting   bool
	err        error
}

// NewSecretFilter returns a filter that writes masked output to next. Every
// nonempty known value is masked, however short: a short one also masks
// unrelated output, which is preferred over storing the credential.
func NewSecretFilter(next StreamWriter, secrets []string) *SecretFilter {
	filter := &SecretFilter{next: next}
	for _, secret := range secrets {
		// Output is masked line by line, so a value that contains line endings
		// is only recognizable by its parts.
		for _, part := range strings.FieldsFunc(secret, func(r rune) bool { return r == '\n' || r == '\r' }) {
			filter.secrets = append(filter.secrets, []byte(part))
		}
	}
	return filter
}

// Write always consumes p. Once a budget is spent, Write discards later output
// and returns ErrOutputLimit, so the follower can stop reading. A line still
// open at that point is dropped, because the cut may lie inside a credential.
func (f *SecretFilter) Write(p []byte) (int, error) {
	n := len(p)
	if f.err != nil {
		return n, f.err
	}
	admitted, observedAt := f.next.admitRaw(n)
	for p = p[:admitted]; len(p) > 0 && f.err == nil; {
		segment := p[:min(len(p), MaxLineBytes-len(f.line))]
		if end := bytes.IndexAny(segment, "\r\n"); end >= 0 {
			segment = segment[:end+1]
		}
		if len(f.line) == 0 {
			f.observedAt = observedAt
		}
		f.line = append(f.line, segment...)
		p = p[len(segment):]
		if isLineEnd(f.line[len(f.line)-1]) {
			f.endLine()
		} else if len(f.line) == MaxLineBytes {
			f.omitLine()
		}
	}
	if f.err == nil && admitted < n {
		f.err = ErrOutputLimit
	}
	return n, f.err
}

// Flush masks and writes the held partial line. Call it once the stream has
// ended cleanly and before the capture is closed; after a follower error, call
// Discard instead. The line is retained even if delivery has already stopped,
// because it was observed before the stop.
func (f *SecretFilter) Flush() error {
	if f.err == nil && !f.omitting && len(f.line) > 0 {
		_, f.err = f.next.writeHeld(f.mask(f.line), f.observedAt)
	}
	f.line = nil
	return f.err
}

// Discard drops the held partial line instead of writing it. Call it when the
// stream ended with an error or was stopped: the line may then be cut inside a
// credential that no rule can recognize, such as a token shorter than its
// rule's minimum. A dropped line marks the output truncated.
func (f *SecretFilter) Discard() {
	if len(f.line) > 0 {
		f.next.capture.markTruncated()
	}
	f.line = nil
}

// endLine forwards the complete held line, or only its terminator when the
// rest of it was omitted.
func (f *SecretFilter) endLine() {
	if f.omitting {
		f.trackKey(f.line)
		f.omitting = false
		_, ending := splitLineEnd(f.line)
		_, f.err = f.next.writeAt(ending, f.observedAt)
	} else {
		_, f.err = f.next.writeAt(f.mask(f.line), f.observedAt)
	}
	f.line = f.line[:0]
}

// omitLine replaces an over-long line with one notice and discards its held
// bytes. Private key markers in discarded bytes still count, so a key block
// opened there stays masked on later lines; the kept tail lets a marker that
// spans two discarded parts be found.
func (f *SecretFilter) omitLine() {
	if !f.omitting {
		f.omitting = true
		f.next.capture.markTruncated()
		_, f.err = f.next.writeAt([]byte(omittedLine), f.observedAt)
	}
	f.trackKey(f.line)
	tail := f.line[len(f.line)-(maxKeyMarkerBytes-1):]
	f.line = f.line[:copy(f.line, tail)]
}

// mask returns a new slice; line stays owned by the filter. Known values and
// rules are both matched against the original line, so masking a short known
// value cannot destroy the context that a rule needs.
func (f *SecretFilter) mask(line []byte) []byte {
	body, ending := splitLineEnd(line)
	covered := make([]bool, len(body))
	if f.inKey {
		end := len(body)
		if match := privateKeyEnd.FindIndex(body); match != nil {
			end = match[1]
		}
		cover(covered, 0, end)
	}
	f.trackKey(body)
	for _, secret := range f.secrets {
		coverKnown(body, secret, covered)
	}
	coverRules(body, covered)
	return append(maskCovered(body, covered), ending...)
}

// trackKey updates whether a private key block is open after output: the last
// marker decides.
func (f *SecretFilter) trackKey(output []byte) {
	begin, end := lastIndex(privateKeyBegin, output), lastIndex(privateKeyEnd, output)
	if begin != end { // Both are -1 when output holds no marker.
		f.inKey = begin > end
	}
}

func lastIndex(pattern *regexp.Regexp, output []byte) int {
	matches := pattern.FindAllIndex(output, -1)
	if len(matches) == 0 {
		return -1
	}
	return matches[len(matches)-1][0]
}

// coverKnown marks every occurrence of secret, including overlapping ones.
func coverKnown(output, secret []byte, covered []bool) {
	for from, marked := 0, 0; ; {
		index := bytes.Index(output[from:], secret)
		if index < 0 {
			return
		}
		start := from + index
		cover(covered, max(start, marked), start+len(secret))
		from, marked = start+1, start+len(secret)
	}
}

// coverRules marks the credentials the rules recognize. Each rule sees what
// earlier rules matched as mask characters of the same length.
func coverRules(output []byte, covered []bool) {
	remaining := bytes.Clone(output)
	for _, rule := range credentialRules {
		for _, match := range rule.FindAllSubmatchIndex(remaining, -1) {
			cover(covered, match[2], match[3])
			for index := match[2]; index < match[3]; index++ {
				remaining[index] = Mask[0]
			}
		}
	}
}

func cover(covered []bool, start, end int) {
	for index := start; index < end; index++ {
		covered[index] = true
	}
}

// maskCovered returns output with each covered run replaced by one Mask.
func maskCovered(output []byte, covered []bool) []byte {
	masked := make([]byte, 0, len(output)+len(Mask))
	for index, value := range output {
		if !covered[index] {
			masked = append(masked, value)
		} else if index == 0 || !covered[index-1] {
			masked = append(masked, Mask...)
		}
	}
	return masked
}

// URLCredentials returns the credential values embedded in a repository
// location, so a SecretFilter can mask them where no rule recognizes them: the
// decoded value, its canonical escaping, and its spelling in location. Parsing
// normalizes percent escapes, for example %2f to %2F or %41 to A, and a tool
// that echoes the location prints the original spelling. A user name is a
// credential only when there is no password, as with a token passed as the
// user name.
func URLCredentials(location string) []string {
	parsed, err := url.Parse(location)
	if err != nil || parsed.User == nil {
		return nil
	}
	escapedUser, escaped, _ := strings.Cut(parsed.User.String(), ":")
	rawUser, raw, _ := strings.Cut(rawUserinfo(location), ":")
	decoded, _ := parsed.User.Password()
	if decoded == "" {
		decoded, escaped, raw = parsed.User.Username(), escapedUser, rawUser
	}
	if decoded == "" {
		return nil
	}
	values := []string{decoded}
	for _, value := range []string{escaped, raw} {
		if value != "" && !slices.Contains(values, value) {
			values = append(values, value)
		}
	}
	return values
}

// rawUserinfo returns the user information of location as written, delimited
// the way url.Parse delimits it: the authority ends at the first '/', '?', or
// '#', and the user information ends at its last '@'.
func rawUserinfo(location string) string {
	_, authority, found := strings.Cut(location, "://")
	if !found {
		return ""
	}
	if end := strings.IndexAny(authority, "/?#"); end >= 0 {
		authority = authority[:end]
	}
	at := strings.LastIndex(authority, "@")
	if at < 0 {
		return ""
	}
	return authority[:at]
}

func isLineEnd(b byte) bool {
	return b == '\n' || b == '\r'
}

// splitLineEnd separates a trailing line terminator, so masking never removes
// it and line structure survives.
func splitLineEnd(line []byte) (body, ending []byte) {
	if len(line) > 0 && isLineEnd(line[len(line)-1]) {
		return line[:len(line)-1], line[len(line)-1:]
	}
	return line, nil
}

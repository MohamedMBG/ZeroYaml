package joblogs

import (
	"bytes"
	"io"
	"net/url"
	"regexp"
	"strings"
)

// Mask replaces every recognized credential in captured output.
const Mask = "***"

// maxHeldLine bounds the partial line a SecretFilter holds back per stream.
// A line longer than this is split at its last space or tab in the second
// half, or cut at the bound when it has none; a credential cut that way can
// escape masking.
const maxHeldLine = MaxChunkBytes

// minSecretLength ignores known credential values too short to mask without
// also masking ordinary output.
const minSecretLength = 8

// redactionRule masks one kind of credential. The rules match
// control-plane/src/main/java/io/zeroyaml/controlplane/execution/JobLogRedaction.java,
// which applies them again
// to each received chunk before storage; keep both sets identical. Every rule
// matches at least as many bytes as it writes.
type redactionRule struct {
	pattern     *regexp.Regexp
	replacement []byte
}

// Whitespace as both rule sets define it; Go and Java differ on \s.
const ruleSpace = `\t\n\x0B\f\r `

// Order matters: a private key block is masked before any other rule could
// match inside it, and an authorization value before the shorter bearer rule.
var redactionRules = []redactionRule{
	{regexp.MustCompile(`(?s)-----BEGIN [A-Z0-9 ]{0,40}PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]{0,40}PRIVATE KEY-----|\z)`), []byte(Mask)},
	{regexp.MustCompile(`(?i)\b([a-z][a-z0-9+.\-]{0,31}://)[^` + ruleSpace + `/?#@"'<>]{3,}@`), []byte("${1}" + Mask + "@")},
	{regexp.MustCompile(`(?i)(\bauthorization[\t ]{0,8}[:=][\t ]{0,8}(?:(?:bearer|basic|token)[\t ]{1,8})?)[^` + ruleSpace + `"',;]{3,}`), []byte("${1}" + Mask)},
	// RFC 6750 b64token, which covers base64url JSON Web Tokens.
	{regexp.MustCompile(`(?i)(\bbearer[\t ]{1,8})[A-Za-z0-9._~+/\-]{16,}=*`), []byte("${1}" + Mask)},
	{regexp.MustCompile(`\b(?:gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{22,})\b`), []byte(Mask)},
}

var (
	privateKeyBegin = regexp.MustCompile(`-----BEGIN [A-Z0-9 ]{0,40}PRIVATE KEY-----`)
	privateKeyEnd   = regexp.MustCompile(`-----END [A-Z0-9 ]{0,40}PRIVATE KEY-----`)
)

// Redact masks every recognized credential in one piece of output: URL user
// information, HTTP authorization values, bearer tokens, GitHub tokens, and
// PEM private keys, including a key block that is still open at the end.
func Redact(output []byte) []byte {
	for _, rule := range redactionRules {
		output = rule.pattern.ReplaceAll(output, rule.replacement)
	}
	return output
}

// SecretFilter masks credentials in one output stream before its bytes reach
// the capture writer, so they are never sent to the Control Plane.
//
// It holds back the current partial line, up to maxHeldLine bytes, and
// masks each line as a whole, so a credential written in several pieces is
// still recognized. A private key block spans lines: once a line opens one,
// every following line is masked until a line closes it, or until Flush if
// none does. A partial line waits for its terminator, the line bound, or
// Flush, so output without a line ending, such as a prompt, can reach the
// capture writer late. Known credential values, such as the password in the
// repository location, are masked wherever they appear.
//
// A SecretFilter belongs to one stream and is not safe for concurrent use;
// the Docker follower writes each stream from one goroutine.
type SecretFilter struct {
	next    io.Writer
	secrets [][]byte
	line    []byte
	inKey   bool
	err     error
}

// NewSecretFilter returns a filter that writes masked output to next. Known
// values shorter than eight bytes are ignored.
func NewSecretFilter(next io.Writer, secrets []string) *SecretFilter {
	filter := &SecretFilter{next: next, line: make([]byte, 0, maxHeldLine)}
	for _, secret := range secrets {
		if len(secret) >= minSecretLength {
			filter.secrets = append(filter.secrets, []byte(secret))
		}
	}
	return filter
}

// Write always consumes p. Once next has returned an error, such as
// ErrOutputLimit, Write discards later output and returns that error, so the
// follower can stop reading.
func (f *SecretFilter) Write(p []byte) (int, error) {
	n := len(p)
	for len(p) > 0 && f.err == nil {
		segment := p[:min(len(p), maxHeldLine-len(f.line))]
		if end := bytes.IndexAny(segment, "\r\n"); end >= 0 {
			segment = segment[:end+1]
		}
		f.line = append(f.line, segment...)
		p = p[len(segment):]
		complete := isLineEnd(f.line[len(f.line)-1])
		if !complete && len(f.line) < maxHeldLine {
			break
		}
		cut := len(f.line)
		if !complete {
			cut = splitPoint(f.line)
		}
		f.emit(f.line[:cut])
		f.line = append(f.line[:0], f.line[cut:]...)
	}
	return n, f.err
}

// Flush masks and writes the held partial line. Call it once the stream has
// ended and before the capture is closed. When next is a capture writer, the
// line is retained even if delivery has already stopped, because it was
// observed before the stop.
func (f *SecretFilter) Flush() error {
	if len(f.line) > 0 && f.err == nil {
		masked := f.mask(f.line)
		f.line = f.line[:0]
		var err error
		if held, ok := f.next.(heldWriter); ok {
			_, err = held.writeHeld(masked)
		} else {
			_, err = f.next.Write(masked)
		}
		f.err = err
	}
	return f.err
}

func (f *SecretFilter) emit(line []byte) {
	if _, err := f.next.Write(f.mask(line)); err != nil {
		f.err = err
	}
}

// mask returns a new slice; line stays owned by the filter.
func (f *SecretFilter) mask(line []byte) []byte {
	body, ending := splitLineEnd(line)
	if len(body) == 0 {
		// A bare terminator, such as the \n of \r\n, carries nothing to mask.
		return bytes.Clone(line)
	}
	masked := bytes.Clone(body)
	for _, secret := range f.secrets {
		masked = bytes.ReplaceAll(masked, secret, []byte(Mask))
	}
	prefix := []byte(nil)
	if f.inKey {
		end := privateKeyEnd.FindIndex(masked)
		if end == nil {
			return append([]byte(Mask), ending...)
		}
		f.inKey = false
		prefix, masked = []byte(Mask), masked[end[1]:]
	}
	// A key that opens on this line without closing stays open for the next ones.
	if begins := privateKeyBegin.FindAllIndex(masked, -1); len(begins) > 0 {
		f.inKey = privateKeyEnd.FindIndex(masked[begins[len(begins)-1][1]:]) == nil
	}
	return append(append(prefix, Redact(masked)...), ending...)
}

// URLCredentials returns the credential values embedded in a repository
// location, in both decoded and escaped form, so a SecretFilter can mask
// them where no rule recognizes them. A user name is a credential only when
// there is no password, as with a token passed as the user name.
func URLCredentials(location string) []string {
	parsed, err := url.Parse(location)
	if err != nil || parsed.User == nil {
		return nil
	}
	decoded, hasPassword := parsed.User.Password()
	if !hasPassword {
		decoded = parsed.User.Username()
	}
	escaped := parsed.User.String()
	if hasPassword {
		_, escaped, _ = strings.Cut(escaped, ":")
	}
	if escaped == decoded {
		return []string{decoded}
	}
	return []string{decoded, escaped}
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

// splitPoint returns where an over-long line is emitted: after its last space
// or tab in the second half, where a credential cannot continue, or at the
// bound when there is none.
func splitPoint(line []byte) int {
	if index := bytes.LastIndexAny(line[len(line)/2:], " \t"); index >= 0 {
		return len(line)/2 + index + 1
	}
	return len(line)
}

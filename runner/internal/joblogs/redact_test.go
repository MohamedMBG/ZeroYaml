package joblogs

import (
	"bytes"
	"context"
	"errors"
	"math/rand"
	"strings"
	"testing"
	"time"
)

var (
	githubToken      = "ghp_" + strings.Repeat("A1b2C3d4E5", 3) + "f6G7h8"
	fineGrainedToken = "github_pat_" + strings.Repeat("11ABCDEFG0", 3) + "_xyz"
)

// pemBegin and pemEnd build PEM private key markers at run time, so the source
// holds no key block that secret scanning would flag.
func pemBegin(keyType string) string { return "-----BEGIN " + keyType + "PRIVATE KEY-----" }

func pemEnd(keyType string) string { return "-----END " + keyType + "PRIVATE KEY-----" }

// redact applies the credential rules to one piece of output.
func redact(output []byte) []byte {
	covered := make([]bool, len(output))
	coverRules(output, covered)
	return maskCovered(output, covered)
}

// The single-line vectors match control-plane JobLogRedactionTest, which
// tests the Control Plane's copy of the same rules.
func TestRedactMasksEachRecognizedCredential(t *testing.T) {
	vectors := map[string]string{
		"clone https://user:pass1234@github.com/o/r.git\n":                              "clone https://***@github.com/o/r.git\n",
		"https://x-access-token:" + githubToken + "@github.com":                         "https://***@github.com",
		"git+ssh://deploy:secret@host/repo":                                             "git+ssh://***@host/repo",
		"Authorization: Bearer abcdefghijklmnop":                                        "Authorization: ***",
		"authorization=Basic dXNlcjpwYXNz":                                              "authorization=***",
		"curl -H 'Authorization: token " + githubToken + "' https://api.example.com":    "curl -H 'Authorization: ***",
		"> authorization: Negotiate YIIZoQYJ\r\n> accept: */*\r\n":                      "> authorization: ***\r\n> accept: */*\r\n",
		`Proxy-Authorization: Digest username="ci", realm="a b", response="6629fae4"`:   "Proxy-Authorization: ***",
		"Authorization: AWS4-HMAC-SHA256 Credential=AKIA/20261214, Signature=fe5f80":    "Authorization: ***",
		"HTTP_AUTHORIZATION=ApiKey k1 k2":                                               "HTTP_AUTHORIZATION=***",
		`{"Authorization": "Custom abc", "a": 1}`:                                       `{"Authorization": ***`,
		`{\"authorization\":\"Custom abc\"}`:                                            `{\"authorization\":***`,
		"'Authorization' => 'Custom abc'":                                               "'Authorization' => ***",
		"Authorization: raw-secret-without-scheme":                                      "Authorization: ***",
		"using bearer abcdefghijklmnopqrstuvwxyz== now":                                 "using bearer *** now",
		"GITHUB_TOKEN=" + githubToken + "\n":                                            "GITHUB_TOKEN=***\n",
		"token " + fineGrainedToken + " ok":                                             "token *** ok",
		"key:\n" + pemBegin("RSA ") + "\nMIIEow\nIBAAK\n" + pemEnd("RSA ") + "\ndone\n": "key:\n***\ndone\n",
		`{"k":"` + pemBegin("") + `\nMIIE\n` + pemEnd("") + `\n"}`:                      `{"k":"***\n"}`,
		"start\n" + pemBegin("OPENSSH ") + "\nb3BlbnNzaC1rZXk":                          "start\n***",
	}
	for input, want := range vectors {
		if got := string(redact([]byte(input))); got != want {
			t.Errorf("Redact(%q) = %q, want %q", input, got, want)
		}
	}
}

func TestRedactLeavesOrdinaryOutputUnchanged(t *testing.T) {
	for _, output := range []string{
		"git@github.com:org/repo.git",
		"mail dev@example.com about https://example.com/path?q=a@b",
		"https://example.com/@user",
		"https://ab@host",
		"Bearer short",
		"ghp_tooShort",
		"-----BEGIN PUBLIC KEY-----",
		"-----BEGIN CERTIFICATE-----",
		"plain build output: 42 tests passed",
	} {
		if got := string(redact([]byte(output))); got != output {
			t.Errorf("Redact(%q) = %q, want it unchanged", output, got)
		}
	}
}

func TestRedactKeepsOtherBytesIncludingInvalidUTF8(t *testing.T) {
	input := append(append([]byte{0xff, ' '}, githubToken...), ' ', 0xfe, '\n')
	want := []byte{0xff, ' ', '*', '*', '*', ' ', 0xfe, '\n'}
	if got := redact(input); !bytes.Equal(got, want) {
		t.Fatalf("Redact = %q, want %q", got, want)
	}
}

func TestRedactNeverGrowsOutputAndIsIdempotent(t *testing.T) {
	fragments := []string{"https://", "a:b", "abc", "@", "Authorization: ", "Bearer ", "token ",
		githubToken, pemBegin(""), pemEnd(""), "\n", " ", "x"}
	random := rand.New(rand.NewSource(176))
	for attempt := 0; attempt < 5000; attempt++ {
		var text strings.Builder
		for index := random.Intn(12); index >= 0; index-- {
			text.WriteString(fragments[random.Intn(len(fragments))])
		}
		masked := redact([]byte(text.String()))
		if len(masked) > text.Len() {
			t.Fatalf("Redact grew %q to %q", text.String(), masked)
		}
		if again := redact(masked); !bytes.Equal(again, masked) {
			t.Fatalf("Redact is not idempotent for %q: %q then %q", text.String(), masked, again)
		}
	}
}

// filtered is a SecretFilter that writes stdout of a real capture.
type filtered struct {
	*SecretFilter
	capture *Capture
	sink    *recordingSink
}

func newFiltered(secrets ...string) filtered {
	sink := &recordingSink{}
	capture := NewCapture(context.Background(), "job-1", sink)
	return filtered{NewSecretFilter(capture.Writer(Stdout), secrets), capture, sink}
}

// forwarded returns what the filter has passed on so far, sent or pending.
func (f filtered) forwarded() string {
	var output []byte
	for _, record := range f.sink.records {
		output = append(output, record.Content...)
	}
	return string(append(output, f.capture.pending[Stdout-1].content...))
}

// finish flushes the filter, closes the capture, and returns the final marker.
func (f filtered) finish(t *testing.T) Record {
	t.Helper()
	if err := f.Flush(); err != nil && !errors.Is(err, ErrOutputLimit) {
		t.Fatal(err)
	}
	if err := f.capture.Close(context.Background(), false); err != nil {
		t.Fatal(err)
	}
	return f.sink.records[len(f.sink.records)-1]
}

func writeAll(t *testing.T, filter *SecretFilter, pieces ...string) {
	t.Helper()
	for _, piece := range pieces {
		if n, err := filter.Write([]byte(piece)); err != nil || n != len(piece) {
			t.Fatalf("Write(%q) = %d, %v", piece, n, err)
		}
	}
}

func TestSecretFilterMasksACredentialWrittenInPieces(t *testing.T) {
	filter := newFiltered()
	half := len(githubToken) / 2
	writeAll(t, filter.SecretFilter, "export TOKEN=", githubToken[:half], githubToken[half:], "\nnext")
	if got := filter.forwarded(); got != "export TOKEN=***\n" {
		t.Fatalf("forwarded %q before flush", got)
	}
	if final := filter.finish(t); final.Truncated || final.Incomplete {
		t.Fatalf("final marker = %+v", final)
	}
	if got := filter.forwarded(); got != "export TOKEN=***\nnext" {
		t.Fatalf("forwarded %q after flush", got)
	}
}

func TestSecretFilterHoldsAPartialLineUntilItEndsOrIsFlushed(t *testing.T) {
	filter := newFiltered()
	writeAll(t, filter.SecretFilter, "Password: ")
	if got := filter.forwarded(); got != "" {
		t.Fatalf("partial line forwarded early: %q", got)
	}
	writeAll(t, filter.SecretFilter, "progress 50%\rprogress 100%\r\n")
	filter.finish(t)
	if got := filter.forwarded(); got != "Password: progress 50%\rprogress 100%\r\n" {
		t.Fatalf("forwarded %q", got)
	}
}

func TestSecretFilterMasksEveryLineOfAPrivateKeyBlock(t *testing.T) {
	filter := newFiltered()
	writeAll(t, filter.SecretFilter, "before\n", pemBegin("RSA ")+"\r\n", "MIIEow\n", "IBAAK\n",
		pemEnd("RSA ")+" tail "+githubToken+"\n", "after\n")
	want := "before\n***\r\n***\n***\n*** tail ***\nafter\n"
	if got := filter.forwarded(); got != want {
		t.Fatalf("forwarded %q, want %q", got, want)
	}
}

func TestSecretFilterMasksAnUnclosedPrivateKeyUntilFlush(t *testing.T) {
	filter := newFiltered()
	writeAll(t, filter.SecretFilter, "key: "+pemBegin("")+"\n", "MIIE\n", "b3Bl")
	filter.finish(t)
	if got := filter.forwarded(); got != "key: ***\n***\n***" {
		t.Fatalf("forwarded %q", got)
	}
}

func TestSecretFilterMasksKnownValuesOfAnyLength(t *testing.T) {
	for name, test := range map[string]struct {
		secrets     []string
		input, want string
	}{
		"long and short":    {[]string{"s3cr3t-value", "short"}, "echo s3cr3t-value and short\n", "echo *** and ***\n"},
		"single byte":       {[]string{"7"}, "pin=7 port=8\n", "pin=*** port=8\n"},
		"empty":             {[]string{""}, "unchanged\n", "unchanged\n"},
		"self-overlapping":  {[]string{"aba"}, "x ababa y\n", "x *** y\n"},
		"nested values":     {[]string{"ab", "xaby"}, "xaby ab\n", "*** ***\n"},
		"across lines":      {[]string{"one\ntwo"}, "one\ntwo\nthree\n", "***\n***\nthree\n"},
		"crosses URL rule":  {[]string{"p@ss/word"}, "https://ci:p@ss/word@host/r\n", "https://***@host/r\n"},
		"breaks rule words": {[]string{"a"}, "Authorization: Negotiate YIIZ\nbear\n", "Authoriz***tion: ***\nbe***r\n"},
		"breaks key marker": {[]string{"E"}, pemBegin("") + "\nMIIB\n" + pemEnd("") + "\nok\n", "***\n***\n***\nok\n"},
	} {
		t.Run(name, func(t *testing.T) {
			filter := newFiltered(test.secrets...)
			writeAll(t, filter.SecretFilter, test.input)
			if got := filter.forwarded(); got != test.want {
				t.Fatalf("forwarded %q, want %q", got, test.want)
			}
		})
	}
}

func TestSecretFilterMasksCredentialsAnywhereInALongLine(t *testing.T) {
	// The credentials sit on and around the 4096-byte chunk boundary and after
	// more than half of the line bound, with and without nearby whitespace.
	for _, padding := range []string{"x", "word "} {
		for _, length := range []int{MaxChunkBytes - 10, MaxChunkBytes, MaxLineBytes - 200} {
			prefix := strings.Repeat(padding, length/len(padding)) + " "
			filter := newFiltered()
			writeAll(t, filter.SecretFilter, prefix+"https://ci:"+strings.Repeat("p", 60)+"@host\n",
				prefix, "Authorization: Digest username=\"ci\", ", "response=\"6629fae4\"\n")
			if final := filter.finish(t); final.Truncated {
				t.Fatalf("final marker = %+v", final)
			}
			if got, want := filter.forwarded(), prefix+"https://***@host\n"+prefix+"Authorization: ***\n"; got != want {
				t.Fatalf("padding %q, length %d: forwarded %d bytes, want %d", padding, length, len(got), len(want))
			}
		}
	}
}

func TestSecretFilterOmitsALineTooLongToMaskSafely(t *testing.T) {
	filter := newFiltered()
	// A cut at any bound would separate the token from its context.
	secret := strings.Repeat("s", MaxLineBytes*2)
	writeAll(t, filter.SecretFilter, "before\n", "Authorization: Negotiate "+secret, secret[:10]+"\r\n", "after\n")
	if got, want := filter.forwarded(), "before\n"+omittedLine+"\r\nafter\n"; got != want {
		t.Fatalf("forwarded %d bytes %.80q, want %q", len(got), got, want)
	}
	if final := filter.finish(t); !final.Truncated || final.Incomplete {
		t.Fatalf("final marker = %+v", final)
	}
}

func TestSecretFilterOmitsAnUnterminatedOverlongLineOnce(t *testing.T) {
	filter := newFiltered()
	writeAll(t, filter.SecretFilter, strings.Repeat("x", MaxLineBytes*3+5))
	filter.finish(t)
	if got := filter.forwarded(); got != omittedLine {
		t.Fatalf("forwarded %.80q", got)
	}
}

func TestSecretFilterTracksPrivateKeysThroughAnOmittedLine(t *testing.T) {
	marker := pemBegin("RSA ")
	// The marker is complete, or split at every position by the line bound.
	for split := 0; split <= len(marker); split++ {
		filter := newFiltered()
		writeAll(t, filter.SecretFilter, strings.Repeat("x", MaxLineBytes-split)+marker+strings.Repeat("y", MaxLineBytes)+"\n",
			"MIIEow\n", pemEnd("RSA ")+"\n", "after\n")
		if got, want := filter.forwarded(), omittedLine+"\n***\n***\nafter\n"; got != want {
			t.Fatalf("split %d: forwarded %.120q, want %q", split, got, want)
		}
	}
}

func TestSecretFilterKeepsTheTimeALineWasFirstObserved(t *testing.T) {
	start := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	for name, ending := range map[string]string{"terminated": "\n", "flushed": ""} {
		t.Run(name, func(t *testing.T) {
			filter := newFiltered()
			now := start
			filter.capture.now = func() time.Time { return now }
			writeAll(t, filter.SecretFilter, "compiling")
			now = start.Add(3 * time.Minute)
			writeAll(t, filter.SecretFilter, "... done"+ending)
			now = start.Add(5 * time.Minute)
			filter.finish(t)
			if len(filter.sink.records) != 2 || !filter.sink.records[0].ObservedAt.Equal(start) {
				t.Fatalf("records = %+v", filter.sink.records)
			}
		})
	}
}

func TestSecretFilterKeepsObservationTimeAfterDeliveryStopped(t *testing.T) {
	start := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	filter := newFiltered()
	now := start
	filter.capture.now = func() time.Time { return now }
	writeAll(t, filter.SecretFilter, "waiting")
	now = start.Add(time.Minute)
	filter.capture.StopDelivery()
	filter.finish(t)
	if len(filter.sink.records) != 2 || !filter.sink.records[0].ObservedAt.Equal(start) {
		t.Fatalf("records = %+v", filter.sink.records)
	}
}

func TestHeldLinesDoNotAgeTheirChunkEarly(t *testing.T) {
	filter := newFiltered()
	now := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	filter.capture.now = func() time.Time { return now }
	writeAll(t, filter.SecretFilter, "slow")
	now = now.Add(2 * maxPendingAge)
	// The chunk starts waiting only now, so the next line must still join it.
	writeAll(t, filter.SecretFilter, " line\n", "next\n")
	if len(filter.sink.records) != 0 {
		t.Fatalf("chunk was sent early: %+v", filter.sink.records)
	}
}

func TestSecretFilterSharesTheRawBudgetAcrossStreams(t *testing.T) {
	sink := &recordingSink{}
	capture := NewCapture(context.Background(), "job-1", sink)
	stdout := NewSecretFilter(capture.Writer(Stdout), nil)
	stderr := NewSecretFilter(capture.Writer(Stderr), nil)
	// Masking shrinks every line, so the delivered budget is never reached.
	line := "Authorization: Custom " + strings.Repeat("s", 1001) + "\n"
	writeAll(t, stderr, "https://ci:cut-pass")
	raw := len("https://ci:cut-pass")
	for ; raw+len(line) <= MaxRawBytes; raw += len(line) {
		writeAll(t, stdout, line)
	}
	if n, err := stdout.Write([]byte(line)); n != len(line) || !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("write beyond the raw budget = %d, %v", n, err)
	}
	if _, err := stderr.Write([]byte("word@host\n")); !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("other stream's write beyond the raw budget: %v", err)
	}
	if err := errors.Join(stdout.Flush(), stderr.Flush()); !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("Flush = %v", err)
	}
	if err := capture.Close(context.Background(), false); err != nil {
		t.Fatal(err)
	}
	var delivered []byte
	for _, record := range sink.records {
		delivered = append(delivered, record.Content...)
	}
	want := strings.Repeat("Authorization: ***\n", (raw-len("https://ci:cut-pass"))/len(line))
	if string(delivered) != want {
		t.Fatalf("delivered %d bytes, want %d without the cut lines", len(delivered), len(want))
	}
	if final := sink.records[len(sink.records)-1]; !final.Truncated || final.Incomplete {
		t.Fatalf("final marker = %+v", final)
	}
}

func TestSecretFilterDropsTheOtherStreamsCutLineOnceTheBudgetIsSpent(t *testing.T) {
	sink := &recordingSink{}
	capture := NewCapture(context.Background(), "job-1", sink)
	stderr := NewSecretFilter(capture.Writer(Stderr), nil)
	// The follower stops at the limit, so the rest of this line is never read.
	writeAll(t, stderr, "clone https://ci:half-a-pass")
	capture.Writer(Stdout).Write(make([]byte, MaxOutputBytes+1))
	if err := stderr.Flush(); !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("Flush = %v", err)
	}
	if got := capture.pending[Stderr-1].content; len(got) != 0 {
		t.Fatalf("cut line retained: %q", got)
	}
}

func TestSecretFilterAcceptsExactlyTheRawBudget(t *testing.T) {
	filter := newFiltered()
	writeAll(t, filter.SecretFilter, strings.Repeat(strings.Repeat("x", 1023)+"\n", MaxRawBytes/1024))
	if final := filter.finish(t); final.Truncated || final.Incomplete {
		t.Fatalf("final marker = %+v", final)
	}
	if got := len(filter.forwarded()); got != MaxOutputBytes {
		t.Fatalf("forwarded %d bytes", got)
	}
}

func TestDeliveredBudgetStillBoundsOutputThatMaskingGrows(t *testing.T) {
	filter := newFiltered("a")
	input := strings.Repeat("a b\n", MaxRawBytes/4)
	if _, err := filter.Write([]byte(input)); !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("Write = %v", err)
	}
	if final := filter.finish(t); !final.Truncated {
		t.Fatalf("final marker = %+v", final)
	}
	if got := len(filter.forwarded()); got != MaxOutputBytes {
		t.Fatalf("forwarded %d bytes", got)
	}
}

func TestSecretFilterStopsForwardingAfterTheCaptureLimit(t *testing.T) {
	filter := newFiltered()
	filter.capture.bytes = MaxOutputBytes - len("one\n")
	if n, err := filter.Write([]byte("one\ntwo\n")); n != 8 || !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("Write = %d, %v", n, err)
	}
	if n, err := filter.Write([]byte("three\n")); n != 6 || !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("later Write = %d, %v", n, err)
	}
	if err := filter.Flush(); !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("Flush = %v", err)
	}
	if got := filter.forwarded(); got != "one\n" {
		t.Fatalf("forwarded %q after the limit", got)
	}
}

func TestSecretFilterRetainsAHeldLineAfterDeliveryStopped(t *testing.T) {
	sink := &recordingSink{}
	capture := NewCapture(context.Background(), "job-1", sink)
	stderr := NewSecretFilter(capture.Writer(Stderr), nil)
	writeAll(t, stderr, "fatal: token "+githubToken)
	// Delivery stops while the stream ends cleanly, so later writes are drained
	// but the held line, observed before the stop, is kept.
	capture.StopDelivery()
	if err := stderr.Flush(); err != nil {
		t.Fatal(err)
	}
	if err := capture.Close(context.Background(), true); err != nil {
		t.Fatal(err)
	}
	if len(sink.records) != 2 || sink.records[0].Stream != Stderr || string(sink.records[0].Content) != "fatal: token ***" {
		t.Fatalf("records = %+v", sink.records)
	}
	if final := sink.records[1]; !final.EndOfOutput || !final.Incomplete || final.Truncated {
		t.Fatalf("final marker = %+v", final)
	}
}

func TestSecretFilterDiscardDropsACutLineAndMarksTruncation(t *testing.T) {
	filter := newFiltered()
	// A follower error cut the token below its rule's minimum length, so
	// masking could no longer recognize it.
	writeAll(t, filter.SecretFilter, "complete\n", "token "+githubToken[:20])
	filter.Discard()
	final := filter.finish(t)
	if got := filter.forwarded(); got != "complete\n" {
		t.Fatalf("forwarded %q", got)
	}
	if !final.EndOfOutput || !final.Truncated {
		t.Fatalf("final marker = %+v", final)
	}
}

func TestSecretFilterDiscardWithoutAHeldLineKeepsOutputWhole(t *testing.T) {
	filter := newFiltered()
	writeAll(t, filter.SecretFilter, "complete\n")
	filter.Discard()
	if final := filter.finish(t); final.Truncated {
		t.Fatalf("final marker = %+v", final)
	}
}

func TestURLCredentials(t *testing.T) {
	cases := map[string][]string{
		"https://github.com/org/repo.git":                       nil,
		"https://x-access-token:" + githubToken + "@github.com": {githubToken},
		"https://" + githubToken + "@github.com/org/repo.git":   {githubToken},
		"https://ci:p%40ss%2Fword@example.test/repo.git":        {"p@ss/word", "p%40ss%2Fword"},
		// Parsing normalizes these escapes; the spelling in the location is kept too.
		"https://ci:p%40ss%2fword@example.test/repo.git":       {"p@ss/word", "p%40ss%2Fword", "p%40ss%2fword"},
		"https://ci:p%41ss@example.test/repo.git":              {"pAss", "p%41ss"},
		"https://tok%2den@example.test/repo.git":               {"tok-en", "tok%2den"},
		"https://ci:pw@example.test/repo.git":                  {"pw"},
		"https://" + githubToken + ":@github.com/org/repo.git": {githubToken},
		"https://:pw@example.test/repo.git":                    {"pw"},
		"https://@example.test/repo.git":                       nil,
		"file:///srv/repo":                                     nil,
		"://not a url":                                         nil,
	}
	for location, want := range cases {
		got := URLCredentials(location)
		if strings.Join(got, "|") != strings.Join(want, "|") {
			t.Errorf("URLCredentials(%q) = %q, want %q", location, got, want)
		}
	}
}

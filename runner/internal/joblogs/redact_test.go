package joblogs

import (
	"bytes"
	"context"
	"errors"
	"math/rand"
	"strings"
	"testing"
)

var (
	githubToken      = "ghp_" + strings.Repeat("A1b2C3d4E5", 3) + "f6G7h8"
	fineGrainedToken = "github_pat_" + strings.Repeat("11ABCDEFG0", 3) + "_xyz"
)

// pemBegin and pemEnd build PEM private key markers at run time, so the source
// holds no key block that secret scanning would flag.
func pemBegin(keyType string) string { return "-----BEGIN " + keyType + "PRIVATE KEY-----" }

func pemEnd(keyType string) string { return "-----END " + keyType + "PRIVATE KEY-----" }

// The single-line vectors match control-plane JobLogRedactionTest, which
// tests the Control Plane's copy of the same rules.
func TestRedactMasksEachRecognizedCredential(t *testing.T) {
	vectors := map[string]string{
		"clone https://user:pass1234@github.com/o/r.git\n":                              "clone https://***@github.com/o/r.git\n",
		"https://x-access-token:" + githubToken + "@github.com":                         "https://***@github.com",
		"git+ssh://deploy:secret@host/repo":                                             "git+ssh://***@host/repo",
		"Authorization: Bearer abcdefghijklmnop":                                        "Authorization: Bearer ***",
		"authorization=Basic dXNlcjpwYXNz":                                              "authorization=Basic ***",
		"curl -H 'Authorization: token " + githubToken + "'":                            "curl -H 'Authorization: token ***'",
		"using bearer abcdefghijklmnopqrstuvwxyz== now":                                 "using bearer *** now",
		"GITHUB_TOKEN=" + githubToken + "\n":                                            "GITHUB_TOKEN=***\n",
		"token " + fineGrainedToken + " ok":                                             "token *** ok",
		"key:\n" + pemBegin("RSA ") + "\nMIIEow\nIBAAK\n" + pemEnd("RSA ") + "\ndone\n": "key:\n***\ndone\n",
		`{"k":"` + pemBegin("") + `\nMIIE\n` + pemEnd("") + `\n"}`:                      `{"k":"***\n"}`,
		"start\n" + pemBegin("OPENSSH ") + "\nb3BlbnNzaC1rZXk":                          "start\n***",
	}
	for input, want := range vectors {
		if got := string(Redact([]byte(input))); got != want {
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
		if got := string(Redact([]byte(output))); got != output {
			t.Errorf("Redact(%q) = %q, want it unchanged", output, got)
		}
	}
}

func TestRedactKeepsOtherBytesIncludingInvalidUTF8(t *testing.T) {
	input := append(append([]byte{0xff, ' '}, githubToken...), ' ', 0xfe, '\n')
	want := []byte{0xff, ' ', '*', '*', '*', ' ', 0xfe, '\n'}
	if got := Redact(input); !bytes.Equal(got, want) {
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
		masked := Redact([]byte(text.String()))
		if len(masked) > text.Len() {
			t.Fatalf("Redact grew %q to %q", text.String(), masked)
		}
		if again := Redact(masked); !bytes.Equal(again, masked) {
			t.Fatalf("Redact is not idempotent for %q: %q then %q", text.String(), masked, again)
		}
	}
}

// filterOutput collects what a SecretFilter forwards, one Write per call.
type filterOutput struct {
	writes [][]byte
	err    error
}

func (o *filterOutput) Write(p []byte) (int, error) {
	o.writes = append(o.writes, bytes.Clone(p))
	return len(p), o.err
}

func (o *filterOutput) String() string {
	return string(bytes.Join(o.writes, nil))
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
	output := &filterOutput{}
	filter := NewSecretFilter(output, nil)
	half := len(githubToken) / 2
	writeAll(t, filter, "export TOKEN=", githubToken[:half], githubToken[half:], "\nnext")
	if got := output.String(); got != "export TOKEN=***\n" {
		t.Fatalf("forwarded %q before flush", got)
	}
	if err := filter.Flush(); err != nil {
		t.Fatal(err)
	}
	if got := output.String(); got != "export TOKEN=***\nnext" {
		t.Fatalf("forwarded %q after flush", got)
	}
}

func TestSecretFilterHoldsAPartialLineUntilItEndsOrIsFlushed(t *testing.T) {
	output := &filterOutput{}
	filter := NewSecretFilter(output, nil)
	writeAll(t, filter, "Password: ")
	if len(output.writes) != 0 {
		t.Fatalf("partial line forwarded early: %q", output.String())
	}
	writeAll(t, filter, "progress 50%\rprogress 100%\r\n")
	if got := output.String(); got != "Password: progress 50%\rprogress 100%\r\n" {
		t.Fatalf("forwarded %q", got)
	}
	if err := filter.Flush(); err != nil || len(output.writes) != 3 {
		t.Fatalf("Flush with nothing held: %v, %d writes", err, len(output.writes))
	}
}

func TestSecretFilterMasksEveryLineOfAPrivateKeyBlock(t *testing.T) {
	output := &filterOutput{}
	filter := NewSecretFilter(output, nil)
	writeAll(t, filter, "before\n", pemBegin("RSA ")+"\r\n", "MIIEow\n", "IBAAK\n",
		pemEnd("RSA ")+" tail "+githubToken+"\n", "after\n")
	want := "before\n***\r\n***\n***\n*** tail ***\nafter\n"
	if got := output.String(); got != want {
		t.Fatalf("forwarded %q, want %q", got, want)
	}
}

func TestSecretFilterMasksAnUnclosedPrivateKeyUntilFlush(t *testing.T) {
	output := &filterOutput{}
	filter := NewSecretFilter(output, nil)
	writeAll(t, filter, "key: "+pemBegin("")+"\n", "MIIE\n", "b3Bl")
	if err := filter.Flush(); err != nil {
		t.Fatal(err)
	}
	if got := output.String(); got != "key: ***\n***\n***" {
		t.Fatalf("forwarded %q", got)
	}
}

func TestSecretFilterMasksKnownValuesWhereNoRuleApplies(t *testing.T) {
	output := &filterOutput{}
	filter := NewSecretFilter(output, []string{"s3cr3t-value", "short"})
	writeAll(t, filter, "echo s3cr3t-value and short\n")
	if got := output.String(); got != "echo *** and short\n" {
		t.Fatalf("forwarded %q", got)
	}
}

func TestSecretFilterSplitsOverlongLinesAtWhitespace(t *testing.T) {
	output := &filterOutput{}
	filter := NewSecretFilter(output, nil)
	words := strings.Repeat("word ", maxHeldLine/5+10)
	line := words + githubToken + "\n"
	writeAll(t, filter, line)
	for _, write := range output.writes {
		if len(write) > maxHeldLine {
			t.Fatalf("forwarded %d bytes at once", len(write))
		}
	}
	if got := output.String(); got != words+"***\n" {
		t.Fatalf("forwarded %d bytes, want the words and a masked token", len(got))
	}

	output.writes = nil
	unbroken := strings.Repeat("x", maxHeldLine+10)
	writeAll(t, filter, unbroken)
	if err := filter.Flush(); err != nil {
		t.Fatal(err)
	}
	if len(output.writes) != 2 || len(output.writes[0]) != maxHeldLine || output.String() != unbroken {
		t.Fatalf("unbroken line forwarded as %d writes", len(output.writes))
	}
}

func TestSecretFilterStopsForwardingAfterTheCaptureLimit(t *testing.T) {
	output := &filterOutput{err: ErrOutputLimit}
	filter := NewSecretFilter(output, nil)
	if n, err := filter.Write([]byte("one\ntwo\n")); n != 8 || !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("Write = %d, %v", n, err)
	}
	if n, err := filter.Write([]byte("three\n")); n != 6 || !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("later Write = %d, %v", n, err)
	}
	if err := filter.Flush(); !errors.Is(err, ErrOutputLimit) {
		t.Fatalf("Flush = %v", err)
	}
	if got := output.String(); got != "one\n" {
		t.Fatalf("forwarded %q after the limit", got)
	}
}

func TestSecretFilterRetainsAHeldLineAfterDeliveryStopped(t *testing.T) {
	sink := &recordingSink{}
	capture := NewCapture(context.Background(), "job-1", sink)
	stderr := NewSecretFilter(capture.Writer(Stderr), nil)
	writeAll(t, stderr, "fatal: token "+githubToken)
	// The run is cancelled before the stream ends, so later writes are drained.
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

func TestURLCredentials(t *testing.T) {
	cases := map[string][]string{
		"https://github.com/org/repo.git":                       nil,
		"https://x-access-token:" + githubToken + "@github.com": {githubToken},
		"https://" + githubToken + "@github.com/org/repo.git":   {githubToken},
		"https://ci:p%40ss%2Fword@example.test/repo.git":        {"p@ss/word", "p%40ss%2Fword"},
		"file:///srv/repo": nil,
		"://not a url":     nil,
	}
	for location, want := range cases {
		got := URLCredentials(location)
		if strings.Join(got, "|") != strings.Join(want, "|") {
			t.Errorf("URLCredentials(%q) = %q, want %q", location, got, want)
		}
	}
}

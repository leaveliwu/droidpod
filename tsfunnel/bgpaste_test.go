package main

import (
	"bytes"
	"encoding/binary"
	"strings"
	"testing"
	"time"
)

func TestPasteTextChunksReassemble(t *testing.T) {
	// Reassembly must be byte-identical: the paste path never inserts
	// spaces between scripts and never folds fullwidth punctuation, so
	// either showing up in a sent message is the app, not us.
	for _, text := range []string{
		"厌学症患者hello",
		"hello world",
		"你好world，这是test！真的吗？是的；好：行、嗯。",
		"，。！？；：",
		strings.Repeat("中文abc，。", 60),
		strings.Repeat("x", 500),
	} {
		chunks := pasteTextChunks(text)
		if strings.Join(chunks, "") != text {
			t.Fatalf("chunks of %q do not reassemble: %q", text, chunks)
		}
	}
	if pasteTextChunks("") != nil {
		t.Fatal("empty text should give no chunks")
	}
}

func TestPasteTextChunksSizes(t *testing.T) {
	// Short text: one paste, no race at all.
	if chunks := pasteTextChunks("hello"); len(chunks) != 1 || chunks[0] != "hello" {
		t.Fatalf("short text chunks = %q, want single", chunks)
	}
	// "hello world" used to chunk as h|el|l|o wo|rld (five clipboard
	// overwrites, two 1-rune chunks) and lost the e. Now at most three
	// chunks and none of them a single cluster.
	chunks := pasteTextChunks("hello world")
	if len(chunks) > 3 {
		t.Fatalf("hello world chunks = %q, want <= 3", chunks)
	}
	for _, c := range chunks {
		if n := len(graphemeClusters(c)); n < 3 {
			t.Fatalf("chunk %q has %d clusters, want >= 3", c, n)
		}
		if strings.HasSuffix(c, " ") && c != chunks[len(chunks)-1] {
			t.Fatalf("chunk %q ends with a space", c)
		}
	}
	// Long text grows chunks so the paste count stays bounded.
	long := pasteTextChunks(strings.Repeat("中文abc，。", 60)) // 480 clusters
	if len(long) > 70 {
		t.Fatalf("480 clusters gave %d chunks, want <= 70", len(long))
	}
	for _, c := range long {
		if n := len(graphemeClusters(c)); n > 17 {
			t.Fatalf("long chunk %q has %d clusters", c, n)
		}
	}
	// Deterministic: same text, same chunks.
	a, b := pasteTextChunks("厌学症患者hello world你好"), pasteTextChunks("厌学症患者hello world你好")
	if strings.Join(a, "|") != strings.Join(b, "|") {
		t.Fatalf("chunking not deterministic: %q vs %q", a, b)
	}
}

func TestGraphemeClusters(t *testing.T) {
	for _, tc := range []struct {
		text string
		want int
	}{
		{"hello", 5},
		{"é", 1},        // combining acute
		{"कि", 1},        // Devanagari spacing mark
		{"👨‍👩‍👧‍👦", 1},   // ZWJ family
		{"👍🏽", 1},        // skin-tone modifier
		{"🇨🇳", 1},        // flag pair
		{"🇨🇳🇯🇵", 2},      // two flags
		{"1️⃣", 1},       // keycap
		{"🏴󠁧󠁢󠁥󠁮󠁧󠁿", 1},   // subdivision flag (tags)
		{"각", 1},       // Hangul jamo L+V+T
		{"a\r\nb", 3},    // CRLF stays together
		{"你好，world！", 9}, // fullwidth punct is its own cluster
	} {
		if got := graphemeClusters(tc.text); len(got) != tc.want {
			t.Errorf("graphemeClusters(%q) = %q (%d), want %d", tc.text, got, len(got), tc.want)
		}
	}
	// No chunk boundary may fall inside a cluster, however the sizes land.
	text := strings.Repeat("a👨‍👩‍👧‍👦é🇨🇳👍🏽", 10)
	for _, c := range pasteTextChunks(text) {
		for _, frag := range []string{"‍", "́"} {
			if strings.HasPrefix(c, frag) {
				t.Fatalf("chunk %q starts mid-cluster", c)
			}
		}
	}
}

func TestPasteDelayAfter(t *testing.T) {
	for i := 0; i < 20; i++ {
		d := pasteDelayAfter("你好world", i)
		if d < pasteChunkFloor {
			t.Fatalf("delay %v below floor %v", d, pasteChunkFloor)
		}
		if d > 800*time.Millisecond {
			t.Fatalf("delay %v unreasonably long", d)
		}
	}
	// The first chunk gets extra room (cold editor, selection replace).
	if pasteDelayAfter("hello", 0) <= pasteDelayAfter("hello", 1) {
		t.Fatal("first chunk delay should exceed later chunks")
	}
	// Floors that fork.6 violated (its gaps were 87-198ms).
	if pasteChunkFloor < 200*time.Millisecond || pasteSelectSettle < 200*time.Millisecond {
		t.Fatal("paste pacing floors regressed")
	}
}

func TestSetClipboardMsg(t *testing.T) {
	msg := setClipboardMsg(7, "厌学", false)
	if msg[0] != ctrlSetClipboard || msg[9] != 0 {
		t.Fatalf("bad header (paste flag must be off, Ctrl+V is separate): %v", msg[:14])
	}
	if seq := binary.BigEndian.Uint64(msg[1:9]); seq != 7 {
		t.Fatalf("seq=%d", seq)
	}
	if n := binary.BigEndian.Uint32(msg[10:14]); int(n) != len("厌学") {
		t.Fatalf("len=%d", n)
	}
	if !bytes.Equal(msg[14:], []byte("厌学")) {
		t.Fatalf("payload %q", msg[14:])
	}
	if msg := setClipboardMsg(1, "x", true); msg[9] != 1 {
		t.Fatalf("paste flag not set: %v", msg[:14])
	}
}

func TestInjectKeycodeMsg(t *testing.T) {
	msg := injectKeycodeMsg(0, keycodeV, metaCtrlOn)
	if msg[0] != ctrlInjectKeycode || msg[1] != 0 {
		t.Fatalf("bad header: %v", msg)
	}
	if k := binary.BigEndian.Uint32(msg[2:6]); k != keycodeV {
		t.Fatalf("keycode=%d, want KEYCODE_V=%d", k, keycodeV)
	}
	if m := binary.BigEndian.Uint32(msg[10:14]); m != metaCtrlOn {
		t.Fatalf("meta=%d", m)
	}
}

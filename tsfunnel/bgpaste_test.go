package main

import (
	"bytes"
	"encoding/binary"
	"strings"
	"testing"
)

func TestPasteTextChunks(t *testing.T) {
	chunks := pasteTextChunks("厌学症患者hello")
	if strings.Join(chunks, "") != "厌学症患者hello" {
		t.Fatalf("chunks do not reassemble: %q", chunks)
	}
	for _, c := range chunks {
		if n := len([]rune(c)); n < 1 || n > 4 {
			t.Fatalf("chunk %q has %d runes", c, n)
		}
	}
	if pasteTextChunks("") != nil {
		t.Fatal("empty text should give no chunks")
	}
}

func TestSetClipboardMsg(t *testing.T) {
	msg := setClipboardMsg(7, "厌学")
	if msg[0] != ctrlSetClipboard || msg[9] != 1 {
		t.Fatalf("bad header: %v", msg[:14])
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
}

func TestInjectKeycodeMsg(t *testing.T) {
	msg := injectKeycodeMsg(0, keycodeA, metaCtrlOn)
	if msg[0] != ctrlInjectKeycode || msg[1] != 0 {
		t.Fatalf("bad header: %v", msg)
	}
	if k := binary.BigEndian.Uint32(msg[2:6]); k != keycodeA {
		t.Fatalf("keycode=%d", k)
	}
	if m := binary.BigEndian.Uint32(msg[10:14]); m != metaCtrlOn {
		t.Fatalf("meta=%d", m)
	}
}

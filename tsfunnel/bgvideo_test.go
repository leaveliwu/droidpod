package main

import (
	"bytes"
	"encoding/binary"
	"testing"
)

func videoPacket(flags uint64, payload []byte) []byte {
	b := make([]byte, 12+len(payload))
	binary.BigEndian.PutUint64(b[:8], flags)
	binary.BigEndian.PutUint32(b[8:12], uint32(len(payload)))
	copy(b[12:], payload)
	return b
}

// The session marker, config packet and key frame parse in sequence --
// the exact stream shape stage 2/3 desynced on (video_kb stayed 0).
func TestReadVideoPacket(t *testing.T) {
	var buf bytes.Buffer
	sess := make([]byte, 12)
	binary.BigEndian.PutUint64(sess[:8], bgFlagSession)
	binary.BigEndian.PutUint32(sess[4:8], 590)
	binary.BigEndian.PutUint32(sess[8:12], 1280)
	buf.Write(sess)
	buf.Write(videoPacket(bgFlagConfig, []byte{0, 0, 0, 1, 0x67}))
	buf.Write(videoPacket(bgFlagKeyFrame|123456, []byte{0, 0, 0, 1, 0x65, 9}))
	buf.Write(videoPacket(200000, []byte{1, 2, 3}))

	p, err := readVideoPacket(&buf)
	if err != nil || !p.Session || p.Width != 590 || p.Height != 1280 {
		t.Fatalf("session: %+v %v", p, err)
	}
	p, err = readVideoPacket(&buf)
	if err != nil || !p.Config || len(p.data) != 5 {
		t.Fatalf("config: %+v %v", p, err)
	}
	p, err = readVideoPacket(&buf)
	if err != nil || !p.Key || p.PTSUs != 123456 || len(p.data) != 6 {
		t.Fatalf("key: %+v %v", p, err)
	}
	p, err = readVideoPacket(&buf)
	if err != nil || p.Key || p.PTSUs != 200000 || len(p.data) != 3 {
		t.Fatalf("delta: %+v %v", p, err)
	}
}

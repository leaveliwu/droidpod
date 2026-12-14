// Copyright 2026 DIYgod and contributors (Pinky, https://github.com/DIYgod/pinky)
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
//
// This file is adapted from Pinky's internal/driver/android/adb/sync.go
// at commit 0782f49: only the SEND (push) and STAT parts, re-shaped onto
// this package's Conn. See the NOTICE file at the repository root.

package wadb

import (
	"bufio"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"time"
)

// syncMaxChunk is the largest DATA payload the sync protocol allows.
const syncMaxChunk = 64 * 1024

type syncConn struct {
	conn net.Conn
	r    *bufio.Reader
}

func (m *Manager) openSync(ctx context.Context) (*syncConn, func() bool, error) {
	conn, err := m.Open(ctx, "sync:")
	if err != nil {
		return nil, nil, err
	}
	stop := context.AfterFunc(ctx, func() { _ = conn.SetDeadline(time.Unix(1, 0)) })
	return &syncConn{conn: conn, r: bufio.NewReaderSize(conn, syncMaxChunk+8)}, stop, nil
}

func (s *syncConn) close() {
	_ = s.send("QUIT", nil)
	s.conn.Close()
}

func (s *syncConn) send(id string, data []byte) error {
	hdr := make([]byte, 8, 8+len(data))
	copy(hdr, id)
	binary.LittleEndian.PutUint32(hdr[4:], uint32(len(data)))
	_, err := s.conn.Write(append(hdr, data...))
	return err
}

func (s *syncConn) readHeader() (string, uint32, error) {
	var hdr [8]byte
	if _, err := io.ReadFull(s.r, hdr[:]); err != nil {
		return "", 0, err
	}
	return string(hdr[:4]), binary.LittleEndian.Uint32(hdr[4:]), nil
}

func (s *syncConn) readFail(n uint32) error {
	if n > 64*1024 {
		return fmt.Errorf("wadb: sync: failure message too long (%d)", n)
	}
	msg := make([]byte, n)
	if _, err := io.ReadFull(s.r, msg); err != nil {
		return err
	}
	return fmt.Errorf("wadb: sync: %s", msg)
}

// Push writes data to remote on the phone with mode 0644.
func (m *Manager) Push(ctx context.Context, remote string, data []byte) error {
	s, stop, err := m.openSync(ctx)
	if err != nil {
		return err
	}
	defer stop()
	defer s.close()
	// The mode is sent in decimal and includes the regular-file type bit.
	spec := fmt.Sprintf("%s,%d", remote, 0o100644)
	if err := s.send("SEND", []byte(spec)); err != nil {
		return fmt.Errorf("wadb: push %s: %w", remote, err)
	}
	for off := 0; off < len(data); off += syncMaxChunk {
		end := off + syncMaxChunk
		if end > len(data) {
			end = len(data)
		}
		if err := s.send("DATA", data[off:end]); err != nil {
			return fmt.Errorf("wadb: push %s: %w", remote, err)
		}
	}
	var done [8]byte
	copy(done[:], "DONE")
	binary.LittleEndian.PutUint32(done[4:], uint32(time.Now().Unix()))
	if _, err := s.conn.Write(done[:]); err != nil {
		return fmt.Errorf("wadb: push %s: %w", remote, err)
	}
	id, n, err := s.readHeader()
	if err != nil {
		return fmt.Errorf("wadb: push %s: %w", remote, err)
	}
	switch id {
	case "OKAY":
		return nil
	case "FAIL":
		return fmt.Errorf("wadb: push %s: %w", remote, s.readFail(n))
	default:
		return fmt.Errorf("wadb: push %s: unexpected reply %q", remote, id)
	}
}

// StatSize returns the size of remote, or -1 when it does not exist.
func (m *Manager) StatSize(ctx context.Context, remote string) (int64, error) {
	s, stop, err := m.openSync(ctx)
	if err != nil {
		return -1, err
	}
	defer stop()
	defer s.close()
	if err := s.send("STAT", []byte(remote)); err != nil {
		return -1, fmt.Errorf("wadb: stat %s: %w", remote, err)
	}
	var buf [16]byte
	if _, err := io.ReadFull(s.r, buf[:]); err != nil {
		return -1, fmt.Errorf("wadb: stat %s: %w", remote, err)
	}
	if string(buf[:4]) != "STAT" {
		return -1, fmt.Errorf("wadb: stat %s: unexpected reply %q", remote, buf[:4])
	}
	mode := binary.LittleEndian.Uint32(buf[4:])
	size := binary.LittleEndian.Uint32(buf[8:])
	mtime := binary.LittleEndian.Uint32(buf[12:])
	if mode == 0 && size == 0 && mtime == 0 {
		return -1, nil
	}
	return int64(size), nil
}

package main

import "testing"

func TestBgLogParsing(t *testing.T) {
	line := "[server] INFO: New display: 1080x2340/440 (id=7)"
	m := bgNewDisplayRE.FindStringSubmatch(line)
	if m == nil || m[1] != "7" {
		t.Fatalf("new display parse: %q -> %v", line, m)
	}
	line = `[server] INFO: Starting app "Calculator" [com.miui.calculator] on display 7`
	m = bgStartedRE.FindStringSubmatch(line)
	if m == nil || m[2] != "com.miui.calculator" || m[3] != "7" {
		t.Fatalf("started app parse: %q -> %v", line, m)
	}
}

func TestBgStatusEmpty(t *testing.T) {
	var b bgDisplay
	st := b.status()
	if st.Running {
		t.Fatalf("empty bgDisplay reports running: %+v", st)
	}
	st = b.stop()
	if st.Running {
		t.Fatalf("stop on empty reports running: %+v", st)
	}
}

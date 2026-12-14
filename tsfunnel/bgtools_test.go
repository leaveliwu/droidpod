package main

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestPrepareDisplay(t *testing.T) {
	app := &App{}
	cases := []struct {
		name string
		tool string
		args map[string]any
		bg   bool
		code string
	}{
		{"absent", "phone_click", map[string]any{}, false, ""},
		{"main", "phone_click", map[string]any{"display": "main"}, false, ""},
		{"background", "phone_click", map[string]any{"display": "background"}, true, ""},
		{"background open", "phone_open_app", map[string]any{"display": "background"}, true, ""},
		{"background unsupported", "phone_global_action", map[string]any{"display": "background"}, false, "unsupported_display_action"},
		{"bad value", "phone_click", map[string]any{"display": "side"}, false, "invalid_args"},
		{"numeric zero", "phone_click", map[string]any{"display": float64(0)}, false, ""},
		{"numeric not running", "phone_click", map[string]any{"display": float64(4)}, false, "background_display_unavailable"},
	}
	for _, c := range cases {
		bg, perr := app.prepareDisplay(c.tool, c.args)
		if bg != c.bg {
			t.Errorf("%s: bg=%v want %v", c.name, bg, c.bg)
		}
		code := ""
		if perr != nil {
			code = perr.Code
		}
		if code != c.code {
			t.Errorf("%s: code=%q want %q", c.name, code, c.code)
		}
		if _, left := c.args["display"]; left {
			t.Errorf("%s: display argument was not stripped", c.name)
		}
	}
	// Client-supplied internal params never pass through.
	args := map[string]any{"_display_id": 9, "_launch_grace": true}
	if _, perr := app.prepareDisplay("phone_click", args); perr != nil || len(args) != 0 {
		t.Errorf("internal params not stripped: %v %v", args, perr)
	}
}

func TestEnsureBackgroundUnavailable(t *testing.T) {
	app := &App{}
	_, perr := app.ensureBackground(t.Context(), map[string]any{}, "")
	if perr == nil || perr.Code != "background_display_unavailable" {
		t.Fatalf("ensure without setup: %v", perr)
	}
	if !strings.Contains(perr.Msg, "Background screen") {
		t.Fatalf("error does not tell the user what to do: %q", perr.Msg)
	}
}

func TestInjectBackgroundDisplay(t *testing.T) {
	app := &App{}
	out := app.injectBackgroundDisplay(json.RawMessage(`{"screen_on":true}`))
	var m map[string]any
	if err := json.Unmarshal(out, &m); err != nil {
		t.Fatal(err)
	}
	bg, ok := m["background_display"].(map[string]any)
	if !ok || bg["running"] != false {
		t.Fatalf("background_display = %v", m["background_display"])
	}
}

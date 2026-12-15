package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log"
)

const serverVersion = "0.7.1-fork.11"

func textResult(id any, text string, isError bool) map[string]any {
	result := map[string]any{
		"content": []map[string]any{{"type": "text", "text": text}},
	}
	if isError {
		result["isError"] = true
	}
	return map[string]any{"jsonrpc": "2.0", "id": id, "result": result}
}

// errorResult reports an RPC that failed before the phone produced a result.
func errorResult(id any, mutating bool, err error) map[string]any {
	var pe *phoneError
	if !errors.As(err, &pe) {
		pe = &phoneError{outcomeUnknown, "bridge_error", err.Error()}
	}
	m := map[string]any{"error_code": pe.Code, "error": pe.Msg}
	if mutating {
		m["outcome"] = pe.Outcome
	}
	addHint(m, pe.Code)
	return textResult(id, marshalResult(m), true)
}

func leaseBusyResult(id any, mutating bool, c *leaseConflict) map[string]any {
	m := map[string]any{
		"error_code":     "busy",
		"error":          formatConflictMessage(c),
		"busy_by":        c.OwnerName,
		"retry_after_ms": c.RetryAfterMs,
	}
	if mutating {
		m["outcome"] = outcomeNotSent
	}
	if c.InFlight {
		m["in_flight"] = true
	}
	addHint(m, "busy")
	return textResult(id, marshalResult(m), true)
}

func injectScreenLease(raw json.RawMessage, snap *leaseSnapshot) json.RawMessage {
	if snap == nil {
		return raw
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		return raw
	}
	m["screen_lease"] = snap
	out, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return out
}

func (a *App) handleRPC(ctx context.Context, msg map[string]any) map[string]any {
	id := msg["id"]
	method, _ := msg["method"].(string)
	params, _ := msg["params"].(map[string]any)
	if params == nil {
		params = map[string]any{}
	}

	switch method {
	case "notifications/initialized", "notifications/cancelled":
		return nil
	case "ping":
		return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{}}
	case "initialize":
		if ci, ok := params["clientInfo"].(map[string]any); ok {
			name, _ := ci["name"].(string)
			version, _ := ci["version"].(string)
			a.clients.record(name, version)
		}
		proto, _ := params["protocolVersion"].(string)
		if proto == "" {
			proto = "2025-03-26"
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result": map[string]any{
				"protocolVersion": proto,
				"capabilities":    map[string]any{"tools": map[string]any{"listChanged": false}},
				"serverInfo":      map[string]any{"name": "droidpod", "version": serverVersion},
				"instructions":    mcpInstructions,
			},
		}
	case "tools/list":
		tools := mcpTools
		if caller, ok := callerFromContext(ctx); ok && !scopeAllowsControl(caller.Scope) {
			tools = readOnlyTools()
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result":  map[string]any{"tools": tools},
		}
	case "tools/call":
		name, _ := params["name"].(string)
		args, _ := params["arguments"].(map[string]any)
		spec, ok := toolActions[name]
		if !ok {
			return map[string]any{
				"jsonrpc": "2.0",
				"id":      id,
				"error":   map[string]any{"code": -32601, "message": "Unknown tool: " + name},
			}
		}
		caller, hasCaller := callerFromContext(ctx)
		if hasCaller {
			log.Printf("[MCP] tools/call %s (client=%s)", name, caller.ClientID)
		} else {
			log.Printf("[MCP] tools/call %s", name)
		}
		// A token approved for reading only never reaches a tool that changes
		// something, whatever the client lists or calls.
		if hasCaller && spec.mutating && !scopeAllowsControl(caller.Scope) {
			log.Printf("[MCP] tools/call %s rejected: read-only scope (client=%s)", name, caller.ClientID)
			return errorResult(id, true, &phoneError{outcomeNotSent, "insufficient_scope",
				"this connection was approved for " + scopeRead + " only, so it cannot use " + name})
		}
		var leaseTTLMs int64
		if !hasCaller {
			caller = rpcCaller{}
		}
		if args == nil {
			args = map[string]any{}
		}
		bg, perr := a.prepareDisplay(name, args)
		if perr != nil {
			return errorResult(id, spec.mutating, perr)
		}
		if a.lease != nil && hasCaller && spec.screen != screenNone {
			release, ttl, conflict := a.lease.acquire(caller, name, spec.screen)
			if conflict != nil {
				log.Printf("[MCP] tools/call %s rejected: busy (client=%s, owner=%s)", name, caller.ClientID, conflict.OwnerID)
				return leaseBusyResult(id, spec.mutating, conflict)
			}
			leaseTTLMs = ttl.Milliseconds()
			defer release()
		}
		var res json.RawMessage
		var err error
		if name == "phone_wait_event" {
			// Served from the in-process event log: no phone RPC, no
			// lease, and a held wait blocks nothing else.
			waitRes, perr := a.waitEvent(ctx, args)
			if perr != nil {
				return errorResult(id, false, perr)
			}
			return textResult(id, marshalResult(waitRes), false)
		}
		if bg && name == "phone_open_app" {
			res, err = a.openAppBackground(ctx, args, caller, leaseTTLMs)
		} else {
			if bg {
				if _, perr := a.ensureBackground(ctx, args, ""); perr != nil {
					return errorResult(id, spec.mutating, perr)
				}
			}
			res, err = a.callPhoneRPCWithMeta(ctx, spec.action, args, caller, leaseTTLMs)
		}
		if err != nil {
			return errorResult(id, spec.mutating, err)
		}
		if name == "phone_status" {
			res = a.injectBackgroundDisplay(res)
			if a.lease != nil {
				if snap := a.lease.snapshot(caller.ClientID); snap != nil {
					res = injectScreenLease(res, snap)
				}
			}
		}
		if name == "phone_screenshot" {
			var shot struct {
				MimeType     string `json:"mime_type"`
				Base64       string `json:"base64"`
				ScreenWidth  int    `json:"screen_width"`
				ScreenHeight int    `json:"screen_height"`
				ImageWidth   int    `json:"image_width"`
				ImageHeight  int    `json:"image_height"`
				DisplayID    int    `json:"display_id"`
				ByteSize     int    `json:"byte_size"`
				Foreground   string `json:"foreground_package"`
			}
			if err := json.Unmarshal(res, &shot); err == nil && shot.Base64 != "" {
				if shot.MimeType == "" {
					shot.MimeType = "image/jpeg"
				}
				metaMap := map[string]any{
					"screen_width":       shot.ScreenWidth,
					"screen_height":      shot.ScreenHeight,
					"image_width":        shot.ImageWidth,
					"image_height":       shot.ImageHeight,
					"display_id":         shot.DisplayID,
					"mime_type":          shot.MimeType,
					"byte_size":          shot.ByteSize,
					"foreground_package": shot.Foreground,
					"note":               "The image content block above is the screen. phone_click x/y are screen pixels; pass coord_space:\"screenshot\" to use image pixels.",
				}
				meta := compactJSON(metaMap)
				return map[string]any{
					"jsonrpc": "2.0",
					"id":      id,
					"result": map[string]any{
						"content": []map[string]any{
							{"type": "image", "data": shot.Base64, "mimeType": shot.MimeType,
								"annotations": map[string]any{"audience": []string{"assistant"}, "priority": 1.0}},
							{"type": "text", "text": string(meta)},
						},
						"structuredContent": metaMap,
					},
				}
			}
		}
		text, isError := renderToolResult(res)
		return textResult(id, text, isError)
	default:
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"error":   map[string]any{"code": -32601, "message": "Method not found: " + method},
		}
	}
}

package main

import (
	"sort"
	"sync"
	"time"
)

// Connected MCP clients, for the floating card's "回到对话" entry:
// the person may have several agents connected and picks which one's
// app to jump back to. Recorded from initialize clientInfo (name and
// version) with the last-seen time; in-memory only, capped, newest
// first. No tokens or client secrets are stored here.
type mcpClient struct {
	Name     string `json:"name"`
	Version  string `json:"version,omitempty"`
	LastSeen int64  `json:"last_seen"` // unix seconds
}

type clientRegistry struct {
	mu      sync.Mutex
	clients map[string]*mcpClient
}

const maxRecordedClients = 16

func (r *clientRegistry) record(name, version string) {
	if name == "" {
		return
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.clients == nil {
		r.clients = map[string]*mcpClient{}
	}
	r.clients[name] = &mcpClient{Name: name, Version: version, LastSeen: time.Now().Unix()}
	if len(r.clients) > maxRecordedClients {
		// Drop the stalest entry.
		var oldest string
		var oldestAt int64 = 1<<62 - 1
		for k, c := range r.clients {
			if c.LastSeen < oldestAt {
				oldest, oldestAt = k, c.LastSeen
			}
		}
		delete(r.clients, oldest)
	}
}

func (r *clientRegistry) list() []mcpClient {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]mcpClient, 0, len(r.clients))
	for _, c := range r.clients {
		out = append(out, *c)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].LastSeen > out[j].LastSeen })
	return out
}

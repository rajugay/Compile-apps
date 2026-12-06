package service

import (
	"sort"
	"sync"
)

// signal wakes its subscribers (without blocking, at most one pending wake-up each).
type signal struct {
	mu   sync.Mutex
	subs map[chan struct{}]struct{}
}

func (g *signal) notify() {
	g.mu.Lock()
	defer g.mu.Unlock()
	for ch := range g.subs {
		select {
		case ch <- struct{}{}:
		default:
		}
	}
}

func (g *signal) subscribe() (<-chan struct{}, func()) {
	ch := make(chan struct{}, 1)
	g.mu.Lock()
	if g.subs == nil {
		g.subs = map[chan struct{}]struct{}{}
	}
	g.subs[ch] = struct{}{}
	g.mu.Unlock()
	return ch, func() {
		g.mu.Lock()
		delete(g.subs, ch)
		g.mu.Unlock()
	}
}

// pausedChanged: a flow paused, continued or got more time (the GUI's live stream and the app's push).
func (s *Service) pausedChanged() {
	s.live.pausedChanged()
	s.pausedSig.notify()
}

// PausedChanges wakes the caller whenever the paused items change; call stop when done.
func (s *Service) PausedChanges() (ch <-chan struct{}, stop func()) { return s.pausedSig.subscribe() }

// PausedItem is one paused flow as the app's notification shows it.
type PausedItem struct {
	ID        string `json:"id"`
	Phase     string `json:"phase"`
	Method    string `json:"method"`
	URL       string `json:"url"`
	App       string `json:"app"`
	ExpiresMs int64  `json:"expires_ms"` // unix ms when it continues by itself
}

// PausedItems returns how many flows are paused and the newest max of them, newest first.
func (s *Service) PausedItems(max int) (int, []PausedItem) {
	list := s.PausedList()
	sort.SliceStable(list, func(i, j int) bool { return list[i].Since.After(list[j].Since) })
	out := []PausedItem{}
	for i, p := range list {
		if i >= max {
			break
		}
		out = append(out, PausedItem{ID: p.ID, Phase: p.Phase, Method: p.Method, URL: p.URL, App: p.App,
			ExpiresMs: p.Since.Add(p.total()).UnixMilli()})
	}
	return len(list), out
}

package service

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	"antigem/netcap/internal/flow"
	"antigem/netcap/internal/privacy"
	"antigem/netcap/internal/view"
)

// DeviceFacts are the device's real IDs and names the app sends for the privacy report. They stay in this process's
// memory only: never written to disk, logs, MCP output or reports.
type DeviceFacts = privacy.Facts

// SetDeviceFacts replaces the device facts (control channel "device_facts").
func (s *Service) SetDeviceFacts(f DeviceFacts) {
	c := f
	c.AndroidIDs = map[string]string{}
	for k, v := range f.AndroidIDs {
		c.AndroidIDs[k] = v
	}
	c.Packages = append([]string(nil), f.Packages...)
	s.factsMu.Lock()
	s.facts = &c
	s.factsMu.Unlock()
}

func (s *Service) deviceFacts() *DeviceFacts {
	s.factsMu.RLock()
	defer s.factsMu.RUnlock()
	return s.facts
}

// UIPrivacy is GET /v1/ui/privacy.
type UIPrivacy struct {
	Apps       []privacy.AppReport `json:"apps"`
	ReportPath string              `json:"report_path"`
}

const (
	privacyMaxFlows = 50000
	privacyBodyMax  = 1 << 20 // request body bytes looked at per flow
)

// Privacy checks what the apps of a session sent (app "" = every app), writes the Markdown report to the session's
// out/ folder and returns the findings.
func (s *Service) Privacy(session, app string) (*UIPrivacy, string, error) {
	sess, err := s.Session(session)
	if err != nil {
		return nil, "", err
	}
	sess.Store.Flush()
	facts := s.deviceFacts()
	an := privacy.New(facts)
	where, args := "1", []any(nil)
	if app != "" {
		where, args = "app = ?", []any{app}
	}
	n := 0
	err = sess.Store.Scan(where, args, true, func(f *flow.Flow) bool {
		n++
		an.Add(s.privacyItem(sess, f))
		return n < privacyMaxFlows
	})
	if err != nil {
		return nil, "", err
	}
	apps := an.Report()
	name := "privacy.md"
	if app != "" {
		name = "privacy-" + strings.Trim(unsafeName.ReplaceAllString(app, "-"), "-") + ".md"
	}
	dir := filepath.Join(sess.Dir, "out")
	if abs, err := filepath.Abs(dir); err == nil {
		dir = abs
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, "", err
	}
	p := filepath.Join(dir, name)
	title := fmt.Sprintf("session %s %q", sess.ID, sess.Name)
	if app != "" {
		title = app + " · " + title
	}
	if err := writeFileAtomic(p, []byte(privacy.Markdown(apps, title, time.Now(), an.HasFacts()))); err != nil {
		return nil, "", err
	}
	return &UIPrivacy{Apps: apps, ReportPath: p}, privacy.Summary(apps, p, an.HasFacts()), nil
}

// privacyItem is what the detectors read of a flow: the request side, its decoded text body (≤ 1 MB) and the text
// messages the app sent on a WebSocket.
func (s *Service) privacyItem(sess *Session, f *flow.Flow) *privacy.Item {
	it := &privacy.Item{ID: f.ID, App: f.App, Start: f.Start, End: f.End, Kind: string(f.Kind), Scheme: f.Scheme, Host: f.Host,
		Path: f.Path, Query: f.Query, Headers: f.ReqHeaders, ResHeaders: f.ResHeaders, BodySize: f.Req.Size}
	if f.TLSInfo != nil {
		it.TLSVersion = f.TLSInfo.Version
	}
	if f.Req.Hash != "" && f.Req.Size <= 16<<20 && f.Req.Type != "image" && f.Req.Type != "media" && f.Req.Type != "font" {
		if data, _, err := s.Body(sess, f, "req", false, privacyBodyMax); err == nil && len(data) > 0 && isText(data) {
			it.Body = data
			it.Form = f.Req.Type == "form" || strings.Contains(strings.ToLower(f.Req.ContentType), "x-www-form-urlencoded")
		}
	}
	if f.Kind == flow.KindWS && f.Messages > 0 {
		var buf []byte
		for from := 0; len(buf) < privacyBodyMax; {
			msgs, err := sess.Store.Messages(f.ID, from, 200)
			if err != nil || len(msgs) == 0 {
				break
			}
			for _, m := range msgs {
				from = m.Index + 1
				if m.Dir == "out" && (m.Type == "text" || view.IsText(view.ShortType("", m.Data))) && len(buf) < privacyBodyMax {
					buf = append(append(buf, m.Data...), '\n')
				}
			}
		}
		if len(buf) > 0 {
			it.Body = append(append(it.Body, '\n'), buf...)
		}
	}
	return it
}

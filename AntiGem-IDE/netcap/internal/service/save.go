package service

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"os"
	"path/filepath"
	"strings"

	"antigem/netcap/internal/flow"
)

// Saving one flow to a file for the GUI ("Save as…" and share): the raw HTTP message as it was on the wire, the
// decoded body with a fitting extension, or a one-flow HAR. Files go to <session>/out/ui/save/; secrets are shown.

// UISaved is POST /v1/ui/save.
type UISaved struct {
	Path string `json:"path"`
	Name string `json:"name"`
	Mime string `json:"mime"`
}

// UISave writes what (request, response, request_body, response_body, har) of a flow to a file.
func (s *Service) UISave(session, id, what string) (*UISaved, error) {
	sess, f, err := s.uiFlowOf(session, id)
	if err != nil {
		return nil, err
	}
	if f.Kind != flow.KindHTTP && f.Kind != flow.KindWS && f.Kind != flow.KindGRPC {
		return nil, fmt.Errorf("%s is a %s flow: it has no HTTP request or response", FID(f.ID), f.Kind)
	}
	dir := filepath.Join(sess.Dir, "out", "ui", "save")
	if abs, err := filepath.Abs(dir); err == nil {
		dir = abs
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	base := saveBase(f)
	switch what {
	case "request", "response":
		side := "req"
		if what == "response" {
			side = "res"
			if f.Status == 0 {
				return nil, fmt.Errorf("%s has no response", FID(f.ID))
			}
		}
		name := saveName(base, "-"+what+".http")
		p := filepath.Join(dir, name)
		if err := s.writeMessage(sess, f, side, p); err != nil {
			return nil, err
		}
		return &UISaved{Path: p, Name: name, Mime: "message/http"}, nil
	case "request_body", "response_body":
		side, label := "req", "-request-body"
		if what == "response_body" {
			side, label = "res", "-response-body"
		}
		b := bodyOf(f, side)
		if b.Hash == "" {
			return nil, fmt.Errorf("%s has no %s stored", FID(f.ID), strings.ReplaceAll(what, "_", " "))
		}
		data, _, err := s.Body(sess, f, side, false, 0)
		if err != nil {
			return nil, err
		}
		ext := uiExt(b)
		name := saveName(base, label+"."+ext)
		p := filepath.Join(dir, name)
		if err := writeFileAtomic(p, data); err != nil {
			return nil, err
		}
		return &UISaved{Path: p, Name: name, Mime: bodyMime(b, ext)}, nil
	case "har":
		har := s.har(sess, []*flow.Flow{f}, true)
		data, err := json.MarshalIndent(har, "", " ")
		if err != nil {
			return nil, err
		}
		name := saveName(base, ".har")
		p := filepath.Join(dir, name)
		if err := writeFileAtomic(p, data); err != nil {
			return nil, err
		}
		return &UISaved{Path: p, Name: name, Mime: "application/json"}, nil
	}
	return nil, errors.New("what is request, response, request_body, response_body or har")
}

// saveBase is f123-host-METHOD (sanitized).
func saveBase(f *flow.Flow) string {
	host := strings.Trim(unsafeName.ReplaceAllString(f.Host, "-"), "-")
	return fmt.Sprintf("%s-%s-%s", FID(f.ID), nonEmpty(host, "flow"), strings.Trim(unsafeName.ReplaceAllString(nonEmpty(f.Method, "GET"), "-"), "-"))
}

// saveName joins base and suffix, cutting base so the whole name has at most 80 characters.
func saveName(base, suffix string) string {
	if room := 80 - len(suffix); len(base) > room {
		base = strings.TrimRight(base[:max(room, 1)], "-.")
	}
	return base + suffix
}

// httpVersionLine is the protocol name of a start line: HTTP/1.1, HTTP/1.0, HTTP/2.
func httpVersionLine(v string) string {
	switch v {
	case "":
		return "HTTP/1.1"
	case "2", "2.0":
		return "HTTP/2"
	}
	return "HTTP/" + v
}

// writeMessage writes one side as a raw HTTP message: start line, every header as captured (pseudo headers left
// out, :authority as Host), a blank line, then the body bytes as they were on the wire.
func (s *Service) writeMessage(sess *Session, f *flow.Flow, side, path string) error {
	tmp := path + ".tmp"
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	w := bufio.NewWriterSize(out, 64<<10)
	h, body := f.ReqHeaders, f.Req
	if side == "req" {
		target := f.Path
		if target == "" {
			target = "/"
		}
		if f.Query != "" {
			target += "?" + f.Query
		}
		fmt.Fprintf(w, "%s %s %s\r\n", nonEmpty(f.Method, "GET"), target, httpVersionLine(f.HTTPVersion))
	} else {
		h, body = f.ResHeaders, f.Res
		fmt.Fprintf(w, "%s %d %s\r\n", httpVersionLine(f.HTTPVersion), f.Status, http.StatusText(f.Status))
	}
	for _, kv := range h {
		k := kv[0]
		if strings.EqualFold(k, ":authority") {
			k = "Host"
		} else if strings.HasPrefix(k, ":") {
			continue
		}
		fmt.Fprintf(w, "%s: %s\r\n", k, kv[1])
	}
	w.WriteString("\r\n")
	if body.Hash != "" {
		in, oerr := sess.Store.Blobs.Open(body.Hash)
		if oerr != nil {
			err = fmt.Errorf("reading the body: %w", oerr)
		} else {
			_, err = io.Copy(w, in)
			in.Close()
		}
	}
	if ferr := w.Flush(); err == nil {
		err = ferr
	}
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		os.Remove(tmp)
		return err
	}
	return os.Rename(tmp, path)
}

func writeFileAtomic(path string, data []byte) error {
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// bodyMime is the MIME type of a saved body: its Content-Type without parameters, else one from the extension.
func bodyMime(b *flow.Body, ext string) string {
	if mt, _, err := mime.ParseMediaType(strings.TrimSpace(b.ContentType)); err == nil && mt != "" && !strings.Contains(mt, "*") {
		return mt
	}
	if m := extMime[ext]; m != "" {
		return m
	}
	return "application/octet-stream"
}

var extMime = map[string]string{
	"json": "application/json", "html": "text/html", "xml": "application/xml", "js": "text/javascript", "css": "text/css",
	"txt": "text/plain", "png": "image/png", "jpg": "image/jpeg", "gif": "image/gif", "webp": "image/webp",
	"svg": "image/svg+xml", "ico": "image/x-icon", "avif": "image/avif", "bmp": "image/bmp", "mp4": "video/mp4",
	"webm": "video/webm", "mp3": "audio/mpeg", "m4a": "audio/mp4", "ogg": "audio/ogg", "wav": "audio/wav",
	"pdf": "application/pdf", "zip": "application/zip", "woff": "font/woff", "woff2": "font/woff2", "ttf": "font/ttf",
	"otf": "font/otf", "pb": "application/x-protobuf", "bin": "application/octet-stream",
}

// Package localllm keeps the on-device models the Android app runs with LiteRT-LM (the engine Google AI Edge Gallery
// uses) for its On-device agent.
//
// The bridge owns the files: the LiteRT-LM native library (liblitertlm_jni.so, taken from Google's Maven AAR so the
// APK does not carry it) and the .litertlm model files (from Hugging Face). The app only runs them: it loads the
// library with System.load and the model on the phone's GPU (LocalLlmEngine).
//
// Only the bridge that runs on the phone itself (Termux mode) can use this: the model runs in the app's process.
package localllm

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"sync"
)

// RuntimeVersion is the LiteRT-LM release whose native library is downloaded. The app is built against the same
// version's Kotlin API (litertlm-android in app/build.gradle.kts): change both together.
const RuntimeVersion = "0.18.1"

const runtimeLib = "liblitertlm_jni.so"

func runtimeAARURL() string {
	return "https://dl.google.com/android/maven2/com/google/ai/edge/litertlm/litertlm-android/" + RuntimeVersion +
		"/litertlm-android-" + RuntimeVersion + ".aar"
}

// Model is one model the app can download: from the catalog below, or added by URL.
type Model struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`
	// URL of the .litertlm file; catalog models build it from Repo, Commit and File.
	URL    string `json:"url,omitempty"`
	Repo   string `json:"repo,omitempty"`
	Commit string `json:"commit,omitempty"`
	File   string `json:"file"`
	Size   int64  `json:"size,omitempty"`
	// MinRAMGB: Google's minimum device memory for the model.
	MinRAMGB int `json:"min_ram_gb,omitempty"`
	// MaxContext: the most tokens the model file allows; DefaultContext what a new install uses.
	MaxContext     int `json:"max_context"`
	DefaultContext int `json:"default_context"`
	// Gated: Hugging Face only serves it with a token whose account accepted the model's license.
	Gated bool `json:"gated,omitempty"`
	// Thinking: the model can reason before it answers (LiteRT-LM's enable_thinking).
	Thinking bool `json:"thinking,omitempty"`
	// Images / Audio: the model reads them (Google's model list: llmSupportImage / llmSupportAudio).
	Images      bool    `json:"images,omitempty"`
	Audio       bool    `json:"audio,omitempty"`
	TopK        int     `json:"top_k,omitempty"`
	TopP        float64 `json:"top_p,omitempty"`
	Temperature float64 `json:"temperature,omitempty"`
	Custom      bool    `json:"custom,omitempty"`
}

// catalog: the chat models of Google AI Edge Gallery's model list that LiteRT-LM RuntimeVersion runs, pinned to the
// same Hugging Face commits.
var catalog = []Model{
	{
		ID: "gemma-4-e2b", Name: "Gemma 4 E2B", Description: "Best balance of speed and quality. Needs 8 GB RAM.",
		Repo: "litert-community/gemma-4-E2B-it-litert-lm", Commit: "6e5c4f1e395deb959c494953478fa5cec4b8008f",
		File: "gemma-4-E2B-it.litertlm", Size: 2588147712, MinRAMGB: 8, MaxContext: 32000, DefaultContext: 8192,
		Thinking: true, Images: true, Audio: true, TopK: 64, TopP: 0.95, Temperature: 1.0,
	},
	{
		ID: "gemma-4-e4b", Name: "Gemma 4 E4B", Description: "Smarter, slower. Needs 12 GB RAM.",
		Repo: "litert-community/gemma-4-E4B-it-litert-lm", Commit: "28299f30ee4d43294517a4ac93abd6163412f07f",
		File: "gemma-4-E4B-it.litertlm", Size: 3659530240, MinRAMGB: 12, MaxContext: 32000, DefaultContext: 8192,
		Thinking: true, Images: true, Audio: true, TopK: 64, TopP: 0.95, Temperature: 1.0,
	},
	{
		ID: "qwen2.5-1.5b", Name: "Qwen2.5 1.5B Instruct", Description: "Small and fast. 4K context.",
		Repo: "litert-community/Qwen2.5-1.5B-Instruct", Commit: "5e6e7a58d03777898b31330a15d2e0a5a9107de3",
		File: "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm", Size: 1597922856, MinRAMGB: 6,
		MaxContext: 4096, DefaultContext: 4096, TopK: 20, TopP: 0.8, Temperature: 0.7,
	},
	{
		ID: "gemma-3n-e2b", Name: "Gemma 3n E2B", Description: "Needs a Hugging Face token. Needs 8 GB RAM.",
		Repo: "google/gemma-3n-E2B-it-litert-lm", Commit: "ba9ca88da013b537b6ed38108be609b8db1c3a16",
		File: "gemma-3n-E2B-it-int4.litertlm", Size: 3655827456, MinRAMGB: 8, MaxContext: 4096, DefaultContext: 4096,
		Gated: true, Images: true, Audio: true, TopK: 64, TopP: 0.95, Temperature: 1.0,
	},
	{
		ID: "gemma-3n-e4b", Name: "Gemma 3n E4B", Description: "Needs a Hugging Face token. Needs 12 GB RAM.",
		Repo: "google/gemma-3n-E4B-it-litert-lm", Commit: "297ed75955702dec3503e00c2c2ecbbf475300bc",
		File: "gemma-3n-E4B-it-int4.litertlm", Size: 4919541760, MinRAMGB: 12, MaxContext: 4096, DefaultContext: 4096,
		Gated: true, Images: true, Audio: true, TopK: 64, TopP: 0.95, Temperature: 1.0,
	},
}

func (md Model) downloadURL() string {
	if md.URL != "" {
		return md.URL
	}
	return "https://huggingface.co/" + md.Repo + "/resolve/" + md.Commit + "/" + md.File
}

type settings struct {
	HFToken string `json:"hf_token,omitempty"`
	// Backend: "gpu" (default) or "cpu".
	Backend string         `json:"backend,omitempty"`
	Context map[string]int `json:"context,omitempty"`
	Custom  []Model        `json:"custom,omitempty"`
}

// Manager serves /api/localllm/.
type Manager struct {
	HomeDir string

	mu   sync.Mutex
	jobs map[string]*job
}

func NewManager(homeDir string) *Manager {
	return &Manager{HomeDir: homeDir, jobs: map[string]*job{}}
}

func (m *Manager) dataDir() string { return filepath.Join(m.HomeDir, ".antigem_bridge", "localllm") }

func (m *Manager) settingsPath() string { return filepath.Join(m.dataDir(), "settings.json") }

// abi is the Android ABI folder of the native library for this machine, "" when LiteRT-LM has no build for it.
func abi() string {
	switch runtime.GOARCH {
	case "arm64":
		return "arm64-v8a"
	case "amd64":
		return "x86_64"
	}
	return ""
}

func (m *Manager) runtimePath() string {
	return filepath.Join(m.dataDir(), "runtime", RuntimeVersion, abi(), runtimeLib)
}

func (m *Manager) modelPath(md Model) string {
	return filepath.Join(m.dataDir(), "models", md.ID, md.File)
}

// loadSettings reads the settings (the caller holds mu).
func (m *Manager) loadSettings() settings {
	var s settings
	if data, err := os.ReadFile(m.settingsPath()); err == nil {
		_ = json.Unmarshal(data, &s)
	}
	return s
}

func (m *Manager) saveSettings(s settings) error {
	data, err := json.MarshalIndent(s, "", "  ")
	if err != nil {
		return err
	}
	if err := os.MkdirAll(m.dataDir(), 0700); err != nil {
		return err
	}
	tmp := m.settingsPath() + ".tmp"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		return err
	}
	return os.Rename(tmp, m.settingsPath())
}

// models is the catalog followed by the custom models (the caller holds mu).
func (m *Manager) models(s settings) []Model {
	out := append([]Model(nil), catalog...)
	return append(out, s.Custom...)
}

func (m *Manager) find(s settings, id string) (Model, bool) {
	for _, md := range m.models(s) {
		if md.ID == id {
			return md, true
		}
	}
	return Model{}, false
}

func contextOf(s settings, md Model) int {
	c := s.Context[md.ID]
	if c <= 0 {
		c = md.DefaultContext
	}
	if md.MaxContext > 0 && c > md.MaxContext {
		c = md.MaxContext
	}
	if c < 1024 {
		c = 1024
	}
	return c
}

func fileSize(path string) int64 {
	fi, err := os.Stat(path)
	if err != nil || fi.IsDir() {
		return -1
	}
	return fi.Size()
}

// ---------------------------------------------------------------- HTTP

// ServeHTTP routes /api/localllm/.
//
//	GET    /api/localllm/status                  runtime, models (downloaded? progress), settings
//	POST   /api/localllm/runtime                 download the LiteRT-LM native library; DELETE removes it
//	POST   /api/localllm/models/{id}/download    download a model (resumes a stopped one); /cancel stops it
//	PUT    /api/localllm/models/{id}             {"context": n} the context size the app loads it with
//	DELETE /api/localllm/models/{id}             delete its file (and forget it, for a model added by URL)
//	POST   /api/localllm/models/custom           {"name","url","context"} add a .litertlm file by URL
//	PUT    /api/localllm/settings                {"hf_token"?, "backend"?: "gpu"|"cpu"}
func (m *Manager) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	path := strings.Trim(strings.TrimPrefix(r.URL.Path, "/api/localllm"), "/")
	parts := strings.Split(path, "/")
	switch {
	case path == "status" && r.Method == http.MethodGet:
		m.handleStatus(w)
	case path == "runtime" && r.Method == http.MethodPost:
		m.startJob("runtime", m.installRuntime)
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "runtime" && r.Method == http.MethodDelete:
		m.cancelJob("runtime")
		_ = os.RemoveAll(filepath.Join(m.dataDir(), "runtime"))
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
	case path == "models/custom" && r.Method == http.MethodPost:
		m.handleAddCustom(w, r)
	case len(parts) == 3 && parts[0] == "models" && r.Method == http.MethodPost && (parts[2] == "download" || parts[2] == "cancel"):
		m.handleModelAction(w, parts[1], parts[2])
	case len(parts) == 2 && parts[0] == "models" && r.Method == http.MethodPut:
		m.handleModelUpdate(w, r, parts[1])
	case len(parts) == 2 && parts[0] == "models" && r.Method == http.MethodDelete:
		m.handleModelDelete(w, parts[1])
	case path == "settings" && r.Method == http.MethodPut:
		m.handleSettings(w, r)
	default:
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown localllm endpoint"})
	}
}

type modelStatus struct {
	Model
	Installed bool       `json:"installed"`
	Path      string     `json:"path,omitempty"`
	Context   int        `json:"context"`
	Download  *jobStatus `json:"download,omitempty"`
}

func (m *Manager) handleStatus(w http.ResponseWriter) {
	m.mu.Lock()
	s := m.loadSettings()
	list := m.models(s)
	m.mu.Unlock()
	models := make([]modelStatus, 0, len(list))
	for _, md := range list {
		st := modelStatus{Model: md, Context: contextOf(s, md), Download: m.jobStatus("model:" + md.ID)}
		if fileSize(m.modelPath(md)) > 0 {
			st.Installed = true
			st.Path = m.modelPath(md)
		}
		models = append(models, st)
	}
	rt := map[string]interface{}{"version": RuntimeVersion, "abi": abi(), "supported": abi() != ""}
	if size := fileSize(m.runtimePath()); size > 0 {
		rt["installed"] = true
		rt["path"] = m.runtimePath()
		rt["size"] = size
	} else {
		rt["installed"] = false
	}
	if js := m.jobStatus("runtime"); js != nil {
		rt["download"] = js
	}
	backend := s.Backend
	if backend == "" {
		backend = "gpu"
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success":  true,
		"runtime":  rt,
		"models":   models,
		"backend":  backend,
		"hf_token": s.HFToken != "",
	})
}

func (m *Manager) handleModelAction(w http.ResponseWriter, id, action string) {
	m.mu.Lock()
	s := m.loadSettings()
	md, ok := m.find(s, id)
	m.mu.Unlock()
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "no such model"})
		return
	}
	if action == "cancel" {
		m.cancelJob("model:" + id)
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
		return
	}
	if md.Gated && s.HFToken == "" {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": fmt.Sprintf(
			"%s needs a Hugging Face token: accept its license at https://huggingface.co/%s, then add a token in the settings above.", md.Name, md.Repo)})
		return
	}
	m.startJob("model:"+id, func(ctx context.Context, j *job) error {
		if err := m.download(ctx, j, md.downloadURL(), m.modelPath(md), s.HFToken); err != nil {
			if md.Gated && (strings.Contains(err.Error(), "HTTP 401") || strings.Contains(err.Error(), "HTTP 403")) {
				return fmt.Errorf("Hugging Face refused the download: accept the license at https://huggingface.co/%s with the account of your token", md.Repo)
			}
			return err
		}
		return nil
	})
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
}

func (m *Manager) handleModelUpdate(w http.ResponseWriter, r *http.Request, id string) {
	var body struct {
		Context int `json:"context"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
		return
	}
	m.mu.Lock()
	s := m.loadSettings()
	if _, ok := m.find(s, id); !ok {
		m.mu.Unlock()
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "no such model"})
		return
	}
	if s.Context == nil {
		s.Context = map[string]int{}
	}
	if body.Context > 0 {
		s.Context[id] = body.Context
	} else {
		delete(s.Context, id)
	}
	err := m.saveSettings(s)
	m.mu.Unlock()
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
}

func (m *Manager) handleModelDelete(w http.ResponseWriter, id string) {
	m.cancelJob("model:" + id)
	m.mu.Lock()
	s := m.loadSettings()
	md, ok := m.find(s, id)
	if !ok {
		m.mu.Unlock()
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "no such model"})
		return
	}
	_ = os.RemoveAll(filepath.Dir(m.modelPath(md)))
	var err error
	if md.Custom {
		kept := s.Custom[:0]
		for _, c := range s.Custom {
			if c.ID != id {
				kept = append(kept, c)
			}
		}
		s.Custom = kept
		delete(s.Context, id)
		err = m.saveSettings(s)
	}
	m.mu.Unlock()
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
}

var idRe = regexp.MustCompile(`[^a-z0-9._-]+`)

func (m *Manager) handleAddCustom(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Name    string `json:"name"`
		URL     string `json:"url"`
		Context int    `json:"context"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
		return
	}
	raw := strings.TrimSpace(body.URL)
	// a Hugging Face page link (…/blob/…) downloads from …/resolve/…
	if strings.Contains(raw, "huggingface.co/") && strings.Contains(raw, "/blob/") {
		raw = strings.Replace(raw, "/blob/", "/resolve/", 1)
	}
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "https" || u.Host == "" {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "the link must be an https:// URL"})
		return
	}
	file := filepath.Base(u.Path)
	if !strings.HasSuffix(strings.ToLower(file), ".litertlm") {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "the link must point at a .litertlm file (LiteRT-LM format)"})
		return
	}
	name := strings.TrimSpace(body.Name)
	if name == "" {
		name = strings.TrimSuffix(file, filepath.Ext(file))
	}
	ctxSize := body.Context
	if ctxSize <= 0 {
		ctxSize = 4096
	}
	m.mu.Lock()
	s := m.loadSettings()
	base := "custom-" + strings.Trim(idRe.ReplaceAllString(strings.ToLower(strings.TrimSuffix(file, filepath.Ext(file))), "-"), "-")
	if len(base) > 48 {
		base = base[:48]
	}
	id := base
	for n := 2; ; n++ {
		if _, taken := m.find(s, id); !taken {
			break
		}
		id = fmt.Sprintf("%s-%d", base, n)
	}
	md := Model{ID: id, Name: name, URL: u.String(), File: file, MaxContext: 131072, DefaultContext: ctxSize, Custom: true,
		Gated: false, Description: u.Host}
	s.Custom = append(s.Custom, md)
	err = m.saveSettings(s)
	m.mu.Unlock()
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "model": md})
}

func (m *Manager) handleSettings(w http.ResponseWriter, r *http.Request) {
	var body struct {
		HFToken *string `json:"hf_token"`
		Backend *string `json:"backend"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
		return
	}
	m.mu.Lock()
	s := m.loadSettings()
	if body.HFToken != nil {
		s.HFToken = strings.TrimSpace(*body.HFToken)
	}
	if body.Backend != nil {
		switch *body.Backend {
		case "gpu", "cpu":
			s.Backend = *body.Backend
		default:
			m.mu.Unlock()
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": `backend must be "gpu" or "cpu"`})
			return
		}
	}
	err := m.saveSettings(s)
	m.mu.Unlock()
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
}

func writeJSON(w http.ResponseWriter, code int, v interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

var errCanceled = errors.New("stopped")

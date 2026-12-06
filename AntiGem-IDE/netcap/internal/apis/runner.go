package apis

import (
	"bytes"
	"context"
	"encoding/csv"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// The runner: a collection, folder or request run in order, N iterations, data rows, delay, stop on the first
// failure, pm.execution.setNextRequest. Runs are asynchronous; a JSON report is written to <workspace>/runs/.

const (
	maxRunSends   = 10000
	keepReports   = 100
	keepRunsInMem = 20
	maxDataFile   = 50 << 20
)

// RunInput is POST /v1/api/run.
type RunInput struct {
	Workspace   string
	ID          string           // a collection, folder or request
	Environment *string          // instead of the active one
	Iterations  int              // at least 1; with data at least one per row
	Data        []map[string]any // inline rows
	DataFile    string           // or a CSV / JSON file
	DelayMs     int
	StopOnFail  bool
	Only        []string // run only these requests (or the requests in these folders)
}

// RunResult is one send of a run.
type RunResult struct {
	ID        string       `json:"id"`
	Name      string       `json:"name"`
	Iteration int          `json:"iteration"` // 1-based
	Flow      int64        `json:"flow"`
	Status    int          `json:"status"`
	Ms        float64      `json:"ms"`
	Tests     []TestResult `json:"tests"`
	Error     string       `json:"error"`
}

// RunReport is GET /v1/api/run and the report file.
type RunReport struct {
	Run         string      `json:"run"`
	Workspace   string      `json:"workspace"`
	Target      string      `json:"target"`
	Name        string      `json:"name"`
	State       string      `json:"state"` // running, done, stopped
	Done        int         `json:"done"`
	Total       int         `json:"total"`
	Passed      int         `json:"passed"` // sends without an error whose tests all passed
	Failed      int         `json:"failed"`
	TestsPassed int         `json:"tests_passed"`
	TestsFailed int         `json:"tests_failed"`
	Iterations  int         `json:"iterations"`
	At          int64       `json:"at"` // unix ms
	Ended       int64       `json:"ended,omitempty"`
	Note        string      `json:"note,omitempty"`
	Results     []RunResult `json:"results"`
}

// RunSummary is one row of GET /v1/api/runs.
type RunSummary struct {
	Run    string `json:"run"`
	Name   string `json:"name"`
	At     int64  `json:"at"`
	Passed int    `json:"passed"`
	Failed int    `json:"failed"`
	State  string `json:"state"`
}

type runState struct {
	mu     sync.Mutex
	rep    RunReport
	cancel context.CancelFunc
	done   chan struct{}
}

func (r *runState) snapshot() *RunReport {
	r.mu.Lock()
	defer r.mu.Unlock()
	c := r.rep
	c.Results = append([]RunResult{}, r.rep.Results...)
	return &c
}

type runTable struct {
	mu   sync.Mutex
	runs map[string]*runState
	ord  []string
	seq  int
}

func (t *runTable) add(id string, r *runState) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.runs == nil {
		t.runs = map[string]*runState{}
	}
	t.runs[id] = r
	t.ord = append(t.ord, id)
	for len(t.ord) > keepRunsInMem { // forget old finished runs (their reports stay on disk)
		old := t.runs[t.ord[0]]
		select {
		case <-old.done:
		default:
			return
		}
		delete(t.runs, t.ord[0])
		t.ord = t.ord[1:]
	}
}

func (t *runTable) get(id string) *runState {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.runs[id]
}

func (t *runTable) all() []*runState {
	t.mu.Lock()
	defer t.mu.Unlock()
	out := make([]*runState, 0, len(t.runs))
	for _, id := range t.ord {
		out = append(out, t.runs[id])
	}
	return out
}

func (t *runTable) stopWorkspace(ws string) {
	for _, r := range t.all() {
		r.mu.Lock()
		mine := r.rep.Workspace == ws
		r.mu.Unlock()
		if mine {
			r.cancel()
		}
	}
}

// nextRunID: r1, r2 … unique over the reports of every workspace.
func (m *Manager) nextRunID() string {
	m.runs.mu.Lock()
	defer m.runs.mu.Unlock()
	if m.runs.seq == 0 {
		entries, _ := os.ReadDir(m.opts.Root)
		for _, e := range entries {
			files, _ := os.ReadDir(filepath.Join(m.opts.Root, e.Name(), "runs"))
			for _, f := range files {
				if n, err := strconv.Atoi(strings.TrimSuffix(strings.TrimPrefix(f.Name(), "r"), ".json")); err == nil && n > m.runs.seq {
					m.runs.seq = n
				}
			}
		}
	}
	m.runs.seq++
	return "r" + strconv.Itoa(m.runs.seq)
}

type runStep struct{ id, name string }

// runList: the requests under id in tree order (only: just these requests, or those inside these folders).
func (m *Manager) runList(ws, id string, only []string) ([]runStep, string, error) {
	id, kind, err := m.existing(ws, id)
	if err != nil {
		return nil, "", err
	}
	keep := map[string]bool{}
	for _, o := range only {
		if c, err := cleanID(o); err == nil {
			keep[c] = true
		}
	}
	inOnly := func(rid string) bool {
		if len(keep) == 0 {
			return true
		}
		for p := rid; p != "." && p != "collections" && p != ""; p = parentDir(p) {
			if keep[p] {
				return true
			}
		}
		return false
	}
	var out []runStep
	var walk func(it Item)
	walk = func(it Item) {
		if it.Kind == "request" {
			if inOnly(it.ID) {
				out = append(out, runStep{it.ID, it.Name})
			}
			return
		}
		for _, c := range it.Children {
			walk(c)
		}
	}
	root := m.node(ws, id, 0)
	walk(root)
	if len(out) == 0 {
		if kind == "request" {
			return nil, "", fmt.Errorf("%s is not in only", id)
		}
		return nil, "", fmt.Errorf("%s has no requests to run", id)
	}
	return out, root.Name, nil
}

func parentDir(p string) string {
	if i := strings.LastIndexByte(p, '/'); i > 0 {
		return p[:i]
	}
	return ""
}

// LoadData reads a data file: a JSON array of objects, or CSV with a header row.
func LoadData(path string) ([]map[string]any, error) {
	st, err := os.Stat(path)
	if err != nil {
		return nil, fmt.Errorf("data file: %v", err)
	}
	if st.Size() > maxDataFile {
		return nil, fmt.Errorf("data file %s is bigger than %d MB", path, maxDataFile>>20)
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	b = bytes.TrimPrefix(b, []byte("\xef\xbb\xbf"))
	if t := bytes.TrimSpace(b); len(t) > 0 && (t[0] == '[' || strings.HasSuffix(strings.ToLower(path), ".json")) {
		var rows []map[string]any
		dec := json.NewDecoder(bytes.NewReader(t))
		dec.UseNumber()
		if err := dec.Decode(&rows); err != nil {
			return nil, fmt.Errorf("data file %s: a JSON list of objects is needed: %v", filepath.Base(path), err)
		}
		return rows, nil
	}
	r := csv.NewReader(bytes.NewReader(b))
	r.FieldsPerRecord = -1
	r.LazyQuotes = true
	recs, err := r.ReadAll()
	if err != nil {
		return nil, fmt.Errorf("data file %s: %v", filepath.Base(path), err)
	}
	if len(recs) == 0 {
		return nil, fmt.Errorf("data file %s is empty", filepath.Base(path))
	}
	head := recs[0]
	var rows []map[string]any
	for _, rec := range recs[1:] {
		if len(rec) == 1 && strings.TrimSpace(rec[0]) == "" {
			continue
		}
		row := map[string]any{}
		for i, h := range head {
			h = strings.TrimSpace(h)
			if h == "" {
				continue
			}
			if i < len(rec) {
				row[h] = rec[i]
			} else {
				row[h] = ""
			}
		}
		rows = append(rows, row)
	}
	return rows, nil
}

// StartRun starts a run and returns its id.
func (m *Manager) StartRun(in RunInput) (string, error) {
	m.mu.Lock()
	ws, err := m.ws(in.Workspace)
	var steps []runStep
	var name string
	if err == nil {
		steps, name, err = m.runList(ws, in.ID, in.Only)
	}
	if err == nil && in.Environment != nil && *in.Environment != "" {
		_, err = m.readEnv(ws, *in.Environment)
	}
	m.mu.Unlock()
	if err != nil {
		return "", err
	}
	data := in.Data
	if in.DataFile != "" {
		if data, err = LoadData(in.DataFile); err != nil {
			return "", err
		}
	}
	iters := max(in.Iterations, 1)
	if len(data) > iters {
		iters = len(data)
	}
	id := m.nextRunID()
	ctx, cancel := context.WithCancel(context.Background())
	r := &runState{cancel: cancel, done: make(chan struct{})}
	r.rep = RunReport{Run: id, Workspace: ws, Target: in.ID, Name: name, State: "running", Total: iters * len(steps), Iterations: iters,
		At: time.Now().UnixMilli(), Results: []RunResult{}}
	m.runs.add(id, r)
	go m.runLoop(ctx, r, in, ws, steps, data, iters)
	return id, nil
}

func (m *Manager) runLoop(ctx context.Context, r *runState, in RunInput, ws string, steps []runStep, data []map[string]any, iters int) {
	defer close(r.done)
	defer r.cancel()
	runtime := map[string]any{}
	sends := 0
	note := ""
	stopped := false
	first := true
outer:
	for it := 0; it < iters; it++ {
		var row map[string]any
		if len(data) > 0 {
			row = data[min(it, len(data)-1)]
		}
		for i := 0; i < len(steps); {
			if ctx.Err() != nil {
				stopped = true
				break outer
			}
			if sends >= maxRunSends {
				note = fmt.Sprintf("stopped after %d sends (setNextRequest loop?)", maxRunSends)
				break outer
			}
			if !first && in.DelayMs > 0 {
				t := time.NewTimer(time.Duration(min(in.DelayMs, 600000)) * time.Millisecond)
				select {
				case <-ctx.Done():
					t.Stop()
					stopped = true
					break outer
				case <-t.C:
				}
			}
			first = false
			st := steps[i]
			res, err := m.Send(ctx, SendInput{Workspace: ws, ID: st.id, Environment: in.Environment, History: true, Runtime: runtime, Data: row,
				Iteration: it, Iterations: iters, Run: r.rep.Run})
			sends++
			rr := RunResult{ID: st.id, Name: st.name, Iteration: it + 1, Tests: []TestResult{}}
			failed := false
			if err != nil {
				rr.Error = err.Error()
				failed = true
			} else {
				rr.Flow, rr.Status, rr.Ms, rr.Tests, rr.Error = res.Flow, res.Status, res.Ms, res.Tests, res.Error
				if res.Name != "" {
					rr.Name = res.Name
				}
				failed = res.Failed()
			}
			r.mu.Lock()
			r.rep.Results = append(r.rep.Results, rr)
			r.rep.Done++
			if r.rep.Done > r.rep.Total {
				r.rep.Total = r.rep.Done
			}
			if failed {
				r.rep.Failed++
			} else {
				r.rep.Passed++
			}
			for _, t := range rr.Tests {
				if t.OK {
					r.rep.TestsPassed++
				} else {
					r.rep.TestsFailed++
				}
			}
			r.mu.Unlock()
			if ctx.Err() != nil {
				stopped = true
				break outer
			}
			if failed && in.StopOnFail {
				note = "stopped at the first failure"
				break outer
			}
			if err == nil && res.NextSet {
				if res.Next == nil {
					break // setNextRequest(null): this iteration ends
				}
				j := findStep(steps, *res.Next)
				if j < 0 {
					note = fmt.Sprintf("setNextRequest(%q): no such request in this run", *res.Next)
					break
				}
				i = j
				continue
			}
			i++
		}
	}
	r.mu.Lock()
	r.rep.State = "done"
	if stopped {
		r.rep.State = "stopped"
	}
	r.rep.Note = note
	r.rep.Ended = time.Now().UnixMilli()
	r.rep.Total = r.rep.Done
	rep := r.rep
	rep.Results = append([]RunResult{}, r.rep.Results...)
	r.mu.Unlock()
	m.saveReport(ws, &rep)
}

func findStep(steps []runStep, name string) int {
	for i, s := range steps {
		if s.id == name {
			return i
		}
	}
	for i, s := range steps {
		if s.name == name {
			return i
		}
	}
	return -1
}

func (m *Manager) runsDir(ws string) string { return filepath.Join(m.wsDir(ws), "runs") }

func (m *Manager) saveReport(ws string, rep *RunReport) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if !m.HasWorkspace(ws) {
		return
	}
	dir := m.runsDir(ws)
	if err := writeJSON(filepath.Join(dir, rep.Run+".json"), rep); err != nil {
		m.opts.Logf("apis: run report: %v", err)
		return
	}
	entries, _ := os.ReadDir(dir)
	type rf struct {
		name string
		n    int
	}
	var list []rf
	for _, e := range entries {
		if n, err := strconv.Atoi(strings.TrimSuffix(strings.TrimPrefix(e.Name(), "r"), ".json")); err == nil {
			list = append(list, rf{e.Name(), n})
		}
	}
	sort.Slice(list, func(i, j int) bool { return list[i].n < list[j].n })
	for len(list) > keepReports {
		os.Remove(filepath.Join(dir, list[0].name))
		list = list[1:]
	}
}

func (m *Manager) loadReport(id string) (*RunReport, error) {
	if !strings.HasPrefix(id, "r") || strings.ContainsAny(id, `/\.`) {
		return nil, fmt.Errorf("no run %q", id)
	}
	ws, _ := m.Selected()
	cands := []string{ws}
	for _, w := range m.listWS() {
		if w.ID != ws {
			cands = append(cands, w.ID)
		}
	}
	for _, w := range cands {
		b, err := os.ReadFile(filepath.Join(m.runsDir(w), id+".json"))
		if err != nil {
			continue
		}
		var rep RunReport
		if err := json.Unmarshal(b, &rep); err != nil {
			return nil, err
		}
		if rep.Results == nil {
			rep.Results = []RunResult{}
		}
		return &rep, nil
	}
	return nil, fmt.Errorf("no run %q", id)
}

// Run returns a run's progress or report.
func (m *Manager) Run(id string) (*RunReport, error) {
	if r := m.runs.get(id); r != nil {
		return r.snapshot(), nil
	}
	return m.loadReport(id)
}

// WaitRun waits up to timeout for a run to end and returns its state.
func (m *Manager) WaitRun(ctx context.Context, id string, timeout time.Duration) (*RunReport, error) {
	r := m.runs.get(id)
	if r == nil {
		return m.loadReport(id)
	}
	t := time.NewTimer(timeout)
	defer t.Stop()
	select {
	case <-r.done:
	case <-t.C:
	case <-ctx.Done():
	}
	return r.snapshot(), nil
}

// StopRun stops a running run.
func (m *Manager) StopRun(id string) error {
	r := m.runs.get(id)
	if r == nil {
		if _, err := m.loadReport(id); err != nil {
			return err
		}
		return nil // already finished
	}
	r.cancel()
	select {
	case <-r.done:
	case <-time.After(5 * time.Second):
	}
	return nil
}

// Runs lists the workspace's runs, newest first (running ones and the reports).
func (m *Manager) Runs(ws string) ([]RunSummary, error) {
	m.mu.Lock()
	ws, err := m.ws(ws)
	m.mu.Unlock()
	if err != nil {
		return nil, err
	}
	seen := map[string]bool{}
	out := []RunSummary{}
	for _, r := range m.runs.all() {
		rep := r.snapshot()
		if rep.Workspace != ws {
			continue
		}
		seen[rep.Run] = true
		out = append(out, RunSummary{Run: rep.Run, Name: rep.Name, At: rep.At, Passed: rep.Passed, Failed: rep.Failed, State: rep.State})
	}
	entries, _ := os.ReadDir(m.runsDir(ws))
	for _, e := range entries {
		id := strings.TrimSuffix(e.Name(), ".json")
		if seen[id] || !strings.HasSuffix(e.Name(), ".json") {
			continue
		}
		b, err := os.ReadFile(filepath.Join(m.runsDir(ws), e.Name()))
		if err != nil {
			continue
		}
		var rep RunReport
		if json.Unmarshal(b, &rep) != nil {
			continue
		}
		out = append(out, RunSummary{Run: rep.Run, Name: rep.Name, At: rep.At, Passed: rep.Passed, Failed: rep.Failed, State: rep.State})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].At != out[j].At {
			return out[i].At > out[j].At
		}
		return out[i].Run > out[j].Run
	})
	return out, nil
}

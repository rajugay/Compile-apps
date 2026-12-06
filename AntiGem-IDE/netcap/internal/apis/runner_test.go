package apis

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func waitRun(t *testing.T, m *Manager, id string) *RunReport {
	t.Helper()
	rep, err := m.WaitRun(context.Background(), id, 20*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if rep.State == "running" {
		t.Fatalf("run %s still running: %+v", id, rep)
	}
	return rep
}

func runCollection(t *testing.T, m *Manager, base string) string {
	t.Helper()
	coll := mustSave(t, m, SaveInput{Kind: "collection", Data: js(map[string]any{"name": "Run",
		"variables": []Var{{Key: "base", Value: base, On: true}}})})
	mustSave(t, m, SaveInput{Kind: "request", Parent: strp(coll), Data: js(map[string]any{"name": "Login", "method": "POST", "url": "{{base}}/echo/login",
		"body":    map[string]any{"mode": "json", "raw": `{"user":"{{user}}","pass":"{{pass}}"}`},
		"scripts": map[string]any{"test": `pm.test("user", () => pm.expect(pm.iterationData.get("user")).to.be.a("string")); pm.variables.set("seen", (pm.variables.get("seen") || "") + pm.iterationData.get("user"));`}})})
	mustSave(t, m, SaveInput{Kind: "request", Parent: strp(coll), Data: js(map[string]any{"name": "Check", "url": "{{base}}/echo/{{user}}",
		"scripts": map[string]any{"test": `if (pm.iterationData.get("user") === "b") pm.test("b fails", () => pm.expect(1).to.equal(2));
pm.execution.setNextRequest("End");`}})})
	mustSave(t, m, SaveInput{Kind: "request", Parent: strp(coll), Data: js(map[string]any{"name": "Skip me", "url": "{{base}}/echo/skip"})})
	mustSave(t, m, SaveInput{Kind: "request", Parent: strp(coll), Data: js(map[string]any{"name": "End", "url": "{{base}}/echo/end-{{seen}}"})})
	return coll
}

func TestRunnerCSVAndSetNextRequest(t *testing.T) {
	srv := newEcho(t)
	m := newTestManager(t)
	coll := runCollection(t, m, srv.URL)
	data := filepath.Join(t.TempDir(), "users.csv")
	os.WriteFile(data, []byte("\xef\xbb\xbfuser,pass\na,1\nb,2\n\"c\",3\n"), 0o600)
	id, err := m.StartRun(RunInput{ID: coll, DataFile: data})
	if err != nil {
		t.Fatal(err)
	}
	rep := waitRun(t, m, id)
	if rep.State != "done" || rep.Iterations != 3 || rep.Done != 9 || rep.Total != 9 || rep.Failed != 1 || rep.Passed != 8 {
		t.Fatalf("report %+v", rep)
	}
	var names []string
	for _, r := range rep.Results {
		names = append(names, r.Name)
		if r.Iteration < 1 || r.Iteration > 3 || r.Status != 200 {
			t.Fatalf("result %+v", r)
		}
	}
	if strings.Join(names, ",") != "Login,Check,End,Login,Check,End,Login,Check,End" {
		t.Fatalf("order %v (Skip me must be skipped by setNextRequest)", names)
	}
	paths := strings.Join(srv.allPaths(), ",")
	for _, p := range []string{"/echo/a", "/echo/b", "/echo/c", "/echo/end-a", "/echo/end-ab", "/echo/end-abc"} { // pm.variables last the whole run
		if !strings.Contains(paths, p+",") && !strings.HasSuffix(paths, p) {
			t.Fatalf("paths %s: no %s", paths, p)
		}
	}
	if strings.Contains(paths, "skip") {
		t.Fatalf("skipped request was sent: %s", paths)
	}
	if s := srv.seen(); s.Path != "/echo/end-abc" {
		t.Fatalf("last %+v", s)
	}
	// the report on disk, the runs list
	if _, err := os.Stat(filepath.Join(m.Root(), "my-apis", "runs", id+".json")); err != nil {
		t.Fatal(err)
	}
	runs, err := m.Runs("")
	if err != nil || len(runs) != 1 || runs[0].Run != id || runs[0].Failed != 1 || runs[0].State != "done" {
		t.Fatalf("runs %+v %v", runs, err)
	}
	// a fresh manager (engine restart) still finds the report
	m2 := New(Options{Root: m.Root()})
	if r2, err := m2.Run(id); err != nil || r2.Done != 9 {
		t.Fatalf("report after restart: %+v %v", r2, err)
	}

	// stop at the first failure; inline data
	id, err = m.StartRun(RunInput{ID: coll, Data: []map[string]any{{"user": "a"}, {"user": "b"}, {"user": "c"}}, StopOnFail: true})
	if err != nil {
		t.Fatal(err)
	}
	rep = waitRun(t, m, id)
	if rep.Done != 5 || rep.Failed != 1 || rep.Note == "" {
		t.Fatalf("stop on fail: %+v", rep)
	}
	// only one request, two iterations
	id, err = m.StartRun(RunInput{ID: coll, Iterations: 2, Only: []string{coll + "/skip-me.request.json"}})
	if err != nil {
		t.Fatal(err)
	}
	if rep = waitRun(t, m, id); rep.Done != 2 || rep.Results[0].Name != "Skip me" {
		t.Fatalf("only: %+v", rep)
	}
	// setNextRequest(null) ends the iteration
	stop := mustSave(t, m, SaveInput{Kind: "collection", Data: js(map[string]any{"name": "Stops"})})
	mustSave(t, m, SaveInput{Kind: "request", Parent: strp(stop), Data: js(map[string]any{"name": "One", "url": srv.URL + "/echo/one",
		"scripts": map[string]any{"test": "postman.setNextRequest(null)"}})})
	mustSave(t, m, SaveInput{Kind: "request", Parent: strp(stop), Data: js(map[string]any{"name": "Two", "url": srv.URL + "/echo/two"})})
	id, _ = m.StartRun(RunInput{ID: stop, Iterations: 2})
	if rep = waitRun(t, m, id); rep.Done != 2 || rep.Results[1].Name != "One" {
		t.Fatalf("setNextRequest(null): %+v", rep)
	}
}

func TestRunnerStopAndDelay(t *testing.T) {
	srv := newEcho(t)
	m := newTestManager(t)
	coll := runCollection(t, m, srv.URL)
	id, err := m.StartRun(RunInput{ID: coll, Iterations: 50, DelayMs: 200})
	if err != nil {
		t.Fatal(err)
	}
	time.Sleep(300 * time.Millisecond)
	rep, err := m.Run(id)
	if err != nil || rep.State != "running" || rep.Total != 200 { // 4 requests × 50 (known only as they run: setNextRequest skips one)
		t.Fatalf("while running: %+v %v", rep, err)
	}
	if err := m.StopRun(id); err != nil {
		t.Fatal(err)
	}
	rep = waitRun(t, m, id)
	if rep.State != "stopped" || rep.Done == 0 || rep.Done > 4 {
		t.Fatalf("stopped: %+v", rep)
	}
	if _, err := m.StartRun(RunInput{ID: coll + "/nope"}); err == nil {
		t.Fatal("a run of a missing item started")
	}
	if _, err := m.StartRun(RunInput{ID: coll, DataFile: filepath.Join(t.TempDir(), "none.csv")}); err == nil {
		t.Fatal("a missing data file was accepted")
	}
}

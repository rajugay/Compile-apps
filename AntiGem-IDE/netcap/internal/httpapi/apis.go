package httpapi

import (
	"encoding/json"
	"errors"
	"net/http"
	"strconv"

	"antigem/netcap/internal/apis"
)

// The APIs tab's routes under /v1/api/ (docs/network_interceptor/10-apis.md). Every route takes an optional
// workspace (query for GET, body field for POST; "" = the selected one). Errors are {"error": "…"}.

func (a *API) apiRoutes(mux *http.ServeMux) {
	routes := map[string]http.HandlerFunc{
		"/v1/api/workspaces":     a.apiWorkspaces,
		"/v1/api/tree":           a.get(a.apiTree),
		"/v1/api/item":           a.apiItem,
		"/v1/api/item/delete":    a.post(a.apiItemDelete),
		"/v1/api/item/duplicate": a.post(a.apiItemDuplicate),
		"/v1/api/item/move":      a.post(a.apiItemMove),
		"/v1/api/envs":           a.apiEnvs,
		"/v1/api/send":           a.post(a.apiSend),
		"/v1/api/history":        a.get(a.apiHistory),
		"/v1/api/history/clear":  a.post(a.apiHistoryClear),
		"/v1/api/run":            a.apiRun,
		"/v1/api/run/stop":       a.post(a.apiRunStop),
		"/v1/api/runs":           a.get(a.apiRuns),
		"/v1/api/import":         a.post(a.apiImport),
		"/v1/api/export":         a.post(a.apiExport),
		"/v1/api/from_flow":      a.post(a.apiFromFlow),
	}
	for path, h := range routes {
		mux.HandleFunc(path, a.authF(h))
	}
}

const importBody = 80 << 20

func qWS(r *http.Request) string { return r.URL.Query().Get("workspace") }

func (a *API) getOrPost(get, post jsonHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		switch r.Method {
		case http.MethodGet, http.MethodHead:
			a.serve(w, r, get)
		case http.MethodPost:
			a.serve(w, r, post)
		default:
			writeErr(w, httpError{http.StatusMethodNotAllowed, errors.New("use GET or POST")})
		}
	}
}

// ---- workspaces, tree, items ----

func (a *API) apiWorkspaces(w http.ResponseWriter, r *http.Request) {
	a.getOrPost(func(r *http.Request) (any, error) {
		list, err := a.Svc.APIs.Workspaces()
		if err != nil {
			return nil, err
		}
		return map[string]any{"workspaces": nonNil(list)}, nil
	}, func(r *http.Request) (any, error) {
		var in struct{ Action, ID, Name string }
		if err := readJSON(r, &in, smallBody); err != nil {
			return nil, err
		}
		list, err := a.Svc.APIs.WorkspaceAction(in.Action, in.ID, in.Name)
		if err != nil {
			return nil, err
		}
		return map[string]any{"workspaces": nonNil(list)}, nil
	})(w, r)
}

func nonNil[T any](list []T) []T {
	if list == nil {
		return []T{}
	}
	return list
}

func (a *API) apiTree(r *http.Request) (any, error) { return a.Svc.APIs.Tree(qWS(r)) }

func (a *API) apiItem(w http.ResponseWriter, r *http.Request) {
	a.getOrPost(func(r *http.Request) (any, error) {
		id := r.URL.Query().Get("id")
		if id == "" {
			return nil, bad("give id")
		}
		return a.Svc.APIs.GetItem(qWS(r), id)
	}, func(r *http.Request) (any, error) {
		var in struct {
			Workspace string          `json:"workspace"`
			ID        string          `json:"id"`
			Parent    *string         `json:"parent"`
			Kind      string          `json:"kind"`
			Data      json.RawMessage `json:"data"`
			Merge     bool            `json:"merge"`
		}
		if err := readJSON(r, &in, bigBody); err != nil {
			return nil, err
		}
		return a.Svc.APIs.SaveItem(in.Workspace, apis.SaveInput{ID: in.ID, Parent: in.Parent, Kind: in.Kind, Data: in.Data, Merge: in.Merge})
	})(w, r)
}

type apiIDIn struct {
	Workspace string `json:"workspace"`
	ID        string `json:"id"`
	To        string `json:"to"`
	Index     *int   `json:"index"`
}

func (a *API) readID(r *http.Request) (*apiIDIn, error) {
	var in apiIDIn
	if err := readJSON(r, &in, smallBody); err != nil {
		return nil, err
	}
	if in.ID == "" {
		return nil, bad("give id")
	}
	return &in, nil
}

func (a *API) apiItemDelete(r *http.Request) (any, error) {
	in, err := a.readID(r)
	if err != nil {
		return nil, err
	}
	if err := a.Svc.APIs.DeleteItem(in.Workspace, in.ID); err != nil {
		return nil, err
	}
	return map[string]any{"ok": true}, nil
}

func (a *API) apiItemDuplicate(r *http.Request) (any, error) {
	in, err := a.readID(r)
	if err != nil {
		return nil, err
	}
	id, err := a.Svc.APIs.DuplicateItem(in.Workspace, in.ID)
	if err != nil {
		return nil, err
	}
	return map[string]any{"id": id}, nil
}

func (a *API) apiItemMove(r *http.Request) (any, error) {
	in, err := a.readID(r)
	if err != nil {
		return nil, err
	}
	if in.To == "" {
		return nil, bad("give to (a collection or folder id)")
	}
	index := -1
	if in.Index != nil {
		index = *in.Index
	}
	id, err := a.Svc.APIs.MoveItem(in.Workspace, in.ID, in.To, index)
	if err != nil {
		return nil, err
	}
	return map[string]any{"id": id}, nil
}

// ---- environments ----

func (a *API) apiEnvs(w http.ResponseWriter, r *http.Request) {
	a.getOrPost(func(r *http.Request) (any, error) {
		return a.Svc.APIs.Envs(qWS(r))
	}, func(r *http.Request) (any, error) {
		var in struct {
			Workspace string          `json:"workspace"`
			Action    string          `json:"action"`
			ID        string          `json:"id"`
			Data      json.RawMessage `json:"data"`
		}
		if err := readJSON(r, &in, smallBody); err != nil {
			return nil, err
		}
		envs, id, err := a.Svc.APIs.EnvAction(in.Workspace, in.Action, in.ID, in.Data)
		if err != nil {
			return nil, err
		}
		return struct {
			*apis.Envs
			ID string `json:"id,omitempty"`
		}{envs, id}, nil
	})(w, r)
}

// ---- sending, history ----

func (a *API) apiSend(r *http.Request) (any, error) {
	var in struct {
		Workspace   string          `json:"workspace"`
		ID          string          `json:"id"`
		Request     json.RawMessage `json:"request"`
		Environment *string         `json:"environment"`
		History     *bool           `json:"history"`
	}
	if err := readJSON(r, &in, bigBody); err != nil {
		return nil, err
	}
	return a.Svc.APIs.Send(r.Context(), apis.SendInput{Workspace: in.Workspace, ID: in.ID, Request: in.Request, Environment: in.Environment,
		History: in.History == nil || *in.History})
}

func (a *API) apiHistory(r *http.Request) (any, error) {
	before, _ := strconv.ParseInt(r.URL.Query().Get("before"), 10, 64)
	sess, list, err := a.Svc.APIHistory(qWS(r), qInt(r, "limit", 200), before)
	if err != nil {
		return nil, err
	}
	return map[string]any{"session": sess, "history": list}, nil
}

func (a *API) apiHistoryClear(r *http.Request) (any, error) {
	var in struct {
		Workspace string `json:"workspace"`
	}
	if err := readJSON(r, &in, smallBody); err != nil {
		return nil, err
	}
	n, err := a.Svc.APIHistoryClear(in.Workspace)
	if err != nil {
		return nil, err
	}
	return map[string]any{"ok": true, "deleted": n}, nil
}

// ---- runner ----

func (a *API) apiRun(w http.ResponseWriter, r *http.Request) {
	a.getOrPost(func(r *http.Request) (any, error) {
		id := r.URL.Query().Get("run")
		if id == "" {
			return nil, bad("give run")
		}
		return a.Svc.APIs.Run(id)
	}, func(r *http.Request) (any, error) {
		var in struct {
			Workspace   string           `json:"workspace"`
			ID          string           `json:"id"`
			Environment *string          `json:"environment"`
			Iterations  int              `json:"iterations"`
			Data        []map[string]any `json:"data"`
			DataFile    string           `json:"data_file"`
			DelayMs     int              `json:"delay_ms"`
			StopOnFail  bool             `json:"stop_on_fail"`
			Only        []string         `json:"only"`
		}
		if err := readJSON(r, &in, bigBody); err != nil {
			return nil, err
		}
		if in.ID == "" {
			return nil, bad("give id (a collection, folder or request)")
		}
		run, err := a.Svc.APIs.StartRun(apis.RunInput{Workspace: in.Workspace, ID: in.ID, Environment: in.Environment, Iterations: in.Iterations,
			Data: in.Data, DataFile: in.DataFile, DelayMs: in.DelayMs, StopOnFail: in.StopOnFail, Only: in.Only})
		if err != nil {
			return nil, err
		}
		return map[string]any{"run": run}, nil
	})(w, r)
}

func (a *API) apiRunStop(r *http.Request) (any, error) {
	var in struct {
		Run string `json:"run"`
	}
	if err := readJSON(r, &in, smallBody); err != nil {
		return nil, err
	}
	if in.Run == "" {
		return nil, bad("give run")
	}
	if err := a.Svc.APIs.StopRun(in.Run); err != nil {
		return nil, err
	}
	return a.Svc.APIs.Run(in.Run)
}

func (a *API) apiRuns(r *http.Request) (any, error) {
	list, err := a.Svc.APIs.Runs(qWS(r))
	if err != nil {
		return nil, err
	}
	return map[string]any{"runs": list}, nil
}

// ---- import, export, Traffic → APIs ----

func (a *API) apiImport(r *http.Request) (any, error) {
	var in struct {
		Workspace string `json:"workspace"`
		Format    string `json:"format"`
		Text      string `json:"text"`
		File      string `json:"file"`
		Into      string `json:"into"`
	}
	if err := readJSON(r, &in, importBody); err != nil {
		return nil, err
	}
	return a.Svc.APIs.Import(apis.ImportInput{Workspace: in.Workspace, Format: in.Format, Text: in.Text, File: in.File, Into: in.Into})
}

func (a *API) apiExport(r *http.Request) (any, error) {
	var in struct {
		Workspace string `json:"workspace"`
		ID        string `json:"id"`
		Format    string `json:"format"`
	}
	if err := readJSON(r, &in, smallBody); err != nil {
		return nil, err
	}
	if in.ID == "" {
		return nil, bad("give id")
	}
	return a.Svc.APIs.Export(r.Context(), in.Workspace, in.ID, in.Format)
}

func (a *API) apiFromFlow(r *http.Request) (any, error) {
	var in struct {
		Workspace string `json:"workspace"`
		Flow      flexID `json:"flow"`
		Session   string `json:"session"`
		Into      string `json:"into"`
		Name      string `json:"name"`
	}
	if err := readJSON(r, &in, smallBody); err != nil {
		return nil, err
	}
	if in.Flow == "" {
		return nil, bad("give flow")
	}
	id, err := a.Svc.APIFromFlow(in.Workspace, in.Session, string(in.Flow), in.Into, in.Name)
	if err != nil {
		return nil, err
	}
	return map[string]any{"id": id}, nil
}

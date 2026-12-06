// Package apis is the engine side of the APIs tab, a Postman-style API client: workspaces of collections, folders
// and requests kept as plain JSON files (so agents and git can use them), environments, sending with variables,
// auth and pm.* scripts, the runner, and import / export. Sends are recorded by the service layer (Transport) in
// the workspace's own history store. Design: docs/network_interceptor/10-apis.md.
package apis

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"sync"
)

const (
	defaultWorkspace     = "my-apis"
	defaultWorkspaceName = "My APIs"
	myRequestsName       = "My requests"
	requestSuffix        = ".request.json"
	maxDepth             = 32
)

// Options to make a Manager.
type Options struct {
	Root      string    // ~/.antigem/apis
	Transport Transport // sends (and records) requests; nil = a plain client that records nothing
	// BeforeWorkspaceDelete is called before a workspace folder is removed (the service closes its history store).
	BeforeWorkspaceDelete func(ws string)
	Logf                  func(string, ...any)
}

// Manager keeps the files and runs sends and runs. Every call reads the files again (agents may edit them).
type Manager struct {
	opts   Options
	mu     sync.Mutex // file changes (and the reads that go with them)
	tokens tokenCache
	runs   runTable
}

// New makes a manager (the root folder is created on first use).
func New(o Options) *Manager {
	if o.Logf == nil {
		o.Logf = func(string, ...any) {}
	}
	if o.Transport == nil {
		o.Transport = directTransport{}
	}
	return &Manager{opts: o}
}

// Root is the APIs folder.
func (m *Manager) Root() string { return m.opts.Root }

// SetTransport replaces the transport (the service sets its own after New).
func (m *Manager) SetTransport(t Transport) { m.opts.Transport = t }

func (m *Manager) wsDir(ws string) string { return filepath.Join(m.opts.Root, ws) }

// ---- workspaces ----

// WorkspaceInfo is one row of GET /v1/api/workspaces.
type WorkspaceInfo struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Selected bool   `json:"selected"`
}

var reservedWS = map[string]bool{"files": true, "tmp": true, "state": true, "exports": true}

func validWSID(id string) bool {
	return id != "" && !strings.ContainsAny(id, `/\`) && !hidden(id) && id != ".." && !reservedWS[id]
}

func (m *Manager) listWS() []WorkspaceInfo {
	entries, _ := os.ReadDir(m.opts.Root)
	var out []WorkspaceInfo
	for _, e := range entries {
		if !e.IsDir() || !validWSID(e.Name()) {
			continue
		}
		o, err := readObject(filepath.Join(m.opts.Root, e.Name(), "workspace.json"))
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			o = newObject()
		}
		name := o.str("name")
		if name == "" {
			name = e.Name()
		}
		out = append(out, WorkspaceInfo{ID: e.Name(), Name: name})
	}
	sort.Slice(out, func(i, j int) bool { return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name) })
	return out
}

func (m *Manager) statePath() string { return filepath.Join(m.opts.Root, "state.json") }

// selectedLocked returns the selected workspace, making the default one when there is none (m.mu held).
func (m *Manager) selectedLocked() (string, []WorkspaceInfo, error) {
	list := m.listWS()
	if len(list) == 0 {
		if err := m.createWS(defaultWorkspace, defaultWorkspaceName); err != nil {
			return "", nil, err
		}
		list = m.listWS()
	}
	sel := ""
	if o, err := readObject(m.statePath()); err == nil {
		sel = o.str("workspace")
	}
	found := false
	for _, w := range list {
		if w.ID == sel {
			found = true
		}
	}
	if !found && len(list) > 0 {
		sel = list[0].ID
		for _, w := range list {
			if w.ID == defaultWorkspace {
				sel = w.ID
			}
		}
		_ = m.setSelected(sel)
	}
	for i := range list {
		list[i].Selected = list[i].ID == sel
	}
	return sel, list, nil
}

func (m *Manager) setSelected(ws string) error {
	return patchFile(m.statePath(), func(o *object) error { o.set("workspace", ws); return nil })
}

func (m *Manager) createWS(id, name string) error {
	dir := m.wsDir(id)
	if err := os.MkdirAll(filepath.Join(dir, "collections"), 0o700); err != nil {
		return err
	}
	_ = os.MkdirAll(filepath.Join(dir, "environments"), 0o700)
	return writeJSON(filepath.Join(dir, "workspace.json"), WorkspaceFile{Name: name, Globals: []Var{}})
}

// Selected is the selected workspace (made when there is none).
func (m *Manager) Selected() (string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, _, err := m.selectedLocked()
	return ws, err
}

// Workspaces lists the workspaces.
func (m *Manager) Workspaces() ([]WorkspaceInfo, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	_, list, err := m.selectedLocked()
	return list, err
}

// WorkspaceAction: create (name; the new one is selected), rename (id, name; the id stays), delete (id), select (id).
func (m *Manager) WorkspaceAction(action, id, name string) ([]WorkspaceInfo, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	name = strings.TrimSpace(name)
	switch action {
	case "create":
		if name == "" {
			return nil, errors.New("give the new workspace's name")
		}
		base := slug(name, "workspace")
		if reservedWS[base] {
			base += "-ws"
		}
		_ = os.MkdirAll(m.opts.Root, 0o700)
		wid := unique(m.opts.Root, base, "", "")
		if err := m.createWS(wid, name); err != nil {
			return nil, err
		}
		if err := m.setSelected(wid); err != nil {
			return nil, err
		}
	case "rename":
		if err := m.checkWS(id); err != nil {
			return nil, err
		}
		if name == "" {
			return nil, errors.New("give the name")
		}
		if err := patchFile(filepath.Join(m.wsDir(id), "workspace.json"), func(o *object) error { o.set("name", name); return nil }); err != nil {
			return nil, err
		}
	case "delete":
		if err := m.checkWS(id); err != nil {
			return nil, err
		}
		m.runs.stopWorkspace(id)
		if m.opts.BeforeWorkspaceDelete != nil {
			m.opts.BeforeWorkspaceDelete(id)
		}
		if err := os.RemoveAll(m.wsDir(id)); err != nil {
			return nil, err
		}
	case "select":
		if err := m.checkWS(id); err != nil {
			return nil, err
		}
		if err := m.setSelected(id); err != nil {
			return nil, err
		}
	default:
		return nil, errors.New("action is create, rename, delete or select")
	}
	_, list, err := m.selectedLocked()
	return list, err
}

func (m *Manager) checkWS(id string) error {
	if !validWSID(id) || !exists(filepath.Join(m.wsDir(id), "workspace.json")) {
		return fmt.Errorf("no workspace %q", id)
	}
	return nil
}

// HasWorkspace reports whether a workspace exists (the service opens its history store).
func (m *Manager) HasWorkspace(id string) bool { return m.checkWS(id) == nil }

// HistoryDir is a workspace's history store folder.
func (m *Manager) HistoryDir(ws string) string { return filepath.Join(m.wsDir(ws), "history") }

// WithWorkspace runs fn while the workspace can't be deleted (an error when it doesn't exist; "" = the selected
// one). fn gets the workspace's id.
func (m *Manager) WithWorkspace(ws string, fn func(ws string) error) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return err
	}
	return fn(ws)
}

// SaveFile writes data to the workspace's files/ folder (bodies saved from captured traffic) and returns its path.
func (m *Manager) SaveFile(ws, name string, data []byte) (string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return "", err
	}
	dir := filepath.Join(m.wsDir(ws), "files")
	ext := filepath.Ext(name)
	p := filepath.Join(dir, unique(dir, slug(strings.TrimSuffix(name, ext), "body"), ext, ""))
	if err := writeAtomic(p, data); err != nil {
		return "", err
	}
	return p, nil
}

// WorkspaceName returns a workspace's display name.
func (m *Manager) WorkspaceName(ws string) string {
	if o, err := readObject(filepath.Join(m.wsDir(ws), "workspace.json")); err == nil && o.str("name") != "" {
		return o.str("name")
	}
	return ws
}

func (m *Manager) readWorkspace(ws string) (*WorkspaceFile, error) {
	o, err := readObject(filepath.Join(m.wsDir(ws), "workspace.json"))
	if err != nil {
		return nil, err
	}
	var w WorkspaceFile
	if err := o.decode(&w); err != nil {
		return nil, fmt.Errorf("workspace.json: %v", err)
	}
	if w.Name == "" {
		w.Name = ws
	}
	return &w, nil
}

// ws picks the workspace: the given one or the selected one (m.mu held).
func (m *Manager) ws(given string) (string, error) {
	if given != "" {
		return given, m.checkWS(given)
	}
	ws, _, err := m.selectedLocked()
	return ws, err
}

// ---- ids and paths ----

// cleanID checks an item id (a path relative to the workspace, e.g. collections/shop/auth/login.request.json).
func cleanID(id string) (string, error) {
	id = strings.Trim(strings.TrimSpace(filepath.ToSlash(id)), "/")
	id = strings.TrimPrefix(id, "./")
	if id == "" {
		return "", errors.New("give id")
	}
	if !strings.HasPrefix(id, "collections/") {
		id = "collections/" + id
	}
	if path.Clean(id) != id || !filepath.IsLocal(id) {
		return "", fmt.Errorf("bad id %q", id)
	}
	parts := strings.Split(id, "/")
	if len(parts) < 2 {
		return "", fmt.Errorf("bad id %q", id)
	}
	for _, p := range parts {
		if p == "" || hidden(p) {
			return "", fmt.Errorf("bad id %q", id)
		}
	}
	return id, nil
}

func kindOf(id string) string {
	if strings.HasSuffix(id, requestSuffix) {
		return "request"
	}
	if strings.Count(id, "/") == 1 {
		return "collection"
	}
	return "folder"
}

func metaName(kind string) string {
	if kind == "collection" {
		return "collection.json"
	}
	return "folder.json"
}

func parentID(id string) string {
	if kindOf(id) == "collection" {
		return ""
	}
	return path.Dir(id)
}

func (m *Manager) abs(ws, id string) string {
	return filepath.Join(m.wsDir(ws), filepath.FromSlash(id))
}

// existing checks that the item is there and returns its kind.
func (m *Manager) existing(ws, id string) (string, string, error) {
	id, err := cleanID(id)
	if err != nil {
		return "", "", err
	}
	kind := kindOf(id)
	p := m.abs(ws, id)
	if kind == "request" {
		if st, err := os.Stat(p); err != nil || st.IsDir() {
			return "", "", fmt.Errorf("no request %s", id)
		}
	} else if !isDir(p) {
		return "", "", fmt.Errorf("no %s %s", kind, id)
	}
	return id, kind, nil
}

// ---- containers and their order ----

func (m *Manager) readContainer(ws, id string) (*Container, *object, error) {
	kind := kindOf(id)
	p := filepath.Join(m.abs(ws, id), metaName(kind))
	o, err := readObject(p)
	if errors.Is(err, os.ErrNotExist) {
		o, err = newObject(), nil
	}
	if err != nil {
		return &Container{Name: path.Base(id)}, newObject(), err
	}
	var c Container
	if err := o.decode(&c); err != nil {
		return &Container{Name: path.Base(id)}, o, fmt.Errorf("%s: %v", metaName(kind), err)
	}
	if c.Name == "" {
		c.Name = path.Base(id)
	}
	return &c, o, nil
}

// children lists a container's child names (folder names, request file names) in its order: the listed ones first,
// then the others alphabetically (so files added by hand show).
func childNames(dir string, order []string) []string {
	entries, _ := os.ReadDir(dir)
	present := map[string]bool{}
	var rest []string
	for _, e := range entries {
		n := e.Name()
		if hidden(n) {
			continue
		}
		if e.IsDir() || (e.Type().IsRegular() && strings.HasSuffix(n, requestSuffix)) {
			present[n] = true
			rest = append(rest, n)
		}
	}
	var out []string
	used := map[string]bool{}
	for _, n := range order {
		if present[n] && !used[n] {
			out = append(out, n)
			used[n] = true
		}
	}
	sort.Slice(rest, func(i, j int) bool { return strings.ToLower(rest[i]) < strings.ToLower(rest[j]) })
	for _, n := range rest {
		if !used[n] {
			out = append(out, n)
		}
	}
	return out
}

func (m *Manager) orderOf(ws, cid string) []string {
	c, _, _ := m.readContainer(ws, cid)
	return childNames(m.abs(ws, cid), c.Order)
}

func (m *Manager) setOrder(ws, cid string, names []string) error {
	kind := kindOf(cid)
	p := filepath.Join(m.abs(ws, cid), metaName(kind))
	return patchFile(p, func(o *object) error {
		if !o.has("name") {
			o.set("name", path.Base(cid))
		}
		o.set("order", names)
		return nil
	})
}

func insertAt(list []string, name string, index int) []string {
	if index < 0 || index > len(list) {
		index = len(list)
	}
	out := append([]string(nil), list[:index]...)
	out = append(out, name)
	return append(out, list[index:]...)
}

func without(list []string, name string) []string {
	var out []string
	for _, x := range list {
		if x != name {
			out = append(out, x)
		}
	}
	return out
}

// ---- tree ----

// Item is one node of the tree.
type Item struct {
	ID       string `json:"id"`
	Kind     string `json:"kind"`
	Name     string `json:"name"`
	Method   string `json:"method,omitempty"`
	URL      string `json:"url,omitempty"`
	Error    string `json:"error,omitempty"`
	Children []Item `json:"children,omitempty"`
}

// Tree is GET /v1/api/tree.
type Tree struct {
	Workspace     string `json:"workspace"`
	WorkspaceName string `json:"workspace_name"`
	Environment   string `json:"environment"`
	Items         []Item `json:"items"`
}

// Tree returns the workspace's collections → folders → requests.
func (m *Manager) Tree(ws string) (*Tree, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return nil, err
	}
	w, err := m.readWorkspace(ws)
	if err != nil {
		return nil, err
	}
	t := &Tree{Workspace: ws, WorkspaceName: w.Name, Environment: w.Environment, Items: []Item{}}
	if t.Environment != "" && !exists(m.envPath(ws, t.Environment)) {
		t.Environment = ""
	}
	t.Items = m.collections(ws)
	return t, nil
}

func (m *Manager) collections(ws string) []Item {
	entries, _ := os.ReadDir(filepath.Join(m.wsDir(ws), "collections"))
	out := []Item{}
	for _, e := range entries {
		if !e.IsDir() || hidden(e.Name()) {
			continue
		}
		out = append(out, m.node(ws, "collections/"+e.Name(), 0))
	}
	sort.SliceStable(out, func(i, j int) bool { return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name) })
	return out
}

func (m *Manager) node(ws, id string, depth int) Item {
	kind := kindOf(id)
	it := Item{ID: id, Kind: kind}
	if kind == "request" {
		r, err := m.readRequest(ws, id)
		it.Name = strings.TrimSuffix(path.Base(id), requestSuffix)
		if err != nil {
			it.Error = err.Error()
			return it
		}
		if r.Name != "" {
			it.Name = r.Name
		}
		it.Method, it.URL = r.Method, r.URL
		return it
	}
	c, _, err := m.readContainer(ws, id)
	it.Name = c.Name
	if err != nil {
		it.Error = err.Error()
	}
	if depth >= maxDepth {
		return it
	}
	for _, n := range childNames(m.abs(ws, id), c.Order) {
		it.Children = append(it.Children, m.node(ws, id+"/"+n, depth+1))
	}
	return it
}

func (m *Manager) readRequest(ws, id string) (*Request, error) {
	b, err := os.ReadFile(m.abs(ws, id))
	if err != nil {
		return nil, err
	}
	var r Request
	if err := json.Unmarshal(b, &r); err != nil {
		return nil, fmt.Errorf("%s: %v", path.Base(id), err)
	}
	return &r, nil
}

// ---- items ----

// ItemData is GET /v1/api/item.
type ItemData struct {
	ID   string          `json:"id"`
	Kind string          `json:"kind"`
	Data json.RawMessage `json:"data"`
}

// GetItem returns an item's file.
func (m *Manager) GetItem(ws, id string) (*ItemData, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return nil, err
	}
	id, kind, err := m.existing(ws, id)
	if err != nil {
		return nil, err
	}
	var o *object
	if kind == "request" {
		if o, err = readObject(m.abs(ws, id)); err != nil {
			return nil, err
		}
	} else {
		if _, o, err = m.readContainer(ws, id); err != nil {
			return nil, err
		}
		if !o.has("name") {
			o.set("name", path.Base(id))
		}
	}
	return &ItemData{ID: id, Kind: kind, Data: o.compact()}, nil
}

// SaveInput is POST /v1/api/item.
type SaveInput struct {
	ID     string
	Parent *string // creating: "" = top (collections; requests go into "My requests")
	Kind   string
	Data   json.RawMessage
	Merge  bool // update only the keys given (agents); else the data replaces the file (the GUI)
}

// SaveItem creates or updates a collection, folder or request. A changed name renames the file (the id changes).
func (m *Manager) SaveItem(ws string, in SaveInput) (*ItemData, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return nil, err
	}
	data, err := parseObject(in.Data)
	if err != nil {
		return nil, fmt.Errorf("data: %v", err)
	}
	if in.ID == "" {
		return m.create(ws, in, data)
	}
	id, kind, err := m.existing(ws, in.ID)
	if err != nil {
		return nil, err
	}
	if in.Kind != "" && in.Kind != kind {
		return nil, fmt.Errorf("%s is a %s, not a %s", id, kind, in.Kind)
	}
	file := m.abs(ws, id)
	if kind != "request" {
		file = filepath.Join(file, metaName(kind))
	}
	old, err := readObject(file)
	if errors.Is(err, os.ErrNotExist) {
		old, err = newObject(), nil
	}
	if err != nil && !in.Merge {
		old = newObject() // a broken file is simply replaced
	} else if err != nil {
		return nil, err
	}
	next := data
	if in.Merge {
		next = old
		next.merge(data)
	} else if kind != "request" && !data.has("order") && old.has("order") {
		next.setRaw("order", old.raw("order"))
	}
	if err := validate(kind, next); err != nil {
		return nil, err
	}
	oldName := old.str("name")
	if oldName == "" {
		oldName = path.Base(id)
	}
	if next.str("name") == "" {
		next.set("name", oldName)
	}
	if err := writeAtomic(file, next.pretty()); err != nil {
		return nil, err
	}
	newID := id
	if name := next.str("name"); name != oldName {
		if newID, err = m.renameTo(ws, id, kind, name); err != nil {
			return nil, err
		}
	}
	return &ItemData{ID: newID, Kind: kind, Data: next.compact()}, nil
}

func validate(kind string, o *object) error {
	var err error
	if kind == "request" {
		var r Request
		err = o.decode(&r)
		if err == nil && r.Body != nil {
			switch r.Body.Mode {
			case "", "none", "json", "raw", "urlencoded", "multipart", "file", "graphql":
			default:
				return fmt.Errorf("body mode %q: use none, json, raw, urlencoded, multipart, file or graphql", r.Body.Mode)
			}
		}
		if err == nil && r.Auth != nil {
			err = checkAuth(r.Auth)
		}
	} else {
		var c Container
		err = o.decode(&c)
		if err == nil && c.Auth != nil {
			err = checkAuth(c.Auth)
		}
	}
	if err != nil {
		return fmt.Errorf("data: %v", err)
	}
	return nil
}

func checkAuth(a *Auth) error {
	switch a.Type {
	case "", "inherit", "none", "bearer", "basic", "apikey", "oauth2_cc":
		return nil
	}
	return fmt.Errorf("auth type %q: use inherit, none, bearer, basic, apikey or oauth2_cc", a.Type)
}

func defaultName(kind string) string {
	switch kind {
	case "collection":
		return "New collection"
	case "folder":
		return "New folder"
	}
	return "New request"
}

func (m *Manager) create(ws string, in SaveInput, data *object) (*ItemData, error) {
	kind := in.Kind
	if kind == "" {
		kind = "request"
	}
	if kind != "collection" && kind != "folder" && kind != "request" {
		return nil, errors.New("kind is collection, folder or request")
	}
	if err := validate(kind, data); err != nil {
		return nil, err
	}
	name := strings.TrimSpace(data.str("name"))
	if name == "" {
		name = defaultName(kind)
	}
	data.set("name", name)
	parent := ""
	if in.Parent != nil {
		parent = strings.TrimSpace(*in.Parent)
	}
	if kind == "collection" {
		id, err := m.newCollection(ws, data)
		if err != nil {
			return nil, err
		}
		return &ItemData{ID: id, Kind: kind, Data: data.compact()}, nil
	}
	if parent == "" {
		if kind == "folder" {
			return nil, errors.New("a folder needs a parent: a collection or folder id")
		}
		var err error
		if parent, err = m.myRequests(ws); err != nil {
			return nil, err
		}
	}
	pid, pkind, err := m.existing(ws, parent)
	if err != nil {
		return nil, err
	}
	if pkind == "request" {
		return nil, fmt.Errorf("the parent %s is a request: give a collection or folder", pid)
	}
	dir := m.abs(ws, pid)
	var child string
	if kind == "folder" {
		child = unique(dir, slug(name, "folder"), "", "")
		if err := os.MkdirAll(filepath.Join(dir, child), 0o700); err != nil {
			return nil, err
		}
		if err := writeAtomic(filepath.Join(dir, child, "folder.json"), data.pretty()); err != nil {
			return nil, err
		}
	} else {
		child = unique(dir, slug(name, "request"), requestSuffix, "")
		if err := writeAtomic(filepath.Join(dir, child), data.pretty()); err != nil {
			return nil, err
		}
	}
	order := without(m.orderOf(ws, pid), child)
	if err := m.setOrder(ws, pid, append(order, child)); err != nil {
		return nil, err
	}
	return &ItemData{ID: pid + "/" + child, Kind: kind, Data: data.compact()}, nil
}

func (m *Manager) newCollection(ws string, data *object) (string, error) {
	root := filepath.Join(m.wsDir(ws), "collections")
	if err := os.MkdirAll(root, 0o700); err != nil {
		return "", err
	}
	dir := unique(root, slug(data.str("name"), "collection"), "", "")
	if err := os.MkdirAll(filepath.Join(root, dir), 0o700); err != nil {
		return "", err
	}
	if err := writeAtomic(filepath.Join(root, dir, "collection.json"), data.pretty()); err != nil {
		return "", err
	}
	return "collections/" + dir, nil
}

// myRequests finds (or makes) the collection "My requests".
func (m *Manager) myRequests(ws string) (string, error) {
	for _, c := range m.collections(ws) {
		if strings.EqualFold(c.Name, myRequestsName) {
			return c.ID, nil
		}
	}
	o := newObject()
	o.set("name", myRequestsName)
	return m.newCollection(ws, o)
}

// renameTo gives an item the file name of its new display name; returns the new id.
func (m *Manager) renameTo(ws, id, kind, name string) (string, error) {
	parent := path.Dir(id)
	dir := m.abs(ws, parent)
	cur := path.Base(id)
	var next string
	if kind == "request" {
		next = unique(dir, slug(name, "request"), requestSuffix, cur)
	} else {
		next = unique(dir, slug(name, kind), "", cur)
	}
	if next == cur {
		return id, nil
	}
	if err := os.Rename(filepath.Join(dir, cur), filepath.Join(dir, next)); err != nil {
		return "", err
	}
	if kind != "collection" {
		order := m.orderOf(ws, parent)
		for i, n := range order {
			if n == cur {
				order[i] = next
			}
		}
		if err := m.setOrder(ws, parent, order); err != nil {
			return "", err
		}
	}
	return parent + "/" + next, nil
}

// DeleteItem removes an item (folders and collections with everything inside).
func (m *Manager) DeleteItem(ws, id string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return err
	}
	id, kind, err := m.existing(ws, id)
	if err != nil {
		return err
	}
	if err := os.RemoveAll(m.abs(ws, id)); err != nil {
		return err
	}
	if kind != "collection" {
		p := parentID(id)
		return m.setOrder(ws, p, without(m.orderOf(ws, p), path.Base(id)))
	}
	return nil
}

// DuplicateItem copies an item next to it ("<name> copy"); returns the copy's id.
func (m *Manager) DuplicateItem(ws, id string) (string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return "", err
	}
	id, kind, err := m.existing(ws, id)
	if err != nil {
		return "", err
	}
	parent := path.Dir(id)
	dir := m.abs(ws, parent)
	src := m.abs(ws, id)
	if kind == "request" {
		o, err := readObject(src)
		if err != nil {
			return "", err
		}
		name := o.str("name")
		if name == "" {
			name = strings.TrimSuffix(path.Base(id), requestSuffix)
		}
		o.set("name", name+" copy")
		child := unique(dir, slug(name+" copy", "request"), requestSuffix, "")
		if err := writeAtomic(filepath.Join(dir, child), o.pretty()); err != nil {
			return "", err
		}
		return parent + "/" + child, m.placeAfter(ws, parent, path.Base(id), child)
	}
	c, _, _ := m.readContainer(ws, id)
	child := unique(dir, slug(c.Name+" copy", kind), "", "")
	if err := copyDir(src, filepath.Join(dir, child)); err != nil {
		return "", err
	}
	if err := patchFile(filepath.Join(dir, child, metaName(kind)), func(o *object) error { o.set("name", c.Name+" copy"); return nil }); err != nil {
		return "", err
	}
	if kind == "folder" {
		return parent + "/" + child, m.placeAfter(ws, parent, path.Base(id), child)
	}
	return parent + "/" + child, nil
}

func (m *Manager) placeAfter(ws, parent, after, child string) error {
	order := without(m.orderOf(ws, parent), child)
	idx := len(order)
	for i, n := range order {
		if n == after {
			idx = i + 1
		}
	}
	return m.setOrder(ws, parent, insertAt(order, child, idx))
}

// MoveItem moves a folder or request into another collection or folder (or to another place in the same one);
// index < 0 = at the end. Returns the new id.
func (m *Manager) MoveItem(ws, id, to string, index int) (string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return "", err
	}
	id, kind, err := m.existing(ws, id)
	if err != nil {
		return "", err
	}
	if kind == "collection" {
		return "", errors.New("collections can't be moved (move their folders and requests)")
	}
	to, tkind, err := m.existing(ws, to)
	if err != nil {
		return "", err
	}
	if tkind == "request" {
		return "", fmt.Errorf("%s is a request: move into a collection or folder", to)
	}
	if to == id || strings.HasPrefix(to+"/", id+"/") {
		return "", errors.New("a folder can't be moved into itself")
	}
	from := path.Dir(id)
	name := path.Base(id)
	if from == to {
		order := without(m.orderOf(ws, to), name)
		return id, m.setOrder(ws, to, insertAt(order, name, index))
	}
	dir := m.abs(ws, to)
	var next string
	if kind == "request" {
		next = unique(dir, strings.TrimSuffix(name, requestSuffix), requestSuffix, "")
	} else {
		next = unique(dir, name, "", "")
	}
	if err := os.Rename(m.abs(ws, id), filepath.Join(dir, next)); err != nil {
		return "", err
	}
	if err := m.setOrder(ws, from, without(m.orderOf(ws, from), name)); err != nil {
		return "", err
	}
	order := without(m.orderOf(ws, to), next)
	if err := m.setOrder(ws, to, insertAt(order, next, index)); err != nil {
		return "", err
	}
	return to + "/" + next, nil
}

// ---- environments ----

// EnvInfo is one environment of GET /v1/api/envs.
type EnvInfo struct {
	ID     string `json:"id"`
	Name   string `json:"name"`
	Values []Var  `json:"values"`
}

// Envs is GET /v1/api/envs.
type Envs struct {
	Active       string    `json:"active"`
	Environments []EnvInfo `json:"environments"`
	Globals      []Var     `json:"globals"`
}

func (m *Manager) envPath(ws, id string) string {
	return filepath.Join(m.wsDir(ws), "environments", id+".json")
}

func validEnvID(id string) bool {
	return id != "" && !strings.ContainsAny(id, `/\`) && !hidden(id) && id != ".."
}

func (m *Manager) readEnv(ws, id string) (*Environment, error) {
	if !validEnvID(id) {
		return nil, fmt.Errorf("no environment %q", id)
	}
	o, err := readObject(m.envPath(ws, id))
	if errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("no environment %q", id)
	}
	if err != nil {
		return nil, err
	}
	var e Environment
	if err := o.decode(&e); err != nil {
		return nil, fmt.Errorf("environment %s: %v", id, err)
	}
	if e.Name == "" {
		e.Name = id
	}
	return &e, nil
}

// Envs lists the environments, the active one and the globals.
func (m *Manager) Envs(ws string) (*Envs, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return nil, err
	}
	return m.envsLocked(ws)
}

func (m *Manager) envsLocked(ws string) (*Envs, error) {
	w, err := m.readWorkspace(ws)
	if err != nil {
		return nil, err
	}
	out := &Envs{Environments: []EnvInfo{}, Globals: nonNilVars(w.Globals)}
	entries, _ := os.ReadDir(filepath.Join(m.wsDir(ws), "environments"))
	for _, e := range entries {
		n := e.Name()
		if e.IsDir() || hidden(n) || !strings.HasSuffix(n, ".json") {
			continue
		}
		id := strings.TrimSuffix(n, ".json")
		env, err := m.readEnv(ws, id)
		if err != nil {
			out.Environments = append(out.Environments, EnvInfo{ID: id, Name: id + " (" + err.Error() + ")", Values: []Var{}})
			continue
		}
		out.Environments = append(out.Environments, EnvInfo{ID: id, Name: env.Name, Values: nonNilVars(env.Values)})
		if id == w.Environment {
			out.Active = id
		}
	}
	sort.SliceStable(out.Environments, func(i, j int) bool {
		return strings.ToLower(out.Environments[i].Name) < strings.ToLower(out.Environments[j].Name)
	})
	return out, nil
}

// EnvAction: save (id "" = create; data {name, values}), delete (id), select (id; "" = none), globals (data.values).
// Returns the envs and the id saved.
func (m *Manager) EnvAction(ws, action, id string, data json.RawMessage) (*Envs, string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(ws)
	if err != nil {
		return nil, "", err
	}
	wsFile := filepath.Join(m.wsDir(ws), "workspace.json")
	switch action {
	case "save":
		o, err := parseObject(data)
		if err != nil {
			return nil, "", fmt.Errorf("data: %v", err)
		}
		var e Environment
		if err := o.decode(&e); err != nil {
			return nil, "", fmt.Errorf("data: %v", err)
		}
		if id == "" {
			name := strings.TrimSpace(e.Name)
			if name == "" {
				name = "New environment"
			}
			o.set("name", name)
			dir := filepath.Join(m.wsDir(ws), "environments")
			_ = os.MkdirAll(dir, 0o700)
			id = strings.TrimSuffix(unique(dir, slug(name, "environment"), ".json", ""), ".json")
			if !o.has("values") {
				o.set("values", []Var{})
			}
			if err := writeAtomic(m.envPath(ws, id), o.pretty()); err != nil {
				return nil, "", err
			}
		} else {
			if _, err := m.readEnv(ws, id); err != nil && !strings.HasPrefix(err.Error(), "environment ") {
				return nil, "", err
			}
			if err := patchFile(m.envPath(ws, id), func(f *object) error { f.merge(o); return nil }); err != nil {
				return nil, "", err
			}
		}
	case "delete":
		if _, err := m.readEnv(ws, id); err != nil {
			return nil, "", err
		}
		if err := os.Remove(m.envPath(ws, id)); err != nil {
			return nil, "", err
		}
		w, _ := m.readWorkspace(ws)
		if w != nil && w.Environment == id {
			_ = patchFile(wsFile, func(f *object) error { f.set("environment", ""); return nil })
		}
	case "select":
		if id != "" {
			if _, err := m.readEnv(ws, id); err != nil {
				return nil, "", err
			}
		}
		if err := patchFile(wsFile, func(f *object) error { f.set("environment", id); return nil }); err != nil {
			return nil, "", err
		}
	case "globals":
		var in struct {
			Values []Var `json:"values"`
		}
		if err := json.Unmarshal(orEmpty(data), &in); err != nil {
			return nil, "", fmt.Errorf("data: %v", err)
		}
		if err := patchFile(wsFile, func(f *object) error { f.set("globals", nonNilVars(in.Values)); return nil }); err != nil {
			return nil, "", err
		}
	default:
		return nil, "", errors.New("action is save, delete, select or globals")
	}
	envs, err := m.envsLocked(ws)
	return envs, id, err
}

func orEmpty(b json.RawMessage) json.RawMessage {
	if len(strings.TrimSpace(string(b))) == 0 {
		return json.RawMessage("{}")
	}
	return b
}

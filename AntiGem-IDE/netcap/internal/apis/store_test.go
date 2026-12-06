package apis

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func newTestManager(t *testing.T) *Manager {
	t.Helper()
	return New(Options{Root: filepath.Join(t.TempDir(), "apis")})
}

func strp(s string) *string { return &s }

func mustSave(t *testing.T, m *Manager, in SaveInput) string {
	t.Helper()
	d, err := m.SaveItem("", in)
	if err != nil {
		t.Fatalf("save %+v: %v", in, err)
	}
	return d.ID
}

func flatIDs(items []Item) []string {
	var out []string
	var walk func([]Item)
	walk = func(list []Item) {
		for _, it := range list {
			out = append(out, it.ID)
			walk(it.Children)
		}
	}
	walk(items)
	return out
}

func TestWorkspacesDefault(t *testing.T) {
	m := newTestManager(t)
	list, err := m.Workspaces()
	if err != nil {
		t.Fatal(err)
	}
	if len(list) != 1 || list[0].ID != "my-apis" || list[0].Name != "My APIs" || !list[0].Selected {
		t.Fatalf("default workspace: %+v", list)
	}
	list, err = m.WorkspaceAction("create", "", "Client X")
	if err != nil {
		t.Fatal(err)
	}
	if len(list) != 2 {
		t.Fatalf("after create: %+v", list)
	}
	sel, _ := m.Selected()
	if sel != "client-x" {
		t.Fatalf("selected %q, want client-x", sel)
	}
	if _, err := m.WorkspaceAction("rename", "client-x", "Client Y"); err != nil {
		t.Fatal(err)
	}
	if m.WorkspaceName("client-x") != "Client Y" {
		t.Fatal("rename did not change the name")
	}
	if _, err := m.WorkspaceAction("delete", "client-x", ""); err != nil {
		t.Fatal(err)
	}
	sel, _ = m.Selected()
	if sel != "my-apis" {
		t.Fatalf("after delete selected %q", sel)
	}
	// a folder the app made (files/) is not a workspace
	_ = os.MkdirAll(filepath.Join(m.Root(), "files"), 0o700)
	list, _ = m.Workspaces()
	if len(list) != 1 {
		t.Fatalf("files/ listed as a workspace: %+v", list)
	}
}

func TestItemsCreateRenameMoveDelete(t *testing.T) {
	m := newTestManager(t)
	coll := mustSave(t, m, SaveInput{Kind: "collection", Parent: strp(""), Data: json.RawMessage(`{"name":"Shop"}`)})
	if coll != "collections/shop" {
		t.Fatalf("collection id %q", coll)
	}
	folder := mustSave(t, m, SaveInput{Kind: "folder", Parent: &coll, Data: json.RawMessage(`{"name":"Auth"}`)})
	login := mustSave(t, m, SaveInput{Kind: "request", Parent: &folder, Data: json.RawMessage(`{"name":"Login","method":"POST","url":"{{base}}/login"}`)})
	if login != "collections/shop/auth/login.request.json" {
		t.Fatalf("request id %q", login)
	}
	prod := mustSave(t, m, SaveInput{Kind: "request", Parent: &coll, Data: json.RawMessage(`{"name":"Get products","url":"{{base}}/products"}`)})
	// no parent: "My requests"
	loose := mustSave(t, m, SaveInput{Kind: "request", Data: json.RawMessage(`{"name":"Quick"}`)})
	if !strings.HasPrefix(loose, "collections/my-requests/") {
		t.Fatalf("request without parent went to %q", loose)
	}
	if _, err := m.SaveItem("", SaveInput{Kind: "folder", Data: json.RawMessage(`{"name":"x"}`)}); err == nil {
		t.Fatal("a folder without a parent was made")
	}
	tree, err := m.Tree("")
	if err != nil {
		t.Fatal(err)
	}
	got := strings.Join(flatIDs(tree.Items), " ")
	want := "collections/my-requests collections/my-requests/quick.request.json collections/shop collections/shop/auth collections/shop/auth/login.request.json collections/shop/get-products.request.json"
	if got != want {
		t.Fatalf("tree:\n%s\nwant\n%s", got, want)
	}
	if tree.Items[1].Children[0].Kind != "folder" || tree.Items[1].Children[0].Children[0].Method != "POST" {
		t.Fatalf("kinds/methods: %+v", tree.Items[1])
	}
	// rename a request: new file name, same place in the order
	d, err := m.SaveItem("", SaveInput{ID: prod, Kind: "request", Data: json.RawMessage(`{"name":"List products","url":"{{base}}/products"}`)})
	if err != nil {
		t.Fatal(err)
	}
	if d.ID != "collections/shop/list-products.request.json" {
		t.Fatalf("renamed id %q", d.ID)
	}
	prod = d.ID
	// rename a folder: the requests inside get new ids
	d, err = m.SaveItem("", SaveInput{ID: folder, Kind: "folder", Data: json.RawMessage(`{"name":"Accounts"}`)})
	if err != nil || d.ID != "collections/shop/accounts" {
		t.Fatalf("folder rename: %v %+v", err, d)
	}
	folder = d.ID
	login = folder + "/login.request.json"
	if _, err := m.GetItem("", login); err != nil {
		t.Fatal(err)
	}
	// reorder: the request before the folder
	if _, err := m.MoveItem("", prod, coll, 0); err != nil {
		t.Fatal(err)
	}
	tree, _ = m.Tree("")
	shop := tree.Items[1]
	if shop.Children[0].ID != prod || shop.Children[1].ID != folder {
		t.Fatalf("order after move: %v", flatIDs(shop.Children))
	}
	// move into the folder
	nid, err := m.MoveItem("", prod, folder, -1)
	if err != nil || nid != folder+"/list-products.request.json" {
		t.Fatalf("move into folder: %v %q", err, nid)
	}
	if _, err := m.MoveItem("", folder, folder, -1); err == nil {
		t.Fatal("folder moved into itself")
	}
	// duplicate
	dup, err := m.DuplicateItem("", login)
	if err != nil || dup != folder+"/login-copy.request.json" {
		t.Fatalf("duplicate: %v %q", err, dup)
	}
	it, _ := m.GetItem("", dup)
	if !strings.Contains(string(it.Data), `"Login copy"`) {
		t.Fatalf("copy data: %s", it.Data)
	}
	tree, _ = m.Tree("")
	acc := tree.Items[1].Children[0]
	names := []string{}
	for _, c := range acc.Children {
		names = append(names, c.Name)
	}
	if strings.Join(names, ",") != "Login,Login copy,List products" {
		t.Fatalf("folder children order: %v", names)
	}
	// delete
	if err := m.DeleteItem("", dup); err != nil {
		t.Fatal(err)
	}
	if _, err := m.GetItem("", dup); err == nil {
		t.Fatal("deleted item still there")
	}
	// order key stays when the GUI saves without it
	before, _ := m.GetItem("", folder)
	if !strings.Contains(string(before.Data), `"order"`) {
		t.Fatalf("no order in %s", before.Data)
	}
	if _, err := m.SaveItem("", SaveInput{ID: folder, Data: json.RawMessage(`{"name":"Accounts","description":"x"}`)}); err != nil {
		t.Fatal(err)
	}
	after, _ := m.GetItem("", folder)
	if !strings.Contains(string(after.Data), `"order"`) || !strings.Contains(string(after.Data), `"description":"x"`) {
		t.Fatalf("after save: %s", after.Data)
	}
	// merge (agents): only the given keys change
	if _, err := m.SaveItem("", SaveInput{ID: login, Merge: true, Data: json.RawMessage(`{"method":"PUT"}`)}); err != nil {
		t.Fatal(err)
	}
	li, _ := m.GetItem("", login)
	if !strings.Contains(string(li.Data), `"PUT"`) || !strings.Contains(string(li.Data), `{{base}}/login`) {
		t.Fatalf("merged: %s", li.Data)
	}
	// bad ids
	for _, bad := range []string{"../x", "collections/../../etc", "collections/.hidden", "/abs"} {
		if _, err := m.GetItem("", bad); err == nil {
			t.Fatalf("bad id %q accepted", bad)
		}
	}
}

func TestHandAddedFilesShow(t *testing.T) {
	m := newTestManager(t)
	coll := mustSave(t, m, SaveInput{Kind: "collection", Parent: strp(""), Data: json.RawMessage(`{"name":"Hand"}`)})
	mustSave(t, m, SaveInput{Kind: "request", Parent: &coll, Data: json.RawMessage(`{"name":"Zed"}`)})
	dir := filepath.Join(m.Root(), "my-apis", filepath.FromSlash(coll))
	// an agent writes files by hand: a request and a folder without folder.json
	if err := os.WriteFile(filepath.Join(dir, "alpha.request.json"), []byte(`{"name":"Alpha","method":"delete","url":"http://x/a"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	_ = os.MkdirAll(filepath.Join(dir, "beta"), 0o700)
	_ = os.WriteFile(filepath.Join(dir, "beta", "one.request.json"), []byte(`{"url":"http://x/1"}`), 0o600)
	_ = os.WriteFile(filepath.Join(dir, "broken.request.json"), []byte(`{not json`), 0o600)
	tree, err := m.Tree("")
	if err != nil {
		t.Fatal(err)
	}
	c := tree.Items[0]
	var names []string
	for _, ch := range c.Children {
		names = append(names, ch.Name)
	}
	// listed in order first (Zed), then the rest alphabetically by file name
	if strings.Join(names, ",") != "Zed,Alpha,beta,broken" {
		t.Fatalf("children: %v", names)
	}
	if c.Children[1].Method != "DELETE" || c.Children[2].Children[0].Name != "one" || c.Children[3].Error == "" {
		t.Fatalf("hand-added items: %+v", c.Children)
	}
}

func TestEnvironments(t *testing.T) {
	m := newTestManager(t)
	envs, id, err := m.EnvAction("", "save", "", json.RawMessage(`{"name":"Staging","values":[{"key":"base","value":"http://s"},{"key":"token","value":"t1","secret":true}]}`))
	if err != nil {
		t.Fatal(err)
	}
	if id != "staging" || len(envs.Environments) != 1 || !envs.Environments[0].Values[1].Secret || !envs.Environments[0].Values[0].On {
		t.Fatalf("envs: %+v", envs)
	}
	if envs, _, err = m.EnvAction("", "select", "staging", nil); err != nil || envs.Active != "staging" {
		t.Fatalf("select: %v %+v", err, envs)
	}
	if _, _, err = m.EnvAction("", "globals", "", json.RawMessage(`{"values":[{"key":"g","value":"1"}]}`)); err != nil {
		t.Fatal(err)
	}
	envs, _ = m.Envs("")
	if len(envs.Globals) != 1 || envs.Globals[0].Key != "g" {
		t.Fatalf("globals: %+v", envs.Globals)
	}
	tree, _ := m.Tree("")
	if tree.Environment != "staging" {
		t.Fatalf("tree env %q", tree.Environment)
	}
	if envs, _, err = m.EnvAction("", "delete", "staging", nil); err != nil || envs.Active != "" || len(envs.Environments) != 0 {
		t.Fatalf("delete: %v %+v", err, envs)
	}
}

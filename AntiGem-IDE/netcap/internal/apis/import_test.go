package apis

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	"github.com/goccy/go-yaml"
)

const postmanCollection = `{
  "info": {"_postman_id": "x", "name": "Pets", "description": "The pet API", "schema": "https://schema.getpostman.com/json/collection/v2.1.0/collection.json"},
  "variable": [{"key": "base", "value": "https://pets.test"}, {"key": "s", "value": "v", "type": "secret"}],
  "auth": {"type": "bearer", "bearer": [{"key": "token", "value": "{{tok}}", "type": "string"}]},
  "event": [{"listen": "prerequest", "script": {"exec": ["console.log(1)", "console.log(2)"]}}],
  "item": [
    {"name": "Owners", "auth": {"type": "basic", "basic": [{"key": "username", "value": "u"}, {"key": "password", "value": "p"}]},
     "item": [
      {"name": "List", "event": [{"listen": "test", "script": {"exec": ["pm.test('ok', () => pm.response.to.have.status(200));"]}}],
       "request": {"method": "GET", "header": [{"key": "Accept", "value": "application/json"}, {"key": "X-Off", "value": "1", "disabled": true}],
        "url": {"raw": "{{base}}/owners/:id?limit=10&off=1", "host": ["{{base}}"], "path": ["owners", ":id"],
          "query": [{"key": "limit", "value": "10"}, {"key": "off", "value": "1", "disabled": true}],
          "variable": [{"key": "id", "value": "7"}]}}},
      {"name": "Create", "request": {"method": "POST", "header": [], "url": "{{base}}/owners",
        "body": {"mode": "raw", "raw": "{\"name\": \"Ann\"}", "options": {"raw": {"language": "json"}}}}},
      {"name": "Empty folder", "item": []}
    ]},
    {"name": "Form", "request": {"method": "POST", "url": {"raw": "https://pets.test/form"},
      "body": {"mode": "urlencoded", "urlencoded": [{"key": "a", "value": "1"}, {"key": "b", "value": "2", "disabled": true}]}},
     "protocolProfileBehavior": {"followRedirects": false, "strictSSL": false}},
    {"name": "Upload", "request": {"method": "POST", "url": "https://pets.test/up",
      "body": {"mode": "formdata", "formdata": [{"key": "t", "value": "x", "type": "text"}, {"key": "f", "type": "file", "src": "/sdcard/a.png"}]}}},
    {"name": "GQL", "request": {"method": "POST", "url": "https://pets.test/graphql",
      "body": {"mode": "graphql", "graphql": {"query": "{ pets { id } }", "variables": "{\"n\": 1}"}}}},
    {"name": "Key", "request": {"method": "GET", "url": "https://pets.test/k",
      "auth": {"type": "apikey", "apikey": [{"key": "key", "value": "X-Key"}, {"key": "value", "value": "{{k}}"}, {"key": "in", "value": "header"}]}}},
    {"name": "Token", "request": {"method": "GET", "url": "https://pets.test/t",
      "auth": {"type": "oauth2", "oauth2": [{"key": "grant_type", "value": "client_credentials"}, {"key": "accessTokenUrl", "value": "https://pets.test/token"},
        {"key": "clientId", "value": "id"}, {"key": "clientSecret", "value": "sec"}, {"key": "scope", "value": "read"}]}}},
    {"name": "Ping", "request": "https://pets.test/ping"}
  ]
}`

// requestsOf reads every request under a container in tree order.
func requestsOf(t *testing.T, m *Manager, id string) []Request {
	t.Helper()
	tree, err := m.Tree("")
	if err != nil {
		t.Fatal(err)
	}
	var out []Request
	var walk func(items []Item, in bool)
	walk = func(items []Item, in bool) {
		for _, it := range items {
			inside := in || it.ID == id
			if it.Kind == "request" && inside {
				r, err := m.readRequest("my-apis", it.ID)
				if err != nil {
					t.Fatal(err)
				}
				normRequest(r)
				out = append(out, *r)
			}
			walk(it.Children, inside)
		}
	}
	walk(tree.Items, false)
	return out
}

func importText(t *testing.T, m *Manager, format, text, into string) *ImportResult {
	t.Helper()
	res, err := m.Import(ImportInput{Format: format, Text: text, Into: into})
	if err != nil {
		t.Fatalf("import %s: %v", format, err)
	}
	return res
}

func TestPostmanImportExportRoundTrip(t *testing.T) {
	m := newTestManager(t)
	res := importText(t, m, "auto", postmanCollection, "")
	if res.Format != "postman" || res.Created[0] != "collections/pets" {
		t.Fatalf("import %+v", res)
	}
	c, _, err := m.readContainer("my-apis", "collections/pets")
	if err != nil {
		t.Fatal(err)
	}
	if c.Name != "Pets" || c.Description != "The pet API" || c.Auth.Type != "bearer" || c.Auth.Token != "{{tok}}" || c.scripts().Pre != "console.log(1)\nconsole.log(2)" {
		t.Fatalf("collection %+v", c)
	}
	if len(c.Variables) != 2 || !c.Variables[1].Secret {
		t.Fatalf("variables %+v", c.Variables)
	}
	f, _, _ := m.readContainer("my-apis", "collections/pets/owners")
	if f.Auth == nil || f.Auth.Type != "basic" || f.Auth.Username != "u" {
		t.Fatalf("folder %+v", f)
	}
	if !isDir(m.abs("my-apis", "collections/pets/owners/empty-folder")) {
		t.Fatal("the empty folder is missing")
	}
	reqs := requestsOf(t, m, "collections/pets")
	byName := map[string]Request{}
	for _, r := range reqs {
		byName[r.Name] = r
	}
	list := byName["List"]
	if list.URL != "{{base}}/owners/7" || len(list.Params) != 2 || list.Params[1].On || list.Headers[1].On || !strings.Contains(list.scripts().Test, "pm.test('ok'") {
		t.Fatalf("List %+v", list)
	}
	if b := byName["Create"].Body; b.Mode != "json" || b.Raw != `{"name": "Ann"}` {
		t.Fatalf("Create body %+v", b)
	}
	form := byName["Form"]
	if form.Body.Mode != "urlencoded" || len(form.Body.Form) != 2 || form.Body.Form[1].On || *form.Settings.FollowRedirects || *form.Settings.VerifyTLS {
		t.Fatalf("Form %+v %+v", form.Body, form.Settings)
	}
	if b := byName["Upload"].Body; b.Mode != "multipart" || b.Form[1].Type != "file" || b.Form[1].File != "/sdcard/a.png" {
		t.Fatalf("Upload %+v", b)
	}
	if b := byName["GQL"].Body; b.Mode != "graphql" || b.GraphQL.Query != "{ pets { id } }" || b.GraphQL.Variables != `{"n": 1}` {
		t.Fatalf("GQL %+v", b)
	}
	if a := byName["Key"].Auth; a.Type != "apikey" || a.Key != "X-Key" || a.In != "header" {
		t.Fatalf("Key %+v", a)
	}
	if a := byName["Token"].Auth; a.Type != "oauth2_cc" || a.TokenURL != "https://pets.test/token" || a.ClientSecret != "sec" || a.Scope != "read" {
		t.Fatalf("Token %+v", a)
	}
	if p := byName["Ping"]; p.Method != "GET" || p.URL != "https://pets.test/ping" {
		t.Fatalf("Ping %+v", p)
	}
	// the order of the file is kept
	var names []string
	for _, r := range reqs {
		names = append(names, r.Name)
	}
	if strings.Join(names, ",") != "List,Create,Form,Upload,GQL,Key,Token,Ping" {
		t.Fatalf("order %v", names)
	}

	// export, import the export again: the same requests
	ex, err := m.Export(context.Background(), "", "collections/pets", "postman")
	if err != nil {
		t.Fatal(err)
	}
	if ex.Name != "pets.postman_collection.json" || ex.Mime != "application/json" || !strings.HasPrefix(ex.Path, filepath.Join(m.Root(), "my-apis", "exports")) {
		t.Fatalf("export %+v", ex)
	}
	out, _ := os.ReadFile(ex.Path)
	var pm map[string]any
	if json.Unmarshal(out, &pm) != nil || pm["info"].(map[string]any)["schema"] != pmSchema {
		t.Fatalf("exported %s", out)
	}
	res2 := importText(t, m, "postman", string(out), "")
	if res2.Created[0] != "collections/pets-2" {
		t.Fatalf("second import %+v", res2)
	}
	again := requestsOf(t, m, "collections/pets-2")
	if len(again) != len(reqs) {
		t.Fatalf("%d requests after the round trip, want %d", len(again), len(reqs))
	}
	for i := range reqs {
		a, b := reqs[i], again[i]
		a.Docs, b.Docs = "", ""
		if !reflect.DeepEqual(a, b) {
			ja, _ := json.Marshal(a)
			jb, _ := json.Marshal(b)
			t.Fatalf("round trip changed %s:\n%s\n%s", a.Name, ja, jb)
		}
	}
	c2, _, _ := m.readContainer("my-apis", "collections/pets-2")
	if !reflect.DeepEqual(c.Variables, c2.Variables) || !reflect.DeepEqual(c.Auth, c2.Auth) || c2.scripts().Pre != c.scripts().Pre {
		t.Fatalf("collection after the round trip %+v", c2)
	}

	// into an existing collection: a folder, collection variables merged
	other := mustSave(t, m, SaveInput{Kind: "collection", Data: js(map[string]any{"name": "Other", "variables": []Var{{Key: "base", Value: "keep", On: true}}})})
	res3 := importText(t, m, "postman", postmanCollection, other)
	if res3.Created[0] != other+"/pets" || len(res3.Warnings) == 0 {
		t.Fatalf("into: %+v", res3)
	}
	oc, _, _ := m.readContainer("my-apis", other)
	if v, _ := varValue(oc.Variables, "base"); v != "keep" || len(oc.Variables) != 2 {
		t.Fatalf("merged variables %+v", oc.Variables)
	}

	// environments
	envText := `{"id": "e", "name": "Prod", "values": [{"key": "base", "value": "https://p", "enabled": true}, {"key": "pw", "value": "x", "type": "secret", "enabled": false}], "_postman_variable_scope": "environment"}`
	res4 := importText(t, m, "auto", envText, "")
	if res4.Format != "postman_env" || res4.Created[0] != "environments/prod" {
		t.Fatalf("env import %+v", res4)
	}
	ee, err := m.Export(context.Background(), "", "prod", "postman_env")
	if err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(ee.Path)
	res5 := importText(t, m, "postman_env", string(b), "")
	e1, _ := m.readEnv("my-apis", "prod")
	e2, _ := m.readEnv("my-apis", strings.TrimPrefix(res5.Created[0], "environments/"))
	if !reflect.DeepEqual(e1, e2) || len(e1.Values) != 2 || !e1.Values[1].Secret || e1.Values[1].On {
		t.Fatalf("environment round trip %+v %+v", e1, e2)
	}
}

func TestPostmanV20(t *testing.T) {
	m := newTestManager(t)
	v20 := `{"info": {"name": "Old", "schema": "https://schema.getpostman.com/json/collection/v2.0.0/collection.json"},
	  "item": [{"name": "A", "request": {"url": "https://old.test/a?x=1", "method": "PUT", "header": "X-A: 1\nX-B: 2",
	    "auth": {"type": "basic", "basic": {"username": "u", "password": "p"}}}}]}`
	importText(t, m, "auto", v20, "")
	r := requestsOf(t, m, "collections/old")
	if len(r) != 1 || r[0].Method != "PUT" || r[0].URL != "https://old.test/a" || r[0].Params[0].Key != "x" || len(r[0].Headers) != 2 || r[0].Auth.Password != "p" {
		t.Fatalf("v2.0 %+v", r)
	}
}

const openAPIYAML = `openapi: 3.0.0
info:
  title: Pet Store
servers:
  - url: "https://api.example.com/{v}"
    variables:
      v: {default: v1}
components:
  securitySchemes:
    bearerAuth: {type: http, scheme: bearer}
  schemas:
    Pet:
      type: object
      properties:
        name: {type: string, example: Rex}
        age: {type: integer}
        tags: {type: array, items: {type: string}}
security:
  - bearerAuth: []
paths:
  /pets:
    get:
      tags: [pets]
      summary: List pets
      parameters:
        - {name: limit, in: query, required: true, schema: {type: integer, example: 5}}
        - {name: page, in: query, schema: {type: integer}}
        - {name: X-Trace, in: header, schema: {type: string}}
    post:
      tags: [pets]
      summary: Create pet
      requestBody:
        content:
          application/json:
            schema: {$ref: '#/components/schemas/Pet'}
  /pets/{id}:
    parameters:
      - {name: id, in: path, required: true, schema: {type: string}}
    get:
      operationId: getPet
      security: []
`

const swaggerJSON = `{
  "swagger": "2.0", "info": {"title": "Old Store"}, "host": "old.example.com", "basePath": "/api", "schemes": ["http"],
  "securityDefinitions": {"key": {"type": "apiKey", "name": "api_key", "in": "query"}},
  "security": [{"key": []}],
  "definitions": {"Order": {"type": "object", "properties": {"qty": {"type": "integer", "example": 2}}}},
  "paths": {
    "/orders": {"post": {"summary": "Order", "parameters": [{"in": "body", "name": "body", "schema": {"$ref": "#/definitions/Order"}}]}},
    "/upload": {"post": {"summary": "Upload", "consumes": ["multipart/form-data"],
      "parameters": [{"in": "formData", "name": "file", "type": "file"}, {"in": "formData", "name": "note", "type": "string"}]}}
  }
}`

func TestOpenAPIImport(t *testing.T) {
	m := newTestManager(t)
	res := importText(t, m, "auto", openAPIYAML, "")
	if res.Format != "openapi" {
		t.Fatalf("format %s", res.Format)
	}
	c, _, _ := m.readContainer("my-apis", "collections/pet-store")
	if c.Name != "Pet Store" || c.Auth == nil || c.Auth.Type != "bearer" || c.Auth.Token != "{{bearerToken}}" {
		t.Fatalf("collection %+v", c)
	}
	if v, _ := varValue(c.Variables, "baseUrl"); v != "https://api.example.com/v1" || len(c.Variables) != 2 || !c.Variables[1].Secret {
		t.Fatalf("variables %+v", c.Variables)
	}
	if !isDir(m.abs("my-apis", "collections/pet-store/pets")) {
		t.Fatal("no folder for the tag")
	}
	reqs := requestsOf(t, m, "collections/pet-store")
	if len(reqs) != 3 {
		t.Fatalf("requests %+v", reqs)
	}
	list, create, get := reqs[0], reqs[1], reqs[2]
	if list.Name != "List pets" || list.URL != "{{baseUrl}}/pets" || list.Params[0] != (KV{Key: "limit", Value: "5", On: true}) || list.Params[1].On || list.Headers[0].Key != "X-Trace" {
		t.Fatalf("list %+v", list)
	}
	var body map[string]any
	if create.Method != "POST" || create.Body.Mode != "json" || json.Unmarshal([]byte(create.Body.Raw), &body) != nil || body["name"] != "Rex" || body["age"] != 0.0 {
		t.Fatalf("create %+v", create.Body)
	}
	if get.Name != "getPet" || get.URL != "{{baseUrl}}/pets/{{id}}" || get.Auth.Type != "none" {
		t.Fatalf("get %+v", get)
	}

	res = importText(t, m, "openapi", swaggerJSON, "")
	c, _, _ = m.readContainer("my-apis", "collections/old-store")
	if v, _ := varValue(c.Variables, "baseUrl"); v != "http://old.example.com/api" || c.Auth.Type != "apikey" || c.Auth.In != "query" || c.Auth.Key != "api_key" {
		t.Fatalf("swagger collection %+v", c)
	}
	reqs = requestsOf(t, m, "collections/old-store")
	if len(reqs) != 2 || reqs[0].Body.Raw != "{\n  \"qty\": 2\n}" || reqs[1].Body.Mode != "multipart" || reqs[1].Body.Form[0].Type != "file" {
		t.Fatalf("swagger requests %+v", reqs)
	}
	// JSON OpenAPI 3 is the same as YAML
	j, err := jsonOfYAML(openAPIYAML)
	if err != nil {
		t.Fatal(err)
	}
	res = importText(t, m, "auto", j, "")
	if res.Format != "openapi" || len(requestsOf(t, m, res.Created[0])) != 3 {
		t.Fatalf("JSON OpenAPI %+v", res)
	}
}

func jsonOfYAML(y string) (string, error) {
	b, err := yaml.YAMLToJSON([]byte(y))
	return string(b), err
}

func TestCurlAndHARImport(t *testing.T) {
	m := newTestManager(t)
	cmd := `curl -X POST 'https://api.test/v1/items?x=1' \
  -H 'Content-Type: application/json' -H "X-Name: a b" \
  --data-raw '{"a":1}' -u user:pw -k --compressed -sS`
	res := importText(t, m, "auto", cmd, "")
	if res.Format != "curl" || !strings.HasPrefix(res.Created[0], "collections/my-requests/") {
		t.Fatalf("curl %+v", res)
	}
	r, _ := m.readRequest("my-apis", res.Created[0])
	if r.Method != "POST" || r.URL != "https://api.test/v1/items" || r.Params[0] != (KV{Key: "x", Value: "1", On: true}) || r.Body.Mode != "json" || r.Body.Raw != `{"a":1}` ||
		r.Auth.Type != "basic" || r.Auth.Username != "user" || r.Auth.Password != "pw" || *r.Settings.VerifyTLS || headerValue(r.Headers, "X-Name") != "a b" ||
		headerValue(r.Headers, "Accept-Encoding") == "" {
		t.Fatalf("curl request %+v", r)
	}
	r, _ = m.readRequest("my-apis", importText(t, m, "curl", `curl https://a.test/up -F name=x -F 'file=@/tmp/f.txt;type=text/plain'`, "").Created[0])
	if r.Method != "POST" || r.Body.Mode != "multipart" || r.Body.Form[1].Type != "file" || r.Body.Form[1].File != "/tmp/f.txt" {
		t.Fatalf("curl -F %+v", r.Body)
	}
	r, _ = m.readRequest("my-apis", importText(t, m, "curl", `curl -G https://a.test/s --data-urlencode 'q=a b' -d n=1`, "").Created[0])
	if r.Method != "GET" || len(r.Params) != 2 || r.Params[0].Value != "a+b" || r.Body.Mode != "none" {
		t.Fatalf("curl -G %+v", r)
	}
	r, _ = m.readRequest("my-apis", importText(t, m, "curl", `curl https://a.test/f -d 'a=1&b=two%20words'`, "").Created[0])
	if r.Body.Mode != "urlencoded" || r.Body.Form[1].Value != "two words" {
		t.Fatalf("curl form %+v", r.Body)
	}

	har := `{"log": {"version": "1.2", "creator": {"name": "x"}, "entries": [
	  {"request": {"method": "POST", "url": "https://h.test/login?r=1", "headers": [{"name": "Host", "value": "h.test"}, {"name": ":authority", "value": "h.test"},
	    {"name": "Content-Type", "value": "application/json"}, {"name": "Content-Length", "value": "9"}], "postData": {"mimeType": "application/json", "text": "{\"u\":\"a\"}"}}},
	  {"request": {"method": "GET", "url": "https://h.test/me", "headers": []}}]}}`
	res, err := m.Import(ImportInput{Format: "auto", Text: har})
	if err != nil || res.Format != "har" || len(res.Created) != 3 {
		t.Fatalf("har %+v %v", res, err)
	}
	r, _ = m.readRequest("my-apis", res.Created[1])
	if r.Method != "POST" || r.URL != "https://h.test/login" || len(r.Headers) != 1 || r.Body.Mode != "json" {
		t.Fatalf("har request %+v", r)
	}
	if _, err := m.Import(ImportInput{Text: "hello there"}); err == nil {
		t.Fatal("unknown text imported")
	}
}

func TestCodeExport(t *testing.T) {
	m := newTestManager(t)
	coll, _ := shop(t, m, "https://shop.test")
	id := mustSave(t, m, SaveInput{Kind: "request", Parent: strp(coll), Data: js(map[string]any{"name": "Make", "method": "POST", "url": "{{base}}/v1/items",
		"params": []map[string]any{{"key": "q", "value": "{{g}}"}}, "headers": []map[string]any{{"key": "X-A", "value": "it's"}},
		"body": map[string]any{"mode": "json", "raw": `{"a":"{{who}}"}`}})})
	ex, err := m.Export(context.Background(), "", id, "curl")
	if err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(ex.Path)
	code := string(b)
	for _, want := range []string{"curl -X POST 'https://shop.test/v1/items?q=glob'", `-H 'X-A: it'\''s'`, "-H 'Authorization: Bearer envtok'",
		"-H 'Content-Type: application/json'", `--data-raw '{"a":"env"}'`, "-L"} {
		if !strings.Contains(code, want) {
			t.Fatalf("curl export has no %q:\n%s", want, code)
		}
	}
	ex, err = m.Export(context.Background(), "", id, "python")
	if err != nil {
		t.Fatal(err)
	}
	b, _ = os.ReadFile(ex.Path)
	if !strings.Contains(string(b), `requests.request("POST", url, headers=headers, data=data`) || !strings.Contains(string(b), `"Authorization": "Bearer envtok"`) {
		t.Fatalf("python export:\n%s", b)
	}
	if _, err := m.Export(context.Background(), "", id, "postman"); err == nil {
		t.Fatal("a request exported as a collection")
	}
}

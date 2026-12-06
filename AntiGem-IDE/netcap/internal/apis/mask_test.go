package apis

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestMaskAndUnmask(t *testing.T) {
	item := `{"name":"Login","url":"https://a.test/x?api_key=k9","auth":{"type":"bearer","token":"tok-secret-1"},
"headers":[{"key":"Authorization","value":"Bearer abc.def.ghi"},{"key":"Accept","value":"*/*"},{"key":"X-Api-Key","value":"{{key}}"}],
"params":[{"key":"token","value":"p-secret"},{"key":"page","value":"2"}],
"body":{"mode":"json","raw":"{\n  \"user\": \"ann\",\n  \"password\": \"pw-\\\"q\"\n}"},
"variables":[{"key":"base","value":"https://a.test","secret":false},{"key":"pin","value":"1234","secret":true}]}`
	h := Hidden{}
	masked := string(MaskItem([]byte(item), h))
	for _, secret := range []string{"k9", "tok-secret-1", "abc.def.ghi", "p-secret", `pw-\\\"q`, "1234"} {
		if strings.Contains(masked, secret) {
			t.Fatalf("%q shown:\n%s", secret, masked)
		}
	}
	for _, kept := range []string{`"Bearer [hidden #`, `"{{key}}"`, `"*/*"`, `"page"`, `\"user\": \"ann\"`, `"https://a.test"`, `"name": "Login"`} {
		if !strings.Contains(masked, kept) {
			t.Fatalf("%q missing:\n%s", kept, masked)
		}
	}
	// an agent changes the URL and sends the rest back as it saw it: the secrets come back
	var o map[string]any
	if err := json.Unmarshal([]byte(masked), &o); err != nil {
		t.Fatal(err)
	}
	o["url"] = "https://b.test/x"
	back, _ := json.Marshal(o)
	restored := Unmask(back, h)
	var got, want map[string]any
	json.Unmarshal(restored, &got)
	json.Unmarshal([]byte(item), &want)
	want["url"] = "https://b.test/x"
	gb, _ := json.Marshal(got)
	wb, _ := json.Marshal(want)
	if string(gb) != string(wb) {
		t.Fatalf("restored:\n%s\nwant\n%s", gb, wb)
	}
	if u := MaskURL("https://a.test/x/eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijklmnop?api_key=k9&page=2&t={{tok}}&flag"); strings.Contains(u, "k9") ||
		strings.Contains(u, "eyJhbGciOiJIUzI1NiJ9.eyJ") || !strings.Contains(u, "page=2&t={{tok}}&flag") {
		t.Fatalf("MaskURL %s", u)
	}
	vars := MaskVars([]Var{{Key: "token", Value: "t1"}, {Key: "base", Value: "x"}, {Key: "s", Value: "v", Secret: true}, {Key: "auth_token", Value: "{{t}}"}}, Hidden{})
	if vars[0].Value == "t1" || vars[1].Value != "x" || vars[2].Value == "v" || vars[3].Value != "{{t}}" {
		t.Fatalf("vars %+v", vars)
	}
}

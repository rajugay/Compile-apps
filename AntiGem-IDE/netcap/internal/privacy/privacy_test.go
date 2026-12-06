package privacy

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"strings"
	"testing"
	"time"
)

const (
	adID      = "38400000-8cf0-11bd-b23e-10b96e40000d"
	androidID = "9774d56d682e549c"
	app       = "com.some.app"
)

func facts() *Facts {
	pk := []string{app}
	for i := 0; i < 20; i++ {
		pk = append(pk, fmt.Sprintf("com.vendor%d.thing", i))
	}
	return &Facts{AdID: adID, AndroidIDs: map[string]string{app: androidID, "com.other": "0123456789abcdef"},
		Model: "SM-G991B", Brand: "samsung", Manufacturer: "samsung", Fingerprint: "samsung/o1sxxx/o1s:14/UP1A.231005.007/G991BXXSBHWK1:user/release-keys",
		Packages: pk}
}

type findings map[string]Finding

func report(t *testing.T, a *Analyzer, appName string) (AppReport, findings) {
	t.Helper()
	for _, r := range a.Report() {
		if r.App == appName {
			m := findings{}
			for _, f := range r.Findings {
				m[f.Kind] = f
			}
			return r, m
		}
	}
	t.Fatalf("no report for %s", appName)
	return AppReport{}, nil
}

func TestDetectors(t *testing.T) {
	a := New(facts())
	t0 := time.Now()
	n := int64(0)
	add := func(at time.Duration, it Item) {
		n++
		it.ID, it.App, it.Start, it.End = n, app, t0.Add(at), t0.Add(at+50*time.Millisecond)
		if it.Kind == "" {
			it.Kind = "http"
		}
		if it.Scheme == "" {
			it.Scheme = "https"
		}
		a.Add(&it)
	}
	sum := sha256.Sum256([]byte(strings.ToUpper(adID)))
	// 1: the advertising ID (sha256 of the upper-case form, base64) to Facebook in the first second
	add(time.Second, Item{Host: "graph.facebook.com", Path: "/v17.0/123/activities", Body: []byte(`{"aid":"` + base64.StdEncoding.EncodeToString(sum[:]) + `"}`)})
	// 2: the Android ID as hex upper case to the app's own server
	add(2*time.Second, Item{Host: "api.some.app", Path: "/v2/device", Query: "id=" + strings.ToUpper(androidID)})
	// 3: another app's Android ID does not count for this app
	add(3*time.Second, Item{Host: "api.some.app", Path: "/x", Query: "id=0123456789abcdef"})
	// 4: the installed apps list to a third party
	var pk []string
	for i := 0; i < 12; i++ {
		pk = append(pk, fmt.Sprintf(`"com.vendor%d.thing"`, i))
	}
	add(20*time.Second, Item{Host: "collector.example.net", Path: "/apps", Body: []byte(`{"apps":[` + strings.Join(pk, ",") + `,"com.some.app"]}`)})
	// 5: model + brand in a tracker's body (medium); the same only in the User-Agent doesn't count
	add(21*time.Second, Item{Host: "app-measurement.com", Path: "/a", Body: []byte(`{"m":"SM-G991B","b":"Samsung"}`)})
	add(22*time.Second, Item{Host: "api.some.app", Path: "/ua", Headers: [][2]string{{"User-Agent", "Dalvik/2.1.0 (Linux; U; Android 14; SM-G991B Build/UP1A)"}}})
	// 6: precise location to the own server, coarse to a third party
	add(23*time.Second, Item{Host: "api.some.app", Path: "/geo", Body: []byte(`{"pos":{"lat":37.42199,"lng":-122.08405}}`)})
	add(24*time.Second, Item{Host: "weather.example.org", Path: "/w", Query: "lat=37.4&lon=-122.1"})
	// 7: email (form body) and phone (JSON field) to a tracker
	add(25*time.Second, Item{Host: "api.mixpanel.com", Path: "/track", Form: true, Body: []byte("email=jane.doe%40gmail.com&x=1")})
	add(26*time.Second, Item{Host: "api.mixpanel.com", Path: "/engage", Body: []byte(`{"$phone":"+1 (415) 555-2671","t":1700000000000}`)})
	// 8: weak transport
	add(27*time.Second, Item{Host: "img.some.app", Scheme: "http", Path: "/up", BodySize: 10})
	add(28*time.Second, Item{Host: "img.some.app", Scheme: "http", Path: "/pic.png"}) // no body, no cookie: fine
	add(29*time.Second, Item{Host: "old.some.app", Path: "/", TLSVersion: "TLS 1.0"})
	add(30*time.Second, Item{Host: "api.some.app", Path: "/q", Query: "api_key=abcdef123456&page=2"})
	// 9: a passthrough connection to a tracker still counts as contacted
	add(31*time.Second, Item{Host: "sdk.iad-01.braze.com", Kind: "tls"})
	// 10: icon@2x.png is not an email; a timestamp is not a phone number
	add(32*time.Second, Item{Host: "api.some.app", Path: "/i/icon@2x.png", Body: []byte(`{"ts":14155552671}`)})

	r, f := report(t, a, app)
	if r.Flows != 16 || r.Hosts != 9 || r.DurationMs != 31050 {
		t.Fatalf("app: %d flows %d hosts %d ms", r.Flows, r.Hosts, r.DurationMs)
	}
	want := map[string]string{"ad_id": "high", "android_id": "medium", "installed_apps": "high", "device_info": "medium",
		"location": "medium", "email": "high", "phone": "high", "tracker": "low", "plain_http": "low", "weak_tls": "low",
		"secret_in_url": "low", "early": "medium"}
	for k, sev := range want {
		if f[k].Severity != sev {
			t.Errorf("%s: severity %q, want %q (%+v)", k, f[k].Severity, sev, f[k])
		}
	}
	if len(f) != len(want) {
		t.Errorf("findings: %+v", r.Findings)
	}
	if g := f["ad_id"]; g.Count != 1 || g.FirstMs != 0 || g.Hosts[0] != "graph.facebook.com" || !strings.Contains(g.Detail, "sha256") {
		t.Errorf("ad_id: %+v", g)
	}
	if g := f["android_id"]; g.Count != 1 || g.Flows[0] != 2 {
		t.Errorf("android_id: %+v", g)
	}
	if g := f["installed_apps"]; g.Title != "Installed apps list (12 packages)" {
		t.Errorf("installed apps: %+v", g)
	}
	if g := f["device_info"]; g.Count != 1 || g.Hosts[0] != "app-measurement.com" {
		t.Errorf("device info (the User-Agent must not count): %+v", g)
	}
	if g := f["location"]; g.Title != "Precise location" || g.Count != 2 {
		t.Errorf("location: %+v", g)
	}
	if g := f["email"]; !strings.Contains(g.Detail, "j***@gmail.com") || strings.Contains(g.Detail, "jane") || g.Count != 1 {
		t.Errorf("email: %+v", g)
	}
	if g := f["phone"]; !strings.Contains(g.Detail, "+14*******71") || g.Count != 1 {
		t.Errorf("phone: %+v", g)
	}
	if g := f["secret_in_url"]; !strings.Contains(g.Detail, "api_key") {
		t.Errorf("secret in url: %+v", g)
	}
	if g := f["early"]; g.Count != 2 || !strings.Contains(g.Detail, "advertising ID") || strings.Contains(g.Detail, "installed") {
		t.Errorf("early: %+v", g)
	}
	if len(r.Trackers) != 4 || r.Trackers[0].Host != "api.mixpanel.com" || r.Trackers[0].Count != 2 || r.Trackers[0].Company != "Mixpanel" {
		t.Errorf("trackers: %+v", r.Trackers)
	}
	if r.Findings[0].Severity != "high" || r.Findings[len(r.Findings)-1].Severity != "low" {
		t.Errorf("order: %+v", r.Findings)
	}
	text := Summary(a.Report(), "/tmp/r.md", true)
	md := Markdown(a.Report(), "test", time.Now(), true)
	for _, secret := range []string{adID, strings.ToUpper(androidID), androidID, "SM-G991B", "jane.doe", "5552671"} {
		if strings.Contains(text, secret) || strings.Contains(md, secret) {
			t.Fatalf("report shows %q", secret)
		}
	}
	if !strings.Contains(text, "com.some.app · 31 s · 16 flows · 9 hosts") || !strings.Contains(text, "HIGH  Advertising ID: sent to graph.facebook.com (1×) · sha256") {
		t.Fatalf("summary:\n%s", text)
	}
}

func TestNoFactsAndOwnDomains(t *testing.T) {
	a := New(nil)
	a.Add(&Item{ID: 1, App: "com.spotify.music", Kind: "http", Scheme: "https", Host: "spclient.wg.spotify.com", Start: time.Now(),
		Body: []byte(`{"lat":"52.52001","lon":"13.40495"}`)})
	_, f := report(t, a, "com.spotify.music")
	if f["location"].Severity != "medium" || a.HasFacts() {
		t.Fatalf("own server, precise: %+v", f)
	}
	if !strings.Contains(Summary(a.Report(), "", false), "skipped") {
		t.Fatal("the summary says the device checks were skipped")
	}
	for host, own := range map[string]bool{"api.spotify.com": true, "i.scdn.co": false, "audio-ak.spotifycdn.com": true,
		"graph.facebook.com": false, "192.168.1.5": true, "8.8.8.8": false, "spotify.co.uk": true, "x.notspotify.com": true} {
		if ownHost("com.spotify.music", host) != own {
			t.Errorf("ownHost(%s) = %v", host, !own)
		}
	}
	if tr, ok := Tracker("Sub.App-Measurement.com."); !ok || tr.Company != "Google" {
		t.Fatalf("tracker lookup: %+v %v", tr, ok)
	}
	if _, ok := Tracker("measurement.com"); ok {
		t.Fatal("a parent domain is not a tracker")
	}
	if TrackerCount() < 150 {
		t.Fatalf("tracker table has %d entries", TrackerCount())
	}
	_ = hex.EncodeToString
}

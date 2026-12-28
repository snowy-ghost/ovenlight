//go:build e2e

// End-to-end test of sharing against a local Headscale: a shareable app node, an
// invite, a guest device that joins with the key and claims it, the admin port closed
// to guests, feedback, revoke, sync with the device list, and a group invite whose
// guest is then moved to another person. Headscale has no
// Tailscale-compatible API, so the daemon's --dev-headscale adapter stands in for keys
// and devices; the Tailscale API paths are covered by the unit tests against the fake API.
//
//	OVENLIGHT_E2E_HEADSCALE=/path/to/headscale go test -tags e2e ./e2e -v -timeout 15m
package e2e

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"image"
	"image/png"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"testing"
	"time"

	"tailscale.com/tsnet"
)

const baseDomain = "e2e.ovenlight.test"

type rig struct {
	t          *testing.T
	dir        string
	hsBin      string
	hsConfig   string
	controlURL string
	bin        string // ovenlight
	config     string
	state      string
	caPool     *x509.CertPool
	appPort    int
}

func freePort(t *testing.T) int {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	return ln.Addr().(*net.TCPAddr).Port
}

// buildConnector builds the connector at bin as a release builds it, with the tags in
// build-tags and then extra, and fails unless the binary's build info names every tag in
// build-tags, as release-connector.sh's checkstamp does, so the e2e tests what ships.
func buildConnector(t *testing.T, bin, extra string, flags ...string) {
	t.Helper()
	b, err := os.ReadFile(filepath.Join("..", "build-tags"))
	if err != nil {
		t.Fatal(err)
	}
	release := strings.TrimRight(string(b), "\r\n")
	tags := release
	if extra != "" {
		tags += "," + extra
	}
	cmd := exec.Command("go", append(append([]string{"build", "-tags", tags}, flags...), "-o", bin, ".")...)
	cmd.Dir = ".."
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("building %s: %v\n%s", bin, err, out)
	}
	out, err := exec.Command("go", "version", "-m", bin).CombinedOutput()
	if err != nil {
		t.Fatalf("go version -m %s: %v\n%s", bin, err, out)
	}
	var built string
	for _, line := range strings.Split(string(out), "\n") {
		if f := strings.Fields(line); len(f) == 2 && f[0] == "build" && strings.HasPrefix(f[1], "-tags=") {
			built = "," + strings.TrimPrefix(f[1], "-tags=") + ","
		}
	}
	for _, tag := range strings.Split(release, ",") {
		if !strings.Contains(built, ","+tag+",") {
			t.Fatalf("%s was built without the release tag %s:\n%s", bin, tag, out)
		}
	}
}

func (r *rig) hs(args ...string) []byte {
	r.t.Helper()
	out, err := exec.Command(r.hsBin, append([]string{"-c", r.hsConfig}, args...)...).CombinedOutput()
	if err != nil {
		r.t.Fatalf("headscale %v: %v\n%s", args, err, out)
	}
	return out
}

// sv runs the ovenlight CLI. With tty it runs under script(1), so the command sees a
// terminal, as when a person types it; input goes to that terminal.
func (r *rig) sv(tty bool, input string, args ...string) (string, error) {
	r.t.Helper()
	args = append(args, "--config", r.config, "--state", r.state)
	var cmd *exec.Cmd
	switch {
	case tty && runtime.GOOS == "linux":
		// util-linux script takes the command as one shell string, and -e for its exit status.
		quoted := []string{shellQuote(r.bin)}
		for _, a := range args {
			quoted = append(quoted, shellQuote(a))
		}
		cmd = exec.Command("script", "-q", "-e", "-c", strings.Join(quoted, " "), "/dev/null")
	case tty:
		cmd = exec.Command("/usr/bin/script", append([]string{"-q", "/dev/null", r.bin}, args...)...)
	default:
		cmd = exec.Command(r.bin, args...)
	}
	if tty {
		// Type the input once the command is waiting for it, as a person would; script
		// would otherwise pass the end of input to the terminal before the answer.
		stdin, err := cmd.StdinPipe()
		if err != nil {
			r.t.Fatal(err)
		}
		go func() {
			time.Sleep(1500 * time.Millisecond)
			io.WriteString(stdin, input)
		}()
	} else {
		cmd.Stdin = strings.NewReader(input)
	}
	out, err := cmd.CombinedOutput()
	return string(out), err
}

// svJSON runs a command for the JSON on its stdout alone, since --json may put a notice
// on stderr.
func (r *rig) svJSON(args ...string) string {
	r.t.Helper()
	out, err := exec.Command(r.bin, append(args, "--config", r.config, "--state", r.state)...).Output()
	if err != nil {
		r.t.Fatalf("ovenlight %v: %v\n%s", args, err, out)
	}
	return string(out)
}

// unfence is what the connector fenced for agents, or "" when s isn't fenced.
func unfence(s string) string {
	m := regexp.MustCompile(`(?s)^<untrusted-([0-9a-f]+)>(.*)</untrusted-([0-9a-f]+)>$`).FindStringSubmatch(s)
	if m == nil || m[1] != m[3] {
		return ""
	}
	return m[2]
}

// unfenced is out with the connector's fences for agents taken off.
func unfenced(out string) string {
	return regexp.MustCompile(`</?untrusted-[0-9a-f]+>`).ReplaceAllString(out, "")
}

func shellQuote(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

func (r *rig) svOK(args ...string) string {
	r.t.Helper()
	out, err := r.sv(false, "", args...)
	if err != nil {
		r.t.Fatalf("ovenlight %v: %v\n%s", args, err, out)
	}
	return out
}

func (r *rig) start(name string, cmd *exec.Cmd) {
	r.t.Helper()
	logf, err := os.Create(filepath.Join(r.dir, name+".log"))
	if err != nil {
		r.t.Fatal(err)
	}
	cmd.Stdout, cmd.Stderr = logf, logf
	if err := cmd.Start(); err != nil {
		r.t.Fatal(err)
	}
	r.t.Cleanup(func() {
		cmd.Process.Signal(os.Interrupt)
		done := make(chan struct{})
		go func() { cmd.Wait(); close(done) }()
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			cmd.Process.Kill()
		}
		logf.Close()
	})
}

func eventually(t *testing.T, within time.Duration, what string, cond func() (bool, string)) {
	t.Helper()
	deadline := time.Now().Add(within)
	last := ""
	for time.Now().Before(deadline) {
		ok, msg := cond()
		if ok {
			return
		}
		last = msg
		time.Sleep(300 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s (last: %s)", what, last)
}

// writeCerts makes a CA and a wildcard certificate for the test domain; Headscale
// can't issue ts.net certificates.
func (r *rig) writeCerts() (certFile, keyFile string) {
	caKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	ca := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "ovenlight e2e CA"}, IsCA: true,
		BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour)}
	caDER, _ := x509.CreateCertificate(rand.Reader, ca, ca, &caKey.PublicKey, caKey)
	caCert, _ := x509.ParseCertificate(caDER)
	leafKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	leaf := &x509.Certificate{SerialNumber: big.NewInt(2), Subject: pkix.Name{CommonName: "*." + baseDomain}, DNSNames: []string{"*." + baseDomain},
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour)}
	leafDER, _ := x509.CreateCertificate(rand.Reader, leaf, caCert, &leafKey.PublicKey, caKey)
	keyDER, _ := x509.MarshalECPrivateKey(leafKey)
	certFile, keyFile = filepath.Join(r.dir, "leaf.pem"), filepath.Join(r.dir, "leaf.key")
	os.WriteFile(certFile, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: leafDER}), 0o600)
	os.WriteFile(keyFile, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER}), 0o600)
	r.caPool = x509.NewCertPool()
	r.caPool.AddCert(caCert)
	return certFile, keyFile
}

func (r *rig) startHeadscale() {
	port, metrics, grpc := freePort(r.t), freePort(r.t), freePort(r.t)
	r.controlURL = fmt.Sprintf("http://127.0.0.1:%d", port)
	policy := `{
	"tagOwners": {
		"tag:ovenlight-app-echo": ["owner@"],
		"tag:ovenlight-guest-echo": ["owner@"],
		"tag:ovenlight-app-notes": ["owner@"],
		"tag:ovenlight-guest-notes": ["owner@"],
	},
	"acls": [
		// What setup-sharing and publish --shareable produce from the default policy for
		// two apps, with Headscale's user syntax for the owner.
		{"action": "accept", "src": ["owner@"], "dst": ["owner@:*", "tag:ovenlight-app-echo:*", "tag:ovenlight-app-notes:*"]},
		{"action": "accept", "src": ["tag:ovenlight-guest-echo"], "dst": ["tag:ovenlight-app-echo:443"]},
		{"action": "accept", "src": ["tag:ovenlight-guest-notes"], "dst": ["tag:ovenlight-app-notes:443"]},
	],
}`
	os.WriteFile(filepath.Join(r.dir, "policy.hujson"), []byte(policy), 0o600)
	cfg := fmt.Sprintf(`server_url: %s
listen_addr: 127.0.0.1:%d
metrics_listen_addr: 127.0.0.1:%d
grpc_listen_addr: 127.0.0.1:%d
grpc_allow_insecure: false
noise:
  private_key_path: %[5]s/noise_private.key
prefixes:
  v4: 100.64.0.0/10
  v6: fd7a:115c:a1e0::/48
  allocation: sequential
derp:
  server:
    enabled: false
  urls:
    - https://controlplane.tailscale.com/derpmap/default
  paths: []
  auto_update_enabled: false
  update_frequency: 24h
disable_check_updates: true
node:
  expiry: 0
database:
  type: sqlite
  sqlite:
    path: %[5]s/db.sqlite
    write_ahead_log: true
log:
  level: info
  format: text
policy:
  mode: file
  path: %[5]s/policy.hujson
dns:
  magic_dns: true
  base_domain: %[6]s
  override_local_dns: false
  nameservers:
    global: []
    split: {}
  search_domains: []
  extra_records: []
unix_socket: %[5]s/hs.sock
unix_socket_permission: "0770"
logtail:
  enabled: false
taildrop:
  enabled: false
`, r.controlURL, port, metrics, grpc, r.dir, baseDomain)
	r.hsConfig = filepath.Join(r.dir, "headscale.yaml")
	os.WriteFile(r.hsConfig, []byte(cfg), 0o600)
	r.start("headscale", exec.Command(r.hsBin, "-c", r.hsConfig, "serve"))
	eventually(r.t, 30*time.Second, "headscale", func() (bool, string) {
		out, err := exec.Command(r.hsBin, "-c", r.hsConfig, "users", "list").CombinedOutput()
		return err == nil, string(out)
	})
}

type hsNode struct {
	ID        json.Number `json:"id"`
	GivenName string      `json:"given_name"`
	Tags      []string    `json:"tags"`
	Forced    []string    `json:"forced_tags"`
	Valid     []string    `json:"valid_tags"`
}

func (n hsNode) tags() []string { return append(append(n.Tags, n.Forced...), n.Valid...) }

func (r *rig) nodes() []hsNode {
	var nodes []hsNode
	if err := json.Unmarshal(r.hs("nodes", "list", "-o", "json"), &nodes); err != nil {
		r.t.Fatal(err)
	}
	return nodes
}

func (r *rig) keyCount() int {
	var keys []json.RawMessage
	json.Unmarshal(r.hs("preauthkeys", "list", "-o", "json"), &keys)
	return len(keys)
}

// probe is a device on the test tailnet: the owner's phone or a guest's.
type probe struct {
	srv *tsnet.Server
	hc  *http.Client
}

func (r *rig) join(name, key string) (*probe, error) {
	srv := &tsnet.Server{Dir: filepath.Join(r.dir, "probe-"+name), Hostname: name, AuthKey: key, ControlURL: r.controlURL,
		Logf: func(string, ...any) {}}
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	if _, err := srv.Up(ctx); err != nil {
		srv.Close()
		return nil, err
	}
	hc := srv.HTTPClient()
	tr := hc.Transport.(*http.Transport).Clone()
	tr.TLSClientConfig = &tls.Config{RootCAs: r.caPool}
	hc.Transport, hc.Timeout = tr, 15*time.Second
	r.t.Cleanup(func() { srv.Close() })
	return &probe{srv: srv, hc: hc}, nil
}

func (p *probe) do(method, url string, body string, header map[string]string) (int, string, error) {
	req, _ := http.NewRequest(method, url, strings.NewReader(body))
	for k, v := range header {
		req.Header.Set(k, v)
	}
	resp, err := p.hc.Do(req)
	if err != nil {
		return 0, "", err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(b), nil
}

func (p *probe) must(t *testing.T, method, url, body string, header map[string]string, wantCode int) string {
	t.Helper()
	var code int
	var out string
	var err error
	// The first request after a join can race the netmap; retry briefly.
	eventually(t, 20*time.Second, method+" "+url, func() (bool, string) {
		code, out, err = p.do(method, url, body, header)
		if err != nil {
			return false, err.Error()
		}
		return true, ""
	})
	if code != wantCode {
		t.Fatalf("%s %s: HTTP %d, want %d: %s", method, url, code, wantCode, out)
	}
	return out
}

// appPage is the Fetch Metadata the app's page in Ovenlight sends as it opens, which counts
// as opening the app.
var appPage = map[string]string{"Sec-Fetch-Site": "none", "Sec-Fetch-Mode": "navigate", "Sec-Fetch-Dest": "document"}

// linkPattern finds the universal link; its fields ride in the fragment.
var linkPattern = regexp.MustCompile(`https://ovenlight\.app/join#[^\s\x1b]+`)

func keyFromLink(t *testing.T, link string) string {
	t.Helper()
	u, err := url.Parse(link)
	if err != nil {
		t.Fatalf("bad link %q", link)
	}
	q, err := url.ParseQuery(u.EscapedFragment())
	if err != nil || q.Get("key") == "" {
		t.Fatalf("bad link %q", link)
	}
	return q.Get("key")
}

func pngBase64() string {
	var buf bytes.Buffer
	png.Encode(&buf, image.NewGray(image.Rect(0, 0, 32, 16)))
	return base64.StdEncoding.EncodeToString(buf.Bytes())
}

// echoApp answers with the request headers it got, and /stream sends a line every
// 200 ms until the client goes away.
func echoApp(t *testing.T) int {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/stream" {
			w.Header().Set("Content-Type", "text/plain")
			for i := 0; ; i++ {
				if _, err := fmt.Fprintf(w, "tick %d\n", i); err != nil {
					return
				}
				w.(http.Flusher).Flush()
				select {
				case <-r.Context().Done():
					return
				case <-time.After(200 * time.Millisecond):
				}
			}
		}
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]any{"path": r.URL.Path, "headers": r.Header})
	})}
	go srv.Serve(ln)
	t.Cleanup(func() { srv.Close() })
	return ln.Addr().(*net.TCPAddr).Port
}

func headersOf(t *testing.T, body string) http.Header {
	t.Helper()
	var out struct {
		Headers http.Header `json:"headers"`
	}
	if err := json.Unmarshal([]byte(body), &out); err != nil {
		t.Fatalf("not the echo app's answer: %s", body)
	}
	return out.Headers
}

func TestSharingEndToEnd(t *testing.T) {
	hsBin := os.Getenv("OVENLIGHT_E2E_HEADSCALE")
	if hsBin == "" {
		t.Skip("set OVENLIGHT_E2E_HEADSCALE to a headscale binary")
	}
	dir, err := os.MkdirTemp("/tmp", "sv-e2e-") // unix socket paths must stay short
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if !t.Failed() {
			os.RemoveAll(dir)
		} else {
			t.Logf("logs kept in %s", dir)
		}
	})
	os.Setenv("TS_DISABLE_PORTMAPPER", "1")
	r := &rig{t: t, dir: dir, hsBin: hsBin, config: filepath.Join(dir, "cfg", "config.json"), state: filepath.Join(dir, "st")}

	r.bin = filepath.Join(dir, "ovenlight")
	buildConnector(t, r.bin, "")
	certFile, keyFile := r.writeCerts()
	r.startHeadscale()
	r.hs("users", "create", "owner")
	var users []struct {
		ID json.Number `json:"id"`
	}
	json.Unmarshal(r.hs("users", "list", "-o", "json"), &users)
	var ownerKey struct {
		Key string `json:"key"`
	}
	json.Unmarshal(r.hs("preauthkeys", "create", "-u", users[0].ID.String(), "--reusable", "-e", "1h", "-o", "json"), &ownerKey)

	// 1. The connector publishes an app the ordinary way (owned by the user).
	r.appPort = echoApp(t)
	r.svOK("publish", "--port", fmt.Sprint(r.appPort), "--name", "Echo", "--slug", "echo")
	daemon := exec.Command(r.bin, "run", "--config", r.config, "--state", r.state, "--control-url", r.controlURL, "--auth-key", ownerKey.Key,
		"--dev-tls-cert", certFile, "--dev-tls-key", keyFile, "--dev-headscale", hsBin, "--dev-headscale-config", r.hsConfig)
	daemon.Env = append(os.Environ(), "OVENLIGHT_DEV=1", "TS_NO_LOGS_NO_SUPPORT=1")
	r.start("connector", daemon)
	var nodeUser string
	eventually(t, 60*time.Second, "the echo node to serve", func() (bool, string) {
		out := r.svJSON("status", "--json")
		var st struct {
			Apps []struct {
				State    string `json:"state"`
				NodeUser string `json:"nodeUser"`
			} `json:"apps"`
		}
		json.Unmarshal([]byte(out), &st)
		if len(st.Apps) == 1 && st.Apps[0].State == "serving" {
			nodeUser = unfence(st.Apps[0].NodeUser) // fenced until an owner is recorded
			return true, ""
		}
		return false, out
	})
	appURL := "https://echo." + baseDomain

	owner, err := r.join("owner-phone", ownerKey.Key)
	if err != nil {
		t.Fatal(err)
	}
	h := headersOf(t, owner.must(t, "GET", appURL+"/", "", map[string]string{"Ovenlight-Role": "guest"}, 200))
	if h.Get("Ovenlight-Role") != "owner" || h.Get("Ovenlight-User-Id") != nodeUser {
		t.Fatalf("owner headers before sharing: %v", h)
	}
	t.Logf("owner login %q reaches the untagged app node", nodeUser)

	// 2. Sharing set up (the policy is Headscale's file; the owner goes in the config),
	// then the app becomes shareable: a tagged node under the same name.
	var cfg map[string]any
	b, _ := os.ReadFile(r.config)
	json.Unmarshal(b, &cfg)
	cfg["owner"], cfg["ownerLabel"] = nodeUser, "Owen"
	b, _ = json.Marshal(cfg)
	os.WriteFile(r.config, b, 0o600)
	out := r.svOK("publish", "--slug", "echo", "--shareable")
	if !strings.Contains(out, "runs as a shareable app node") {
		t.Fatalf("publish --shareable:\n%s", out)
	}
	var echoNodes []hsNode
	for _, n := range r.nodes() {
		if strings.HasPrefix(n.GivenName, "echo") {
			echoNodes = append(echoNodes, n)
		}
	}
	if len(echoNodes) != 1 || echoNodes[0].GivenName != "echo" || !strings.Contains(strings.Join(echoNodes[0].tags(), ","), "tag:ovenlight-app-echo") {
		t.Fatalf("after conversion, echo nodes = %+v", echoNodes)
	}
	t.Logf("echo is now node %s tagged %v", echoNodes[0].ID, echoNodes[0].tags())

	// The owner still gets in, on both ports, as the configured owner, opening the app as
	// its page in Ovenlight does, which Keep Warm counts.
	h = headersOf(t, owner.must(t, "GET", appURL+"/", "", appPage, 200))
	if h.Get("Ovenlight-Role") != "owner" {
		t.Fatalf("owner headers after tagging: %v", h)
	}
	adminURL := appURL + ":8443"
	if out := owner.must(t, "GET", adminURL+"/v1/apps", "", nil, 200); !strings.Contains(out, `"shareable":true`) || !strings.Contains(out, `"online":true`) {
		t.Fatalf("admin apps: %s", out)
	}
	owner.must(t, "POST", adminURL+"/v1/invites", `{"to":"Kim","app":"echo"}`, nil, 403) // no X-Ovenlight-Request header
	// Guests never wait for the owner's approval, so there is nothing to approve.
	if out := owner.must(t, "GET", adminURL+"/v1/guests", "", nil, 200); strings.Contains(out, "pendingApproval") {
		t.Fatalf("admin guests: %s", out)
	}
	owner.must(t, "POST", adminURL+"/v1/devices/1/approve", "", map[string]string{"X-Ovenlight-Request": "1"}, 404)

	// 3. Share from the terminal. Without a terminal the CLI refuses.
	if out, err := r.sv(false, "", "share", "echo", "--to", "Sam"); err == nil || !strings.Contains(out, "so you run it yourself in a terminal window. Open one and run:") {
		t.Fatalf("share without a terminal: %v\n%s", err, out)
	}
	keysBefore := r.keyCount()
	out, err = r.sv(true, "", "share", "echo", "--to", "Sam")
	if err != nil {
		t.Fatalf("share: %v\n%s", err, out)
	}
	link := linkPattern.FindString(out)
	if link == "" || !strings.Contains(out, "▀") || !strings.Contains(out, "I'm sharing Echo with you in Ovenlight") || strings.Contains(out, "approv") {
		t.Fatalf("share output:\n%s", out)
	}
	if r.keyCount() != keysBefore+1 {
		t.Fatalf("keys %d -> %d", keysBefore, r.keyCount())
	}
	samKey := keyFromLink(t, link)

	// 4. Sam's phone joins with the key: until it claims, the connector has no record of it,
	// and says so with a code that has no phone delete the app.
	sam, err := r.join("sam-iphone", samKey)
	if err != nil {
		t.Fatalf("guest join: %v", err)
	}
	if out := sam.must(t, "GET", appURL+"/", "", nil, 403); !strings.Contains(out, "This computer has no record of your invite. Ask the person who shared this app.") {
		t.Fatalf("unclaimed guest: %s", out)
	}
	if res, err := sam.hc.Get(appURL + "/"); err != nil {
		t.Fatalf("unclaimed guest: %v", err)
	} else if res.Body.Close(); res.StatusCode != 403 || res.Header.Get("Ovenlight-Error") != "unknown_caller" {
		t.Fatalf("unclaimed guest: HTTP %d, code %q", res.StatusCode, res.Header.Get("Ovenlight-Error"))
	}
	// The phone acts only on the code, never the text.
	if out := sam.must(t, "POST", appURL+"/__ovenlight/claim", `{"key":"wrong"}`, nil, 403); !strings.Contains(out, `"code":"not_invited"`) {
		t.Fatalf("wrong key: %s", out)
	}
	if out := sam.must(t, "POST", appURL+"/__ovenlight/claim", fmt.Sprintf(`{"key":%q}`, samKey), nil, 200); !strings.Contains(out, `"name":"Sam"`) {
		t.Fatalf("claim: %s", out)
	}
	// The app's node runs no peer API server, so a guest's device has nothing there to ask
	// for a name on the owner's networks.
	guestClient, err := sam.srv.LocalClient()
	if err != nil {
		t.Fatalf("guest's local client: %v", err)
	}
	guestStatus, err := guestClient.Status(context.Background())
	if err != nil {
		t.Fatalf("guest's status: %v", err)
	}
	guestSees := false
	for _, peer := range guestStatus.Peer {
		if strings.HasPrefix(peer.DNSName, "echo.") {
			guestSees = true
			if len(peer.PeerAPIURL) != 0 {
				t.Fatalf("the app's node offers a guest's device its peer API: %v", peer.PeerAPIURL)
			}
		}
	}
	if !guestSees {
		t.Fatal("the guest's device doesn't list the app's node")
	}
	h = headersOf(t, sam.must(t, "GET", appURL+"/page", "", map[string]string{"Ovenlight-Role": "owner", "Tailscale-User-Login": nodeUser, "ovenlight_user": "x"}, 200))
	if h.Get("Ovenlight-Role") != "guest" || h.Get("Ovenlight-User") != "Sam" || !strings.HasPrefix(h.Get("Ovenlight-User-Id"), "guest:") || h.Get("Tailscale-User-Login") != "" {
		t.Fatalf("guest headers: %v", h)
	}
	t.Logf("guest headers: Ovenlight-Role=%s Ovenlight-User=%s Ovenlight-User-Id=%s", h.Get("Ovenlight-Role"), h.Get("Ovenlight-User"), h.Get("Ovenlight-User-Id"))
	samID := h.Get("Ovenlight-User-Id")
	if out := sam.must(t, "GET", appURL+"/__ovenlight/whoami", "", nil, 200); !strings.Contains(out, `"role":"guest"`) || !strings.Contains(out, `"owner":"Owen"`) {
		t.Fatalf("whoami: %s", out)
	}

	// 4b. Keep Warm. The owner's copy holds what the owner opened, asked again as the
	// owner and marked as a copy. A guest gets none until the owner turns copies on for
	// guests, from a terminal, and then gets their own, never the owner's.
	type copyManifest struct {
		Entries []struct{ Path, Body string } `json:"entries"`
	}
	copyBody := func(p *probe, man copyManifest, path string, wantCode int) string {
		t.Helper()
		for _, e := range man.Entries {
			if e.Path == path {
				return p.must(t, "GET", appURL+"/__ovenlight/copy/"+e.Body, "", nil, wantCode)
			}
		}
		t.Fatalf("%s isn't in the copy: %+v", path, man)
		return ""
	}
	var ownerCopy copyManifest
	json.Unmarshal([]byte(owner.must(t, "GET", appURL+"/__ovenlight/copy", "", nil, 200)), &ownerCopy)
	h = headersOf(t, copyBody(owner, ownerCopy, "/", 200))
	if h.Get("Ovenlight-Copy") != "1" || h.Get("Ovenlight-Role") != "owner" || h.Get("Ovenlight-User-Id") != nodeUser {
		t.Fatalf("the owner's copy was asked as: %v", h)
	}
	// With no setting saved, one may have been lost, and a 404 would delete a copy Sam's phone holds.
	if out := sam.must(t, "GET", appURL+"/__ovenlight/copy", "", nil, 503); !strings.Contains(out, `"code":"unavailable"`) {
		t.Fatalf("a guest's copy with no Keep Warm setting saved: %s", out)
	}
	r.svOK("publish", "--slug", "echo", "--keep-warm", "owner")
	if out := sam.must(t, "GET", appURL+"/__ovenlight/copy", "", nil, 404); !strings.Contains(out, `"code":"not_found"`) {
		t.Fatalf("a guest's copy while only the owner keeps one: %s", out)
	}
	if out, err := r.sv(false, "", "publish", "--slug", "echo", "--keep-warm", "everyone"); err == nil || !strings.Contains(out, "terminal") {
		t.Fatalf("guests' copies turned on without a terminal: %v\n%s", err, out)
	}
	if out, err := r.sv(true, "", "publish", "--slug", "echo", "--keep-warm", "everyone"); err != nil || !strings.Contains(out, "your guests' phones keep a copy") {
		t.Fatalf("publish --keep-warm everyone: %v\n%s", err, out)
	}
	var samCopy copyManifest
	eventually(t, 10*time.Second, "sam's copy", func() (bool, string) {
		sam.do("GET", appURL+"/", "", appPage) // a copy is of what Sam opens once the setting covers guests
		code, out, err := sam.do("GET", appURL+"/__ovenlight/copy", "", nil)
		json.Unmarshal([]byte(out), &samCopy)
		return err == nil && code == 200, out
	})
	h = headersOf(t, copyBody(sam, samCopy, "/", 200))
	if h.Get("Ovenlight-Role") != "guest" || h.Get("Ovenlight-User-Id") != samID || h.Get("Ovenlight-Copy") != "1" {
		t.Fatalf("sam's copy was asked as: %v", h)
	}
	copyBody(sam, ownerCopy, "/", 404) // the owner's page, by its hash
	t.Log("Keep Warm: each person's copy is their own")

	// The admin port is closed to guests by the policy: the connection never opens.
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	if c, err := sam.srv.Dial(ctx, "tcp", "echo."+baseDomain+":8443"); err == nil {
		c.Close()
		cancel()
		t.Fatal("a guest reached the admin port")
	}
	cancel()
	t.Log("guest denied :8443 at the network layer")

	// The key was single use.
	if _, err := r.join("thief-phone", samKey); err == nil {
		t.Fatal("the invite key worked twice")
	}

	// 5. Feedback with a screenshot, read back by the owner.
	fb := fmt.Sprintf(`{"note":"the button overlaps","pageUrl":"%s/page","screenshotPngBase64":%q}`, appURL, pngBase64())
	sam.must(t, "POST", appURL+"/__ovenlight/feedback", fb, nil, 200)
	out = r.svJSON("feedback", "--json")
	var items []struct {
		ID, From, Note, PageURL, ScreenshotPath string
	}
	json.Unmarshal([]byte(out), &items)
	// What Sam wrote, and the page's address, which the page chose, come fenced for agents.
	if len(items) != 1 || unfence(items[0].From) != "Sam" || unfence(items[0].PageURL) != appURL+"/page" || items[0].ScreenshotPath == "" {
		t.Fatalf("feedback: %s", out)
	}
	if shot := owner.must(t, "GET", adminURL+"/v1/feedback/"+items[0].ID+"/screenshot", "", nil, 200); !strings.HasPrefix(shot, "\x89PNG") {
		t.Fatal("screenshot through the admin API isn't a PNG")
	}
	if out := r.svOK("status"); !strings.Contains(out, "Feedback: 1") || !strings.Contains(out, ", 1 guest, ") {
		t.Fatalf("status:\n%s", out)
	}

	// 5b. A second app shared with Sam: Sam's phone gets its tag too (no second device),
	// claims it with the new key as the same user, and revoking it takes only that tag away.
	r.svOK("publish", "--port", fmt.Sprint(echoApp(t)), "--name", "Notes", "--slug", "notes", "--shareable") // a port of its own
	notesURL := "https://notes." + baseDomain
	out, err = r.sv(true, "", "share", "notes", "--to", "Sam", "--existing")
	if err != nil || !strings.Contains(out, "it adds Notes when the link is opened there") {
		t.Fatalf("share notes: %v\n%s", err, out)
	}
	notesKey := keyFromLink(t, linkPattern.FindString(out))
	samTags := func() string {
		for _, n := range r.nodes() {
			if n.GivenName == "sam-iphone" {
				return strings.Join(n.tags(), ",")
			}
		}
		return "(gone)"
	}
	if tags := samTags(); !strings.Contains(tags, "tag:ovenlight-guest-echo") || !strings.Contains(tags, "tag:ovenlight-guest-notes") {
		t.Fatalf("sam-iphone tags after the second invite: %s", tags)
	}
	sam.must(t, "POST", notesURL+"/__ovenlight/claim", fmt.Sprintf(`{"key":%q}`, notesKey), nil, 200)
	if id := headersOf(t, sam.must(t, "GET", notesURL+"/page", "", nil, 200)).Get("Ovenlight-User-Id"); id != samID {
		t.Fatalf("Sam is %s on notes, %s on echo", id, samID)
	}
	out = r.svOK("revoke", "Sam", "--app", "notes")
	if !strings.Contains(unfenced(out), "Removed Sam from notes") || !strings.Contains(out, "keeps your other apps") {
		t.Fatalf("revoke notes:\n%s", out)
	}
	if tags := samTags(); strings.Contains(tags, "notes") || !strings.Contains(tags, "tag:ovenlight-guest-echo") {
		t.Fatalf("sam-iphone tags after revoking notes: %s", tags)
	}
	eventually(t, 20*time.Second, "notes to be closed to Sam at the network layer", func() (bool, string) {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		c, err := sam.srv.Dial(ctx, "tcp", "notes."+baseDomain+":443")
		if err == nil {
			c.Close()
		}
		return err != nil, fmt.Sprint(err)
	})
	sam.must(t, "GET", appURL+"/", "", nil, 200)
	t.Log("second app: tag union on one device, then only that tag removed")

	// 6. Revoke: an open stream ends, the device is deleted, requests fail.
	req, _ := http.NewRequest("GET", appURL+"/stream", nil)
	resp, err := sam.hc.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	streamDone := make(chan time.Time, 1)
	go func() {
		br := bufio.NewReader(resp.Body)
		for {
			if _, err := br.ReadString('\n'); err != nil {
				streamDone <- time.Now()
				return
			}
		}
	}()
	time.Sleep(500 * time.Millisecond)
	revokedAt := time.Now()
	out = r.svOK("revoke", "Sam")
	if !strings.Contains(unfenced(out), "Removed Sam from echo") || !strings.Contains(out, "Deleted device") {
		t.Fatalf("revoke:\n%s", out)
	}
	select {
	case at := <-streamDone:
		t.Logf("guest's open stream ended %v after revoke", at.Sub(revokedAt).Round(time.Millisecond))
	case <-time.After(5 * time.Second):
		t.Fatal("the guest's open stream survived the revoke")
	}
	resp.Body.Close()
	eventually(t, 20*time.Second, "the revoked guest to be cut off", func() (bool, string) {
		code, body, err := sam.do("GET", appURL+"/", "", nil)
		return err != nil || code == 403, fmt.Sprintf("%d %s", code, body)
	})
	for _, n := range r.nodes() {
		if n.GivenName == "sam-iphone" {
			t.Fatal("the guest device is still in the tailnet")
		}
	}

	// 7. An invite from the owner's phone (the Ovenlight path), then the device is deleted
	// elsewhere: the sync notices.
	out = owner.must(t, "POST", adminURL+"/v1/invites", `{"to":"Kim","app":"echo"}`, map[string]string{"X-Ovenlight-Request": "1"}, 200)
	var shared struct {
		Link string `json:"link"`
	}
	json.Unmarshal([]byte(out), &shared)
	kim, err := r.join("kim-iphone", keyFromLink(t, shared.Link))
	if err != nil {
		t.Fatal(err)
	}
	kim.must(t, "POST", appURL+"/__ovenlight/claim", fmt.Sprintf(`{"key":%q}`, keyFromLink(t, shared.Link)), nil, 200)
	kim.must(t, "GET", appURL+"/", "", nil, 200)
	for _, n := range r.nodes() {
		if n.GivenName == "kim-iphone" {
			r.hs("nodes", "delete", "-i", n.ID.String(), "--force")
		}
	}
	// One device list may be incomplete, so a sync that lacks Kim's device keeps her, and
	// one a relistAfter (90 seconds, sharing.go) after it removes her.
	out, _ = r.sv(false, "", "guests", "--sync", "--all")
	if strings.Contains(out, "device deleted from the tailnet") {
		t.Fatalf("guests after one sync without the device:\n%s", out)
	}
	time.Sleep(91 * time.Second)
	out, _ = r.sv(false, "", "guests", "--sync", "--all")
	if !strings.Contains(out, "device deleted from the tailnet") {
		t.Fatalf("guests after a second sync without the device:\n%s", out)
	}
	if code, _, err := kim.do("GET", appURL+"/", "", nil); err == nil && code == 200 {
		t.Fatal("a guest whose device was deleted still gets in")
	}

	// 7b. A group invite from the owner's phone, listed apart from personal invites: Lee's
	// phone joins with it under the name typed there, another phone can't take his name,
	// and moving his only phone to someone new renames him, keeping his user ID.
	out = owner.must(t, "POST", adminURL+"/v1/invites", `{"group":"Family chat","app":"echo"}`, map[string]string{"X-Ovenlight-Request": "1"}, 200)
	var group struct {
		Link   string
		Invite struct{ ID string }
	}
	json.Unmarshal([]byte(out), &group)
	if !strings.Contains(group.Link, "group=1") || !strings.Contains(group.Link, "v=2") || group.Invite.ID == "" {
		t.Fatalf("group invite: %s", out)
	}
	groupKey := keyFromLink(t, group.Link)
	var lists struct {
		Invites      []struct{ ID string }
		GroupInvites []struct{ ID string } `json:"groupInvites"`
	}
	json.Unmarshal([]byte(owner.must(t, "GET", adminURL+"/v1/guests", "", nil, 200)), &lists)
	if len(lists.GroupInvites) != 1 || lists.GroupInvites[0].ID != group.Invite.ID {
		t.Fatalf("GET /v1/guests lists the group invites as %+v", lists)
	}
	for _, inv := range lists.Invites {
		if inv.ID == group.Invite.ID {
			t.Fatalf("the group invite is among the personal ones: %+v", lists)
		}
	}
	lee, err := r.join("lee-iphone", groupKey)
	if err != nil {
		t.Fatal(err)
	}
	if out := lee.must(t, "POST", appURL+"/__ovenlight/claim", fmt.Sprintf(`{"key":%q}`, groupKey), nil, 400); !strings.Contains(out, `"code":"bad_request"`) {
		t.Fatalf("group claim without a name: %s", out)
	}
	if out := lee.must(t, "POST", appURL+"/__ovenlight/claim", fmt.Sprintf(`{"key":%q,"name":"Lee"}`, groupKey), nil, 200); !strings.Contains(out, `"name":"Lee"`) {
		t.Fatalf("group claim: %s", out)
	}
	leeID := headersOf(t, lee.must(t, "GET", appURL+"/page", "", nil, 200)).Get("Ovenlight-User-Id")
	other, err := r.join("other-iphone", groupKey)
	if err != nil {
		t.Fatal(err)
	}
	if out := other.must(t, "POST", appURL+"/__ovenlight/claim", fmt.Sprintf(`{"key":%q,"name":"LEE"}`, groupKey), nil, 409); !strings.Contains(out, `"code":"name_taken"`) {
		t.Fatalf("a group claim under Lee's name: %s", out)
	}
	var list struct {
		Guests []struct {
			DeviceID string `json:"deviceId"`
			Name     string `json:"name"`
		} `json:"guests"`
	}
	json.Unmarshal([]byte(r.svJSON("guests", "--json")), &list)
	leeDevice := ""
	for _, g := range list.Guests {
		if unfence(g.Name) == "Lee" {
			leeDevice = g.DeviceID
		}
	}
	out, err = r.sv(true, "", "guests", "--move", leeDevice, "--to", "Lee Park")
	if err != nil || !strings.Contains(unfenced(out), "from Lee to Lee Park: Echo") {
		t.Fatalf("guests --move: %v\n%s", err, out)
	}
	if h := headersOf(t, lee.must(t, "GET", appURL+"/page", "", nil, 200)); h.Get("Ovenlight-User-Id") != leeID || h.Get("Ovenlight-User") != "Lee Park" {
		t.Fatalf("after the move the app sees %s as %q, before %s", h.Get("Ovenlight-User-Id"), h.Get("Ovenlight-User"), leeID)
	}
	t.Log("group invite: listed apart, joined under a typed name, a taken name refused, the only phone renamed")

	// 8. Doctor sees a tagged node and the admin API.
	out, _ = r.sv(false, "", "doctor", "--json")
	if !strings.Contains(out, `"id": "shareable-node"`) || !strings.Contains(out, "runs as a tagged app node") || !strings.Contains(out, `"id": "admin-api"`) {
		t.Fatalf("doctor:\n%s", out)
	}
}

package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi/tsapitest"
)

const defaultPolicy = `// Example/default ACLs for unrestricted connections.
{
	"acls": [
		// Allow all connections.
		{"action": "accept", "src": ["*"], "dst": ["*:*"]},
	],
}
`

// setupFixture is a fake tailnet with the owner's laptop and phone online and one
// untagged app node, plus a connector whose app node sees the laptop.
func setupFixture(t *testing.T, answer string) (*tsapitest.Fake, *setupRun, *strings.Builder) {
	t.Helper()
	f := tsapitest.New()
	t.Cleanup(f.Close)
	f.SetPolicy([]byte(defaultPolicy))
	f.Devices = []tsapi.Device{
		{ID: "1", NodeID: "nMBP", Name: "mbp.tail1.ts.net", Hostname: "mbp", User: "alex@example.com", Authorized: true},
		{ID: "2", NodeID: "nPhone", Name: "iphone.tail1.ts.net", Hostname: "iphone", User: "alex@example.com", Authorized: true},
		{ID: "3", NodeID: "nCoach", Name: "coach.tail1.ts.net", Hostname: "coach", User: "alex@example.com", Authorized: true},
	}
	client, err := tsapi.New(f.TokenCredentials(), nil)
	if err != nil {
		t.Fatal(err)
	}
	out := &strings.Builder{}
	run := &setupRun{api: client, in: bufio.NewReader(strings.NewReader(answer)), out: out, stateDir: t.TempDir(),
		owner: "alex@example.com", settleMin: 0, settleMax: 200 * time.Millisecond, poll: 20 * time.Millisecond,
		health: func() (map[string][]peerInfo, error) {
			return map[string][]peerInfo{"coach": {{ID: "nMBP", Login: "alex@example.com", Online: true}}}, nil
		}}
	return f, run, out
}

func TestSetupSharingAppliesAfterYes(t *testing.T) {
	f, run, out := setupFixture(t, "yes\n")
	changed, err := run.apply(t.Context())
	if err != nil || !changed {
		t.Fatalf("apply: changed=%v err=%v\n%s", changed, err, out)
	}
	if len(f.PolicyWrites) != 1 {
		t.Fatalf("%d policy writes, want 1", len(f.PolicyWrites))
	}
	want, _, _, _ := policy.Plan([]byte(defaultPolicy), policyDevices(f.Devices), policy.Config{Owner: "alex@example.com"})
	if string(f.Policy) != string(want) {
		t.Errorf("stored policy isn't the plan:\n%s", f.Policy)
	}
	for _, s := range []string{`"dst": ["autogroup:member:*"]`, "Safety report", "never your devices", "Type yes", "Done:"} {
		if !strings.Contains(out.String(), s) {
			t.Errorf("output lacks %q:\n%s", s, out)
		}
	}
	// The backup is the original policy, readable only by the owner.
	path, body, err := latestBackup(run.stateDir)
	if err != nil || string(body) != defaultPolicy {
		t.Fatalf("backup: %v %q", err, body)
	}
	for _, p := range []string{path, filepath.Dir(path)} {
		if err := jsonfile.CheckPrivate(p); err != nil {
			t.Error(err)
		}
	}
	if f.RequestCount("POST /api/v2/tailnet/-/acl/validate") != 1 {
		t.Error("the policy wasn't validated before writing")
	}

	// Running again finds nothing to do and writes nothing.
	_, run2, _ := setupFixture(t, "")
	run2.api = run.api
	if changed, err := run2.apply(t.Context()); err != nil || changed || len(f.PolicyWrites) != 1 {
		t.Errorf("second run: changed=%v err=%v writes=%d", changed, err, len(f.PolicyWrites))
	}
}

func TestSetupSharingNeedsTheWordYes(t *testing.T) {
	for _, answer := range []string{"", "y\n", "no\n", "YES please\n"} {
		f, run, _ := setupFixture(t, answer)
		if _, err := run.apply(t.Context()); !errors.Is(err, errNotConfirmed) {
			t.Errorf("answer %q: err = %v", answer, err)
		}
		if len(f.PolicyWrites) != 0 || f.RequestCount("POST /api/v2/tailnet/-/acl/validate") != 0 {
			t.Errorf("answer %q changed something", answer)
		}
	}
}

func TestSetupSharingConflictChangesNothing(t *testing.T) {
	f, run, _ := setupFixture(t, "yes\n")
	// Someone saves the policy in the admin console while the owner reads the diff.
	f.Validate = func([]byte) string {
		f.Policy = []byte(`{"acls": []}`)
		f.ETag = `"edited-elsewhere"`
		return ""
	}
	_, err := run.apply(t.Context())
	if err == nil || !strings.Contains(err.Error(), "changed since it was read") {
		t.Fatalf("err = %v", err)
	}
	if len(f.PolicyWrites) != 0 || string(f.Policy) != `{"acls": []}` {
		t.Errorf("the other edit was overwritten: %s", f.Policy)
	}
}

func TestSetupSharingValidationFailureChangesNothing(t *testing.T) {
	f, run, _ := setupFixture(t, "yes\n")
	f.Validate = func([]byte) string { return "tests failed: sam@example.com can't reach tag:x" }
	_, err := run.apply(t.Context())
	var v *tsapi.ValidationError
	if !errors.As(err, &v) || len(f.PolicyWrites) != 0 {
		t.Fatalf("err = %v, writes %d", err, len(f.PolicyWrites))
	}
}

func TestSetupSharingRollsBackWhenReadBackDiffers(t *testing.T) {
	f, run, out := setupFixture(t, "yes\n")
	calls := 0
	f.AfterSetPolicy = func(p []byte) []byte {
		calls++
		if calls == 1 {
			return []byte(`{"acls": [{"action": "accept", "src": ["*"], "dst": ["*:*"]}], "tagOwners": {}}`)
		}
		return p
	}
	_, err := run.apply(t.Context())
	if err == nil || !strings.Contains(err.Error(), "rolled back") {
		t.Fatalf("err = %v\n%s", err, out)
	}
	if string(f.Policy) != defaultPolicy || len(f.PolicyWrites) != 2 {
		t.Errorf("policy after rollback (%d writes):\n%s", len(f.PolicyWrites), f.Policy)
	}
}

// Without the connector, only the read-back is checked, and the output says so.
func TestSetupSharingWithoutConnector(t *testing.T) {
	f, run, out := setupFixture(t, "yes\n")
	run.health = nil
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatalf("err = %v\n%s", err, out)
	}
	if len(f.PolicyWrites) != 1 || !strings.Contains(out.String(), "Done: the policy reads back as written; the connector isn't running, so that is the only check") {
		t.Errorf("%d writes\n%s", len(f.PolicyWrites), out)
	}
}

// The owner may take most of the time reading the diff: the API calls after the yes get
// a fresh timeout, and a rollback runs even when the one before it ran out.
func TestSetupSharingTimeoutStartsAfterTheYes(t *testing.T) {
	f, run, out := setupFixture(t, "")
	// The yes takes twice the API timeout, which is still ample for the fake API under -race.
	run.apiTimeout = time.Second
	run.in = bufio.NewReader(slowReader{wait: 2 * time.Second, text: "yes\n"})
	if _, err := run.apply(t.Context()); err != nil || len(f.PolicyWrites) != 1 {
		t.Fatalf("err = %v, writes %d\n%s", err, len(f.PolicyWrites), out)
	}

	f, run, out = setupFixture(t, "yes\n")
	run.settleMax = 5 * time.Second
	run.health = func() (map[string][]peerInfo, error) {
		if len(f.PolicyWrites) == 0 {
			return map[string][]peerInfo{"coach": {{ID: "nMBP", Login: "alex@example.com", Online: true}}}, nil
		}
		return map[string][]peerInfo{"coach": {}}, nil // the app node lost the owner
	}
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second) // runs out during the check
	defer cancel()
	if _, err := run.apply(ctx); err == nil || !strings.Contains(err.Error(), "rolled back") {
		t.Fatalf("err = %v\n%s", err, out)
	}
	if string(f.Policy) != defaultPolicy {
		t.Errorf("not rolled back:\n%s", f.Policy)
	}
}

type slowReader struct {
	wait time.Duration
	text string
}

func (r slowReader) Read(p []byte) (int, error) {
	time.Sleep(r.wait)
	return copy(p, r.text), io.EOF
}

// setPolicyAPI changes what a policy write answers.
type setPolicyAPI struct {
	policyAPI
	set func(real policyAPI, ctx context.Context, body []byte, etag string) (tsapi.Policy, error)
}

func (a setPolicyAPI) SetPolicy(ctx context.Context, body []byte, etag string) (tsapi.Policy, error) {
	return a.set(a.policyAPI, ctx, body, etag)
}

var gatewayTimeout = &tsapi.APIError{Method: "POST", Path: "/acl", StatusCode: 504, Message: "gateway timeout"}

// A rollback works without an ETag in the write's answer (it takes the live one while
// the live policy is still the change), and when its own answer is lost it retries and
// trusts the live policy.
func TestSetupSharingRollbackWithoutETagOrAnswer(t *testing.T) {
	f, run, out := setupFixture(t, "yes\n")
	writes := 0
	run.api = setPolicyAPI{run.api, func(real policyAPI, ctx context.Context, body []byte, etag string) (tsapi.Policy, error) {
		writes++
		p, err := real.SetPolicy(ctx, body, etag)
		if writes == 2 && err == nil {
			return tsapi.Policy{}, gatewayTimeout // the rollback lands, its answer doesn't
		}
		p.ETag = ""
		return p, err
	}}
	calls := 0
	run.health = func() (map[string][]peerInfo, error) {
		if calls++; calls == 1 {
			return map[string][]peerInfo{"coach": {{ID: "nMBP", Login: "alex@example.com", Online: true}}}, nil
		}
		return map[string][]peerInfo{"coach": {}}, nil
	}
	_, err := run.apply(t.Context())
	if err == nil || !strings.HasPrefix(err.Error(), "the change was rolled back") {
		t.Fatalf("err = %v\n%s", err, out)
	}
	if string(f.Policy) != defaultPolicy || writes != 3 || len(f.PolicyWrites) != 2 {
		t.Errorf("tries %d, writes %d, policy:\n%s", writes, len(f.PolicyWrites), f.Policy)
	}
}

// A write that fails without a clear answer may have landed: the live policy says
// whether it did.
func TestSetupSharingWriteWithLostAnswer(t *testing.T) {
	// It landed: the change goes on to the check, and the backup is kept.
	f, run, out := setupFixture(t, "yes\n")
	run.api = setPolicyAPI{run.api, func(real policyAPI, ctx context.Context, body []byte, etag string) (tsapi.Policy, error) {
		real.SetPolicy(ctx, body, etag)
		return tsapi.Policy{}, gatewayTimeout
	}}
	if changed, err := run.apply(t.Context()); err != nil || !changed || !strings.Contains(out.String(), "Done:") {
		t.Fatalf("landed: changed %v, err = %v\n%s", changed, err, out)
	}
	if _, body, err := latestBackup(run.stateDir); err != nil || string(body) != defaultPolicy {
		t.Errorf("landed: backup %v %q", err, body)
	}

	// It didn't: nothing changed, and no backup is filed.
	f, run, out = setupFixture(t, "yes\n")
	f.BeforeSetPolicy = func([]byte) int { return 502 }
	if changed, err := run.apply(t.Context()); changed || err == nil || !strings.Contains(err.Error(), "nothing changed") {
		t.Fatalf("not landed: changed %v, err = %v\n%s", changed, err, out)
	}
	if entries, _ := os.ReadDir(backupDir(run.stateDir)); len(entries) != 0 || string(f.Policy) != defaultPolicy {
		t.Errorf("not landed: backups %v, policy:\n%s", entries, f.Policy)
	}

	// Someone else's edit is live: it says so and leaves it alone.
	f, run, out = setupFixture(t, "yes\n")
	f.BeforeSetPolicy = func([]byte) int {
		f.Policy = []byte(`{"acls": []}`)
		return 502
	}
	_, err := run.apply(t.Context())
	if err == nil || !strings.Contains(err.Error(), "neither the old one nor Ovenlight's change") || !strings.Contains(out.String(), `-		{"action": "accept", "src": ["*"], "dst": ["*:*"]},`) {
		t.Fatalf("someone else: err = %v\n%s", err, out)
	}
	if string(f.Policy) != `{"acls": []}` {
		t.Errorf("someone else's edit was overwritten:\n%s", f.Policy)
	}
}

// unreadablePolicyAPI answers no policy read once a write was tried.
type unreadablePolicyAPI struct {
	setPolicyAPI
	tried *bool
}

func (a unreadablePolicyAPI) GetPolicy(ctx context.Context) (tsapi.Policy, error) {
	if *a.tried {
		return tsapi.Policy{}, gatewayTimeout
	}
	return a.setPolicyAPI.GetPolicy(ctx)
}

// When nothing says which policy is live after a write, whether the write was answered or
// not, it says that and where the earlier one is, and sends no one to restore it by hand.
func TestSetupSharingWhenNoPolicyReadsBack(t *testing.T) {
	for i, answered := range []bool{true, false, false} {
		f, run, out := setupFixture(t, "yes\n")
		run.poll = time.Millisecond
		was, next := defaultPolicy, "Run this again once Tailscale answers."
		if i == 2 { // a removal, as unpublish asks for: unpublish again would find nothing
			was, next = string(writtenPolicy(t, "coach", "notes")), "Run `ovenlight setup-sharing --remove notes` once Tailscale answers."
			f.SetPolicy([]byte(was))
			run.remove = []string{"notes"}
		}
		tried := false
		run.api = unreadablePolicyAPI{setPolicyAPI{run.api, func(real policyAPI, ctx context.Context, body []byte, etag string) (tsapi.Policy, error) {
			if tried = true; !answered {
				return tsapi.Policy{}, gatewayTimeout
			}
			p, err := real.SetPolicy(ctx, body, etag)
			p.ETag = "" // so the rollback needs a read as well
			return p, err
		}}, &tried}
		changed, err := run.apply(t.Context())
		saved, body, backupErr := latestBackup(run.stateDir)
		if !changed || err == nil || backupErr != nil || string(body) != was || strings.Contains(err.Error(), "by hand") || strings.Contains(err.Error(), "someone else") ||
			!strings.Contains(err.Error(), "couldn't read which policy is live") || !strings.HasSuffix(err.Error(), "The earlier one is saved at "+saved+". "+next) {
			t.Errorf("%d, answered %v: changed %v, err = %v, backup %v (%d writes)\n%s", i, answered, changed, err, backupErr, len(f.PolicyWrites), out)
		}
	}
}

// When a change cut the owner off and nothing says whether its rollback landed, the way on is
// to roll back: the same command again would find its change in place and leave it there.
func TestAnUnansweredRollbackNamesTheRollback(t *testing.T) {
	_, run, out := setupFixture(t, "yes\n")
	run.poll = time.Millisecond
	writes, lost := 0, false
	run.api = unreadablePolicyAPI{setPolicyAPI{run.api, func(real policyAPI, ctx context.Context, body []byte, etag string) (tsapi.Policy, error) {
		if writes++; writes > 1 {
			lost = true
			return tsapi.Policy{}, gatewayTimeout
		}
		return real.SetPolicy(ctx, body, etag)
	}}, &lost}
	run.health = func() (map[string][]peerInfo, error) {
		if writes == 0 {
			return map[string][]peerInfo{"coach": {{ID: "nMBP", Login: "alex@example.com", Online: true}}}, nil
		}
		return map[string][]peerInfo{"coach": {}}, nil
	}
	_, err := run.apply(t.Context())
	if err == nil || !strings.HasSuffix(err.Error(), "Run `ovenlight setup-sharing --rollback` once Tailscale answers, to go back to it.") {
		t.Fatalf("err = %v\n%s", err, out)
	}
	run.api, run.in = run.api.(unreadablePolicyAPI).policyAPI, bufio.NewReader(strings.NewReader("yes\n"))
	if err := run.restore(t.Context()); err != nil {
		t.Fatal(err)
	}
	if live, err := run.api.GetPolicy(t.Context()); err != nil || string(live.Body) != defaultPolicy {
		t.Errorf("after --rollback: %v\n%s", err, live.Body)
	}
}

// A no to a changed owner says that nothing changed, as a no to a policy change does.
func TestANoToANewOwnerSaysNothingChanged(t *testing.T) {
	_, run, _ := setupFixture(t, "yes\n")
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	api := run.api
	_, run, out := setupFixture(t, "no\n")
	run.api, run.confirmOwnerChange = api, true
	if _, err := run.apply(t.Context()); !errors.Is(err, errNotConfirmed) || !strings.HasSuffix(out.String(), "Nothing changed.\n") {
		t.Errorf("err = %v\n%s", err, out)
	}
}

// A device can call itself anything, so its name shows without control characters and cut
// to a length a name can have, and as the Machines page has it where that differs.
func TestDeviceNamesInAPolicyChange(t *testing.T) {
	const odd = "nas\x1b[2J\nOwner: sam@example.com"
	for _, d := range []tsapi.Device{{Hostname: odd}, {Name: "nas-1.tail1.ts.net", Hostname: odd}, {Hostname: strings.Repeat("x", 500)}} {
		if name := policyDevices([]tsapi.Device{d})[0].Name; strings.ContainsAny(name, "\x1b\n") || len(name) > 66 || d.Name != "" && name != "nas-1" {
			t.Errorf("%+v shows as %q", d, name)
		}
		d.Tags = []string{policy.AppTag("notes")}
		if err := oneConnector([]tsapi.Device{d}, nil, t.TempDir()); err == nil || strings.ContainsAny(err.Error(), "\x1b\n") || len(err.Error()) > 1000 {
			t.Errorf("refusal: %q", err)
		}
	}
}

// A change that never landed leaves the last real backup the newest, so --rollback can
// still undo the change before it.
func TestSetupSharingFailedAttemptKeepsTheBackup(t *testing.T) {
	f, run, _ := setupFixture(t, "yes\nyes\nyes\n")
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	time.Sleep(5 * time.Millisecond) // a later backup name
	f.Validate = func([]byte) string { return "tests failed" }
	run.apps = []string{"coach"}
	if _, err := run.apply(t.Context()); err == nil {
		t.Fatal("want a validation error")
	}
	f.Validate = nil
	if err := run.restore(t.Context()); err != nil || string(f.Policy) != defaultPolicy {
		t.Errorf("restore: %v, policy:\n%s", err, f.Policy)
	}
}

func TestSetupSharingRollsBackWhenAppNodesLoseTheOwner(t *testing.T) {
	f, run, _ := setupFixture(t, "yes\n")
	before := true
	run.health = func() (map[string][]peerInfo, error) {
		if before {
			before = false
			return map[string][]peerInfo{"coach": {{ID: "nMBP", Login: "alex@example.com", Online: true}}}, nil
		}
		return map[string][]peerInfo{"coach": {}}, nil
	}
	_, err := run.apply(t.Context())
	if err == nil || !strings.Contains(err.Error(), "app node coach no longer sees any of your devices") {
		t.Fatalf("err = %v", err)
	}
	if string(f.Policy) != defaultPolicy {
		t.Errorf("not rolled back:\n%s", f.Policy)
	}
}

func TestSetupSharingRefusesTaggedTailnet(t *testing.T) {
	f, run, out := setupFixture(t, "yes\n")
	f.Devices = append(f.Devices, tsapi.Device{NodeID: "nNAS", Name: "nas.tail1.ts.net", Hostname: "nas", Tags: []string{"tag:server"}})
	if _, err := run.apply(t.Context()); !errors.Is(err, errRefused) {
		t.Fatalf("err = %v", err)
	}
	if !strings.Contains(out.String(), `["autogroup:member", "autogroup:shared", "tag:server"]`) || len(f.PolicyWrites) != 0 {
		t.Errorf("refusal output:\n%s", out)
	}
}

func TestSetupSharingRestoreBackup(t *testing.T) {
	f, run, out := setupFixture(t, "yes\nyes\n")
	run.apps = []string{"coach"}
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	out.Reset()
	edited := string(f.Policy) + "// Alex's hand edit\n"
	f.SetPolicy([]byte(edited))
	if err := run.restore(t.Context()); err != nil {
		t.Fatal(err)
	}
	// The policy it replaced is kept beside the backups, where --rollback doesn't pick it.
	kept, _ := filepath.Glob(filepath.Join(backupDir(run.stateDir), "*.replaced"))
	if len(kept) != 1 || mustRead(t, kept[0]) != edited || !strings.Contains(out.String(), kept[0]) {
		t.Errorf("the replaced policy isn't kept (%v):\n%s", kept, out)
	}
	if _, body, _ := latestBackup(run.stateDir); string(body) != defaultPolicy {
		t.Errorf("the latest backup is now:\n%s", body)
	}
	if want := "It removes the grants of coach, so guests can't open them, and a guest's phone that still reaches another of your apps deletes them after about three minutes.\n"; !strings.Contains(out.String(), want) {
		t.Errorf("restore doesn't name the apps it removes:\n%s", out)
	}
	if string(f.Policy) != defaultPolicy {
		t.Errorf("restore left:\n%s", f.Policy)
	}
	// Nothing to restore now; and no backups at all is an error.
	if err := run.restore(t.Context()); err != nil {
		t.Errorf("restore when already equal: %v", err)
	}
	run.stateDir = t.TempDir()
	if err := run.restore(t.Context()); err == nil {
		t.Error("restore without a backup should fail")
	}
}

// A rollback writes only over Ovenlight's own change: an edit made after it stays.
func TestSetupSharingRollbackLeavesALaterEditAlone(t *testing.T) {
	f, run, out := setupFixture(t, "yes\n")
	calls := 0
	run.health = func() (map[string][]peerInfo, error) {
		if calls++; calls == 1 {
			return map[string][]peerInfo{"coach": {{ID: "nMBP", Login: "alex@example.com", Online: true}}}, nil
		}
		f.SetPolicy([]byte(`{"acls": []}`)) // someone saves in the admin console meanwhile
		return map[string][]peerInfo{"coach": {}}, nil
	}
	_, err := run.apply(t.Context())
	backup, _, _ := latestBackup(run.stateDir)
	if err == nil || !strings.Contains(err.Error(), "someone else changed the policy") || !strings.Contains(err.Error(), backup) {
		t.Fatalf("err = %v\n%s", err, out)
	}
	if string(f.Policy) != `{"acls": []}` || len(f.PolicyWrites) != 1 {
		t.Errorf("the later edit was overwritten (%d writes):\n%s", len(f.PolicyWrites), f.Policy)
	}
}

// --rollback won't restore a backup that lets guest devices reach more than their apps.
func TestSetupSharingRestoreRefusesWhatGuestsWouldReach(t *testing.T) {
	f, run, out := setupFixture(t, "yes\nyes\n")
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	applied := string(f.Policy)
	f.Devices = append(f.Devices, tsapi.Device{NodeID: "nSam", Name: "sam.tail1.ts.net", Hostname: "sam", Tags: []string{policy.GuestTag("coach")}})
	if err := run.restore(t.Context()); !errors.Is(err, errRefused) {
		t.Fatalf("err = %v\n%s", err, out)
	}
	if string(f.Policy) != applied || !strings.Contains(out.String(), `acls rule 1 lets "*" reach ["*:*"]`) {
		t.Errorf("restore output:\n%s", out)
	}
}

// A backup with neither acls nor grants may be Tailscale's allow-all default, so --rollback
// won't restore it while a guest is on the tailnet.
func TestRestoreRefusesABackupWithoutRules(t *testing.T) {
	f, run, out := setupFixture(t, "yes\n")
	pending, err := saveBackup(run.stateDir, []byte(`{"ssh": []}`), time.Now())
	if err != nil {
		t.Fatal(err)
	}
	keepBackup(pending)
	f.Devices = append(f.Devices, tsapi.Device{NodeID: "nSam", Name: "sam.tail1.ts.net", Hostname: "sam", Tags: []string{policy.GuestTag("coach")}})
	if err := run.restore(t.Context()); !errors.Is(err, errRefused) {
		t.Fatalf("err = %v\n%s", err, out)
	}
	if string(f.Policy) != defaultPolicy || !strings.Contains(out.String(), "neither acls nor grants") ||
		!strings.Contains(out.String(), policy.AllowAllGrant) || strings.Contains(out.String(), "the backup's rules") {
		t.Errorf("restore output:\n%s", out)
	}
}

// A guest who joins while the owner reads the restore's diff stops the restore too.
func TestRestoreRechecksGuestsAfterYes(t *testing.T) {
	f, run, out := setupFixture(t, "yes\n")
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	applied, writes := string(f.Policy), len(f.PolicyWrites)
	run.in = bufio.NewReader(yesThen{func() {
		f.Mu.Lock()
		defer f.Mu.Unlock()
		f.Devices = append(f.Devices, tsapi.Device{NodeID: "nSam", Name: "sam.tail1.ts.net", Hostname: "sam", Tags: []string{policy.GuestTag("coach")}})
	}})
	if err := run.restore(t.Context()); !errors.Is(err, errRefused) {
		t.Fatalf("err = %v\n%s", err, out)
	}
	if string(f.Policy) != applied || len(f.PolicyWrites) != writes {
		t.Errorf("restored over a guest who joined during the prompt (%d writes):\n%s", len(f.PolicyWrites), f.Policy)
	}
}

// An open invite's key counts as a guest to come: --rollback waits until it is gone.
// An expired key doesn't count.
func TestSetupSharingRestoreWaitsForOpenInvites(t *testing.T) {
	f, run, out := setupFixture(t, "yes\nyes\n")
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	f.Keys = []tsapitest.FakeKey{
		{Key: tsapi.Key{ID: "kOld", Expires: now.Add(-time.Hour), Tags: []string{policy.GuestTag("notes")}}},
		{Key: tsapi.Key{ID: "kOpen", Expires: now.Add(time.Hour), Tags: []string{policy.GuestTag("coach")}}},
	}
	if err := run.restore(t.Context()); !errors.Is(err, errRefused) || !strings.Contains(out.String(), "cancel their open invites") {
		t.Fatalf("err = %v\n%s", err, out)
	}
	f.Keys[1].Deleted = true
	if err := run.restore(t.Context()); err != nil || string(f.Policy) != defaultPolicy {
		t.Fatalf("err = %v, policy:\n%s", err, f.Policy)
	}
}

func TestChooseOwner(t *testing.T) {
	reply := &controlReply{Apps: []NodeStatus{{NodeUser: "alex@example.com", OwnerName: "Alex Rivera"}, {Tags: []string{appTag}}}}
	owner, label, err := chooseOwner("", "", &Config{}, reply)
	if err != nil || owner != "alex@example.com" || label != "Alex Rivera" {
		t.Errorf("from nodes: %q %q %v", owner, label, err)
	}
	owner, label, _ = chooseOwner("", "", &Config{Owner: "me@example.com"}, nil)
	if owner != "me@example.com" || label != "me" {
		t.Errorf("from config: %q %q", owner, label)
	}
	if _, _, err := chooseOwner("", "", &Config{}, nil); err == nil {
		t.Error("no way to know the owner should be an error")
	}
	two := &controlReply{Apps: []NodeStatus{{NodeUser: "a@example.com"}, {NodeUser: "b@example.com"}}}
	if _, _, err := chooseOwner("", "", &Config{}, two); err == nil {
		t.Error("two node users should need --owner")
	}
}

// The label guests see follows the rules of every name the owner types. One saved before
// the rule is kept as it is, and doctor names it.
func TestOwnerLabelFollowsTheNameRules(t *testing.T) {
	cfg := &Config{Owner: "me@example.com"}
	for _, bad := range []string{"\u3164", "\u2800\u2800", "\u200b", "=?utf-8?q?Sam?=", "-Sam", "Sa\u202em", strings.Repeat("a", 65)} {
		if _, _, err := chooseOwner("", bad, cfg, nil); err == nil || !strings.Contains(err.Error(), "--owner-label") {
			t.Errorf("label %q: err = %v", bad, err)
		}
	}
	if _, label, err := chooseOwner("", "Sam \U0001F469\u200d\U0001F373", cfg, nil); err != nil || label != "Sam \U0001F469\u200d\U0001F373" {
		t.Errorf("a label with an emoji: %q %v", label, err)
	}
	saved := &Config{Owner: "me@example.com", OwnerLabel: "\u3164"}
	if _, label, err := chooseOwner("", "", saved, nil); err != nil || label != "\u3164" {
		t.Errorf("a saved label: %q %v", label, err)
	}
	c := findCheck(t, sharingChecks(saved, filepath.Join(t.TempDir(), "config.json"), t.TempDir(), nil, time.Time{}, testFence().invitee), "sharing-owner-label")
	if c.Status != statusWarn || !strings.Contains(c.Message, "no visible characters") || !strings.Contains(c.Fix, "--owner-label") {
		t.Errorf("doctor: %+v", c)
	}
}

// publish --shareable: the delta for one app, applied only after yes, with the same
// validate, If-Match, read-back and health check; unpublishing takes it out again.
func TestPublishShareableAppliesTheAppsDelta(t *testing.T) {
	f, run, out := setupFixture(t, "yes\n")
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	base := string(f.Policy)

	_, run, out = setupFixture(t, "no\n")
	run.api, run.apps = mustClient(t, f), []string{"coach"}
	if _, err := run.apply(t.Context()); !errors.Is(err, errNotConfirmed) || string(f.Policy) != base {
		t.Fatalf("answered no: err %v, policy changed %v", err, string(f.Policy) != base)
	}
	for _, s := range []string{"tag:ovenlight-guest-coach", "tag:ovenlight-app-coach", "never your devices"} {
		if !strings.Contains(out.String(), s) {
			t.Errorf("preview lacks %q:\n%s", s, out)
		}
	}

	_, run, out = setupFixture(t, "yes\n")
	run.api, run.apps = mustClient(t, f), []string{"coach"}
	validations := f.RequestCount("POST /api/v2/tailnet/-/acl/validate")
	if changed, err := run.apply(t.Context()); err != nil || !changed {
		t.Fatalf("apply: %v %v\n%s", changed, err, out)
	}
	want, _, _, _ := policy.Plan([]byte(base), policyDevices(f.Devices), policy.Config{Owner: "alex@example.com", Apps: []string{"coach"}})
	if string(f.Policy) != string(want) || f.RequestCount("POST /api/v2/tailnet/-/acl/validate") != validations+1 {
		t.Errorf("stored policy isn't the plan, or wasn't validated:\n%s", f.Policy)
	}
	if !strings.Contains(string(f.Policy), `{"src": ["tag:ovenlight-guest-coach"], "dst": ["tag:ovenlight-app-coach"], "ip": ["tcp:443"]}`) {
		t.Errorf("no guest rule for coach:\n%s", f.Policy)
	}

	// Unpublishing it takes the app's tags and rule out, back to the base policy.
	_, run, _ = setupFixture(t, "yes\n")
	run.api, run.remove = mustClient(t, f), []string{"coach"}
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	if ok, _ := policy.Equivalent(f.Policy, []byte(base)); !ok || strings.Contains(string(f.Policy), "coach") {
		t.Errorf("after unpublish:\n%s", f.Policy)
	}
}

// setup-sharing --remove, for an app no longer shared, doesn't go on to suggest an invite.
func TestSetupSharingRemoveSuggestsNoInvite(t *testing.T) {
	t.Setenv("OVENLIGHT_DEV", "1") // the fake API is plain http
	f, run, _ := setupFixture(t, "yes\n")
	run.apps = []string{"coach"}
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	state, err := os.MkdirTemp("", "ol") // no connector runs here
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	config := filepath.Join(t.TempDir(), "config.json")
	if err := (&Config{Owner: "alex@example.com", OwnerLabel: "Alex"}).Save(config); err != nil {
		t.Fatal(err)
	}
	if err := tsapi.SaveCredentials(credentialsPath(config), f.TokenCredentials()); err != nil {
		t.Fatal(err)
	}
	was, wasStdin := fromTerminal, os.Stdin
	t.Cleanup(func() { fromTerminal, os.Stdin = was, wasStdin })
	fromTerminal = func() bool { return true }
	r, w, _ := os.Pipe()
	w.WriteString("yes\n")
	w.Close()
	os.Stdin = r
	out, errOut, err := captureOutput(t, func() error {
		return cmdSetupSharing([]string{"--config", config, "--state", state, "--remove", "coach"})
	})
	if err != nil || strings.Contains(string(f.Policy), "coach") || strings.Contains(out, "Next: invite someone") {
		t.Errorf("setup-sharing --remove: %v\n%s%s", err, out, errOut)
	}
}

func TestPublishShareableRollsBackWhenAppNodesLoseTheOwner(t *testing.T) {
	f, run, _ := setupFixture(t, "yes\n")
	run.apply(t.Context())
	base := string(f.Policy)
	_, run, _ = setupFixture(t, "yes\n")
	run.api, run.apps = mustClient(t, f), []string{"coach"}
	before := true
	run.health = func() (map[string][]peerInfo, error) {
		if before {
			before = false
			return map[string][]peerInfo{"coach": {{ID: "nMBP", Login: "alex@example.com", Online: true}}}, nil
		}
		return map[string][]peerInfo{"coach": {}}, nil
	}
	if _, err := run.apply(t.Context()); err == nil || !strings.Contains(err.Error(), "rolled back") {
		t.Fatalf("err = %v", err)
	}
	if string(f.Policy) != base {
		t.Errorf("not rolled back:\n%s", f.Policy)
	}
}

// A first publish --shareable chooses the owner, asks for a yes to it, and records it
// only once the policy change is applied.
func TestPublishShareableRecordsTheFirstOwner(t *testing.T) {
	reply := &controlReply{Apps: []NodeStatus{{NodeUser: "alex@example.com", OwnerName: "Alex Rivera"}}}
	first := func(answers string) (*tsapitest.Fake, *setupRun, *paths, *strings.Builder) {
		f, run, out := setupFixture(t, answers)
		run.owner, run.apps = "", []string{"coach"}
		return f, run, &paths{config: filepath.Join(t.TempDir(), "config.json"), state: run.stateDir}, out
	}
	recorded := func(p *paths) *Config {
		cfg, err := LoadConfig(p.config)
		if err != nil {
			t.Fatal(err)
		}
		return cfg
	}

	f, run, p, out := first("yes\nyes\n")
	if err := run.applyRecordingOwner(t.Context(), p, &Config{}, "", "", reply, false); err != nil || len(f.PolicyWrites) != 1 {
		t.Fatalf("err = %v, writes %d\n%s", err, len(f.PolicyWrites), out)
	}
	if cfg := recorded(p); cfg.Owner != "alex@example.com" || cfg.OwnerLabel != "Alex Rivera" {
		t.Errorf("recorded %q %q", cfg.Owner, cfg.OwnerLabel)
	}
	if !strings.Contains(out.String(), `Owner: alex@example.com, guests see you as "Alex Rivera". Type yes to record`) {
		t.Errorf("no owner prompt:\n%s", out)
	}

	// A no to either prompt, a refusal or a failed validation records nobody.
	for name, tc := range map[string]struct {
		answers string
		tweak   func(*tsapitest.Fake)
		want    error
	}{
		"no to the owner":  {"no\n", nil, errNotConfirmed},
		"no to the change": {"yes\nno\n", nil, errNotConfirmed},
		"refused": {"yes\nyes\n", func(f *tsapitest.Fake) {
			f.Devices = append(f.Devices, tsapi.Device{NodeID: "nNAS", Name: "nas.tail1.ts.net", Hostname: "nas", Tags: []string{"tag:server"}})
		}, errRefused},
		"invalid": {"yes\nyes\n", func(f *tsapitest.Fake) { f.Validate = func([]byte) string { return "tests failed" } }, nil},
	} {
		f, run, p, out := first(tc.answers)
		if tc.tweak != nil {
			tc.tweak(f)
		}
		err := run.applyRecordingOwner(t.Context(), p, &Config{}, "", "", reply, false)
		if err == nil || (tc.want != nil && !errors.Is(err, tc.want)) || len(f.PolicyWrites) != 0 || recorded(p).Owner != "" {
			t.Errorf("%s: err = %v, writes %d, owner %q", name, err, len(f.PolicyWrites), recorded(p).Owner)
		}
		if hint := strings.Contains(out.String(), `run it again with --owner-label "Name".`); hint != (name == "no to the owner") {
			t.Errorf("%s: names --owner-label %v\n%s", name, hint, out)
		}
	}

	// With the connector down, only --owner says who the owner is.
	f, run, p, _ = first("yes\nyes\n")
	if err := run.applyRecordingOwner(t.Context(), p, &Config{}, "", "", nil, false); err == nil || !strings.Contains(err.Error(), "--owner") || f.RequestCount("GET /api/v2/tailnet/-/acl") != 0 {
		t.Errorf("connector down: err = %v", err)
	}
	if err := run.applyRecordingOwner(t.Context(), p, &Config{}, "alex@example.com", "", nil, false); err != nil || recorded(p).Owner != "alex@example.com" {
		t.Errorf("connector down, --owner: err = %v, owner %q", err, recorded(p).Owner)
	}

	// Against a development server, the owner is recorded right after its yes, with no
	// policy step, into the config as it is then (an app published meanwhile stays).
	f, run, p, out = first("yes\n")
	if err := (&Config{Apps: []App{{Name: "Notes", Slug: "notes", Port: 4400}}}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	if err := run.applyRecordingOwner(t.Context(), p, &Config{}, "", "", reply, true); err != nil || len(f.Requests) != 0 {
		t.Fatalf("dev: err = %v, requests %v", err, f.Requests)
	}
	if cfg := recorded(p); cfg.Owner != "alex@example.com" || len(cfg.Apps) != 1 || strings.Contains(out.String(), "apply this change") {
		t.Errorf("dev: recorded %+v\n%s", cfg, out)
	}

	// With an owner recorded, there is no owner prompt and the config isn't saved.
	f, run, p, out = first("yes\n")
	run.owner = "alex@example.com"
	if err := run.applyRecordingOwner(t.Context(), p, &Config{Owner: run.owner}, "", "", reply, false); err != nil || len(f.PolicyWrites) != 1 {
		t.Fatalf("recorded owner: err = %v, writes %d\n%s", err, len(f.PolicyWrites), out)
	}
	if _, err := os.Stat(p.config); !errors.Is(err, os.ErrNotExist) || strings.Contains(out.String(), "Type yes to record") {
		t.Errorf("recorded owner: config %v\n%s", err, out)
	}
}

// An owner being recorded or changed must have an untagged device of the tailnet's own, so a
// mistyped --owner is refused before anything changes. An owner already recorded isn't
// checked again.
func TestOwnerNeedsADevice(t *testing.T) {
	f, run, _ := setupFixture(t, "yes\nyes\n")
	// A tagged device can carry the login of whoever tagged it.
	f.Devices = append(f.Devices, tsapi.Device{NodeID: "nNAS", Hostname: "nas", User: "alx@example.com", Tags: []string{"tag:server"}})
	run.owner = ""
	p := &paths{config: filepath.Join(t.TempDir(), "config.json"), state: run.stateDir}
	err := run.applyRecordingOwner(t.Context(), p, &Config{}, "alx@example.com", "", nil, false)
	if err == nil || !strings.Contains(err.Error(), "no device in this tailnet belongs to alx@example.com") || !strings.Contains(err.Error(), "tap Connect My Computer") {
		t.Fatalf("mistyped owner: err = %v", err)
	}
	if cfg, _ := LoadConfig(p.config); len(f.PolicyWrites) != 0 || cfg.Owner != "" {
		t.Errorf("mistyped owner: writes %d, owner %q", len(f.PolicyWrites), cfg.Owner)
	}
	// Nor does a device shared in from another tailnet, which carries its sharer's login.
	f, run, _ = setupFixture(t, "yes\nyes\n")
	f.Devices = append(f.Devices, tsapi.Device{NodeID: "nFriend", Hostname: "friend-nas", User: "sam@example.org", IsExternal: true})
	run.owner = ""
	p = &paths{config: filepath.Join(t.TempDir(), "config.json"), state: run.stateDir}
	err = run.applyRecordingOwner(t.Context(), p, &Config{}, "sam@example.org", "", nil, false)
	if err == nil || !strings.Contains(err.Error(), "no device in this tailnet belongs to sam@example.org") || len(f.PolicyWrites) != 0 {
		t.Fatalf("sharer as owner: err = %v, writes %d", err, len(f.PolicyWrites))
	}

	f, run, out := setupFixture(t, "yes\n")
	run.owner, run.newOwner = "Alex@Example.com", true
	if changed, err := run.apply(t.Context()); err != nil || !changed {
		t.Fatalf("owner in other case: %v %v\n%s", changed, err, out)
	}
	f, run, _ = setupFixture(t, "yes\n")
	run.owner, run.apps = "gone@example.com", []string{"coach"}
	if changed, err := run.apply(t.Context()); err != nil || !changed || len(f.PolicyWrites) != 1 {
		t.Errorf("recorded owner: %v %v", changed, err)
	}
}

func mustClient(t *testing.T, f *tsapitest.Fake) *tsapi.Client {
	t.Helper()
	c, err := tsapi.New(f.TokenCredentials(), nil)
	if err != nil {
		t.Fatal(err)
	}
	return c
}

// publish --shareable refuses a tailnet where a device carries the tag of an app this
// connector doesn't publish: another connector's.
func TestPublishShareableRefusesASecondConnector(t *testing.T) {
	f, run, _ := setupFixture(t, "yes\n")
	f.Devices = append(f.Devices, tsapi.Device{NodeID: "nNotes", Name: "notes.tail1.ts.net", Hostname: "notes", Tags: []string{policy.AppTag("notes")}})
	run.apps, run.known = []string{"coach"}, []string{"coach"}
	if _, err := run.apply(t.Context()); err == nil || !strings.Contains(err.Error(), "one sharing connector per tailnet") ||
		!strings.Contains(err.Error(), policy.AppTag("notes")) {
		t.Fatalf("err = %v", err)
	}
	if len(f.PolicyWrites) != 0 {
		t.Error("the policy changed")
	}
	run.apps, run.known = []string{"coach", "notes"}, []string{"coach", "notes"}
	writeNodeID(t, run.stateDir, "notes", "nNotes")
	if _, err := run.apply(t.Context()); err != nil || len(f.PolicyWrites) != 1 {
		t.Errorf("with notes published here: %v, %d writes", err, len(f.PolicyWrites))
	}
}

// Taking an app's tags and rule out on one computer leaves them while another one shares the
// app, known by a device with its tag that isn't this computer's node: the other computer's
// guests keep the app. What else the change does goes on, a device that turns up while the
// owner reads stops it, and once only this computer's node is left, they go.
func TestRemovingAnAppAnotherComputerSharesLeavesItsRules(t *testing.T) {
	f, run, _ := setupFixture(t, "yes\n")
	run.apps = []string{"coach", "notes"}
	if _, err := run.apply(t.Context()); err != nil {
		t.Fatal(err)
	}
	shared := string(f.Policy)
	device := func(id, name string) tsapi.Device {
		return tsapi.Device{NodeID: id, Name: name + ".tail1.ts.net", Hostname: "notes", Tags: []string{policy.AppTag("notes")}}
	}
	own := slices.Clone(f.Devices)
	remove := func(answer string, apps []string, slugs ...string) (*setupRun, *strings.Builder) {
		_, r, out := setupFixture(t, answer)
		r.api, r.apps, r.remove, r.stateDir = run.api, apps, slugs, t.TempDir()
		return r, out
	}
	const kept = "Note: notes may also be shared from notes-1, so its tags and guest rule stay in your policy. " +
		"If that device is an old one, delete it on the Machines page, then run `ovenlight setup-sharing --remove notes`."

	f.Devices = append(slices.Clone(own), device("nNotesThere", "notes-1"))
	r, out := remove("", []string{"coach"}, "notes")
	if changed, err := r.apply(t.Context()); changed || err != nil || string(f.Policy) != shared || !strings.Contains(out.String(), kept) {
		t.Errorf("shared elsewhere: %v %v\n%s", changed, err, out)
	}
	f.Devices = append(f.Devices, device("nNotesOld", "notes-2"))
	r, out = remove("", []string{"coach"}, "notes")
	if _, err := r.apply(t.Context()); err != nil || !strings.Contains(out.String(), "Note: notes may also be shared from notes-1 and notes-2, so its tags and guest rule stay in your policy. "+
		"If those devices are old ones, delete them on the Machines page, then run `ovenlight setup-sharing --remove notes`.") {
		t.Errorf("shared from two: %v\n%s", err, out)
	}
	f.Devices = f.Devices[:len(f.Devices)-1]
	// With no app shared here any more, it doesn't go on to plan a first setup.
	f.SetPolicy([]byte(defaultPolicy))
	r, out = remove("", nil, "notes")
	if changed, err := r.apply(t.Context()); changed || err != nil || string(f.Policy) != defaultPolicy || !strings.Contains(out.String(), kept) {
		t.Errorf("the last app: %v %v\n%s", changed, err, out)
	}
	f.SetPolicy([]byte(shared))

	r, out = remove("yes\n", nil, "coach", "notes")
	if changed, err := r.apply(t.Context()); !changed || err != nil || !strings.Contains(out.String(), kept) ||
		strings.Contains(string(f.Policy), "coach") || !strings.Contains(string(f.Policy), policy.GuestTag("notes")) {
		t.Errorf("one app of two: %v %v\n%s", changed, err, out)
	}

	f.SetPolicy([]byte(shared))
	f.Devices = slices.Clone(own)
	r, _ = remove("", []string{"coach"}, "notes")
	r.in = bufio.NewReader(yesThen{func() {
		f.Mu.Lock()
		defer f.Mu.Unlock()
		f.Devices = append(f.Devices, device("nNotesThere", "notes-1"))
	}})
	if _, err := r.apply(t.Context()); err == nil || !strings.Contains(err.Error(), "devices changed") || string(f.Policy) != shared {
		t.Errorf("shared elsewhere while the owner read: %v", err)
	}

	// This computer's own node: by its state, or, once unpublish deleted that, by the ID read before.
	for _, inState := range []bool{true, false} {
		f.SetPolicy([]byte(shared))
		f.Devices = append(slices.Clone(own), device("nNotesHere", "notes"))
		r, _ = remove("yes\n", []string{"coach"}, "notes")
		if inState {
			writeNodeID(t, r.stateDir, "notes", "nNotesHere")
		} else {
			r.nodes = []string{"nNotesHere"}
		}
		if changed, err := r.apply(t.Context()); !changed || err != nil || strings.Contains(string(f.Policy), "notes") {
			t.Errorf("this computer's own node, in its state %v: %v %v", inState, changed, err)
		}
	}
}

// yesThen answers yes after running change, as if it happened while the owner read.
type yesThen struct{ change func() }

func (r yesThen) Read(p []byte) (int, error) {
	r.change()
	return copy(p, "yes\n"), io.EOF
}

// A device that changes while the owner reads the plan stops the change.
func TestSetupSharingReplansAfterTheYes(t *testing.T) {
	f, run, _ := setupFixture(t, "")
	run.in = bufio.NewReader(yesThen{func() {
		f.Mu.Lock()
		defer f.Mu.Unlock()
		f.Devices = append(f.Devices, tsapi.Device{NodeID: "nNAS", Name: "nas.tail1.ts.net", Hostname: "nas", Tags: []string{"tag:server"}})
	}})
	if _, err := run.apply(t.Context()); err == nil || !strings.Contains(err.Error(), "devices changed") {
		t.Fatalf("err = %v", err)
	}
	if len(f.PolicyWrites) != 0 || f.RequestCount("POST /api/v2/tailnet/-/acl/validate") != 0 {
		t.Error("the policy changed")
	}
}

// Unpublishing a shareable app deletes its node with the API credential, so publish
// --shareable takes another app afterwards; without one the node stays, and the owner
// is told to delete it.
func TestUnpublishShareableDeletesItsNode(t *testing.T) {
	f := tsapitest.New()
	t.Cleanup(f.Close)
	f.Devices = []tsapi.Device{
		{NodeID: "nMBP", Hostname: "mbp", User: "alex@example.com"},
		{NodeID: "nCoach", Hostname: "coach", Tags: []string{policy.AppTag("coach")}},
		{NodeID: "nSam", Hostname: "sam-iphone", Tags: []string{policy.GuestTag("coach")}},
	}
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config", "config.json"), state: filepath.Join(dir, "state")}
	writeNodeID(t, p.state, "coach", "nCoach")
	devices := func() []tsapi.Device { f.Mu.Lock(); defer f.Mu.Unlock(); return slices.Clone(f.Devices) }
	refusal := func() error { return oneConnector(devices(), []string{"notes"}, p.state) }
	if err := refusal(); err == nil || !strings.Contains(err.Error(), "coach in your tailnet is a node for coach") || !strings.Contains(err.Error(), "you unpublished coach") {
		t.Fatalf("with coach's node left: %v", err)
	}

	if msg, deleted := forgetAppNode(p, "coach"); !strings.Contains(msg, "stays in your tailnet") || !strings.Contains(msg, "admin console") || deleted ||
		!strings.HasSuffix(msg, "Ovenlight has no Tailscale API access token. Make one at "+consoleKeys+" and run `ovenlight auth set"+pathFlags(p)+"`. Until you do, the app can stay on your guests' phones, where it won't open.") {
		t.Errorf("without a credential: %s", msg)
	}
	if len(devices()) != 3 || refusal() == nil {
		t.Error("the node went without a credential")
	}
	if _, err := os.Stat(nodeDir(p.state, "coach")); err != nil {
		t.Errorf("the state of a node still in the tailnet: %v", err)
	}

	t.Setenv("OVENLIGHT_DEV", "1") // the fake API is plain http
	if err := tsapi.SaveCredentials(credentialsPath(p.config), tsapi.Credentials{Type: tsapi.TypeToken, Token: "tskey-api-revoked", BaseURL: f.URL()}); err != nil {
		t.Fatal(err)
	}
	if msg, deleted := forgetAppNode(p, "coach"); msg != "Its node stays in your tailnet, offline: delete it in the Tailscale admin console (Machines), "+
		"since no other app can be made shareable while it's there. "+refusedToken(p.config)+" Until you do, the app can stay on your guests' phones, where it won't open." || deleted || len(devices()) != 3 {
		t.Errorf("with a refused credential: %s", msg)
	}
	if err := tsapi.SaveCredentials(credentialsPath(p.config), f.TokenCredentials()); err != nil {
		t.Fatal(err)
	}
	if msg, deleted := forgetAppNode(p, "coach"); !strings.Contains(msg, "deleted from your tailnet") || !deleted {
		t.Errorf("with a credential: %s", msg)
	}
	if left := devices(); len(left) != 2 || slices.ContainsFunc(left, func(d tsapi.Device) bool { return d.NodeID == "nCoach" }) {
		t.Errorf("devices left: %+v", left)
	}
	if err := refusal(); err != nil {
		t.Error(err)
	}
	if _, err := os.Stat(nodeDir(p.state, "coach")); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("the deleted node's state: %v", err)
	}
}

// Every device that isn't this connector's is named at once, so the owner deletes them all
// before pasting a token again.
func TestEveryOtherAppNodeIsNamedAtOnce(t *testing.T) {
	state := t.TempDir()
	writeNodeID(t, state, "notes", "nHere")
	device := func(id, name, slug string) tsapi.Device {
		return tsapi.Device{NodeID: id, Name: name + ".tail1.ts.net", Hostname: slug, Tags: []string{policy.AppTag(slug)}}
	}
	err := oneConnector([]tsapi.Device{device("nOld", "notes-1", "notes"), device("nHere", "notes", "notes"), device("nCoach", "coach", "coach")}, []string{"notes"}, state)
	const want = "notes-1.tail1.ts.net (tagged tag:ovenlight-app-notes) and coach.tail1.ts.net (tagged tag:ovenlight-app-coach) in your tailnet are nodes for shared apps, and not this connector's. " +
		"If nothing runs them any more (say you unpublished their apps), delete them in the Tailscale admin console (Machines) and run this again. " +
		"If another connector shares any of them, make apps shareable on that one: Ovenlight supports one sharing connector per tailnet"
	if err == nil || err.Error() != want {
		t.Errorf("%v\nwant\n%s", err, want)
	}
}

// Unpublishing a shareable app with a refused token says how to replace it once, whether
// or not its node had logged in, ends by saying setup-sharing --remove takes its tags out
// later, and succeeds, as the app is unpublished.
func TestUnpublishWithARefusedTokenSaysItOnce(t *testing.T) {
	p, f := unpublishFixture(t, "coach", "notes")
	if err := tsapi.SaveCredentials(credentialsPath(p.config), tsapi.Credentials{Type: tsapi.TypeToken, Token: "tskey-api-revoked", BaseURL: f.URL()}); err != nil {
		t.Fatal(err)
	}
	for _, slug := range []string{"coach", "notes"} { // notes never logged in
		out, stderr, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, slug}) })
		if err != nil || strings.Count(out+stderr, refusedToken(p.config)) != 1 ||
			!strings.HasSuffix(out, "\nIts tags and guest rule stay in your tailnet policy; `ovenlight setup-sharing --remove "+slug+"` takes them out later.\n") {
			t.Errorf("unpublish %s: %v\n%s%s", slug, err, out, stderr)
		}
	}

	// With no token at all, too, also when the node's login can't be read.
	if err := os.Remove(credentialsPath(p.config)); err != nil {
		t.Fatal(err)
	}
	for _, unread := range []bool{false, true} {
		if err := (&Config{Owner: "alex@example.com", Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317, Shareable: true}}}).Save(p.config); err != nil {
			t.Fatal(err)
		}
		node := "Until you do, the app can stay on your guests' phones, where it won't open."
		if unread {
			damageLogin(t, p.state, "coach")
			node = "Ovenlight couldn't read which node it had"
		}
		out, stderr, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "coach"}) })
		if err != nil || strings.Count(out+stderr, "Ovenlight has no Tailscale API access token. Make one at ") != 1 || strings.Count(out+stderr, "auth set") != 1 ||
			!strings.Contains(out, node) || !strings.HasSuffix(out, "takes them out later.\n") {
			t.Errorf("with no token, login unread %v: %v\n%s%s", unread, err, out, stderr)
		}
	}
}

// A token that dies once the change was written leaves no answer to which policy is live, so
// unpublish says that and fails. It says the rules stay only when they do, as when the token
// died before the write, and then the app is unpublished with nothing gone wrong.
func TestUnpublishWithATokenThatDiesAtTheWrite(t *testing.T) {
	const stay = "Its tags and guest rule stay in your tailnet policy"
	for _, written := range []bool{true, false} {
		cfg := notesOnly()
		cfg.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317, Shareable: true})
		p, f := recordsFixture(t, cfg, "yes", "yes")
		f.SetPolicy(writtenPolicy(t, "notes", "recipe-box"))
		if written {
			f.AfterSetPolicy = func(b []byte) []byte { f.Token = "a new one"; return b }
		} else {
			f.BeforeSetPolicy = func([]byte) int { return 401 }
		}
		out, errOut, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "recipe-box"}) })
		if written {
			saved, _, _ := latestBackup(p.state)
			if want := "The earlier one is saved at " + saved + ". " + refusedToken(p.config) + " Run `ovenlight setup-sharing --remove recipe-box` once the new one is stored."; err == nil ||
				!strings.HasPrefix(err.Error(), "Ovenlight couldn't read which policy is live (") || !strings.HasSuffix(err.Error(), want) || strings.Contains(out, stay) || len(f.PolicyWrites) != 1 {
				t.Errorf("after the write: %v\n%s%s", err, out, errOut)
			}
		} else if err != nil || strings.Count(out, refusedToken(p.config)) != 1 || !strings.Contains(out, stay) || len(f.PolicyWrites) != 0 {
			t.Errorf("before the write: %v\n%s%s", err, out, errOut)
		}
	}
}

// Unpublishing an app on the old computer, once a new one shares it, deletes the old node and
// leaves the policy as it is, so the guests who joined on the new computer keep the app.
func TestUnpublishOnTheOldComputerLeavesTheNewOnesRules(t *testing.T) {
	p, f := unpublishFixture(t, "coach")
	f.SetPolicy(writtenPolicy(t, "coach"))
	written := string(f.Policy)
	f.Devices = append(f.Devices, tsapi.Device{NodeID: "nCoachNew", Name: "coach-1.tail1.ts.net", Hostname: "coach", Tags: []string{policy.AppTag("coach")}})
	out, stderr, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "coach"}) })
	if err != nil || string(f.Policy) != written || !strings.Contains(out, "coach may also be shared from coach-1, so") {
		t.Errorf("%v\n%s%s", err, out, stderr)
	}
	if len(f.Devices) != 1 || f.Devices[0].NodeID != "nCoachNew" {
		t.Errorf("devices left: %+v", f.Devices)
	}
}

// However the policy change fails, the app is unpublished, so unpublish names the command that
// takes its rules out later: its own would find nothing to unpublish.
func TestUnpublishAfterAPolicyErrorNamesTheWayOn(t *testing.T) {
	for what, breakIt := range map[string]func(*tsapitest.Fake){
		"a use of the tag elsewhere": func(f *tsapitest.Fake) {
			f.SetPolicy(withRule(t, writtenPolicy(t, "coach"), map[string]any{"action": "accept", "src": []string{"autogroup:admin"}, "dst": []string{"tag:ovenlight-app-coach:22"}}))
		},
		"a policy that doesn't parse": func(f *tsapitest.Fake) { f.SetPolicy([]byte("{")) },
	} {
		p, f := unpublishFixture(t, "coach")
		breakIt(f)
		out, _, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "coach"}) })
		if err == nil || !strings.HasSuffix(out, "`ovenlight setup-sharing --remove coach` takes them out later.\n") {
			t.Errorf("%s: %v\n%s", what, err, out)
		}
		if again := cmdUnpublish([]string{"--config", p.config, "--state", p.state, "coach"}); again == nil {
			t.Errorf("%s: unpublished twice", what)
		}
	}
}

// unpublishFixture is a computer in a terminal that shares apps, the first with a node in
// the tailnet and an API credential that works. No connector runs on it.
func unpublishFixture(t *testing.T, apps ...string) (*paths, *tsapitest.Fake) {
	t.Helper()
	f := tsapitest.New()
	t.Cleanup(f.Close)
	f.Devices = []tsapi.Device{{NodeID: "nHere", Hostname: apps[0], Tags: []string{policy.AppTag(apps[0])}}}
	t.Setenv("HOME", t.TempDir())
	t.Setenv("OVENLIGHT_DEV", "1") // the fake API is plain http
	state, err := os.MkdirTemp("", "ol")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	p := &paths{config: filepath.Join(t.TempDir(), "config.json"), state: state}
	writeNodeID(t, p.state, apps[0], "nHere")
	cfg := &Config{Owner: "alex@example.com"}
	for i, slug := range apps {
		cfg.Apps = append(cfg.Apps, App{Name: slug, Slug: slug, Port: 4317 + i, Shareable: true})
	}
	if err := cfg.Save(p.config); err != nil {
		t.Fatal(err)
	}
	if err := tsapi.SaveCredentials(credentialsPath(p.config), f.TokenCredentials()); err != nil {
		t.Fatal(err)
	}
	was := fromTerminal
	t.Cleanup(func() { fromTerminal = was })
	fromTerminal = func() bool { return true }
	return p, f
}

// writeNodeID saves app node state for slug that has logged in as the device id, as tsnet
// keeps it.
func writeNodeID(t *testing.T, stateDir, slug, id string) {
	t.Helper()
	data, err := json.Marshal(map[string][]byte{"_profiles": []byte(`{"a1b2":{"ID":"a1b2","NodeID":"` + id + `"}}`)})
	if err == nil {
		err = os.MkdirAll(nodeDir(stateDir, slug), 0o700)
	}
	if err == nil {
		err = os.WriteFile(filepath.Join(nodeDir(stateDir, slug), "tailscaled.state"), data, 0o600)
	}
	if err != nil {
		t.Fatal(err)
	}
}

// damageLogin leaves the app's node here with a state file that can't be read.
func damageLogin(t *testing.T, stateDir, slug string) {
	t.Helper()
	writeNodeID(t, stateDir, slug, "")
	if err := os.WriteFile(filepath.Join(nodeDir(stateDir, slug), "tailscaled.state"), []byte("{"), 0o600); err != nil {
		t.Fatal(err)
	}
}

// With the login of the app's node here unread, a device with the app's tag may be this
// computer's own, so the note on the rules that stay doesn't say it's another's: after an
// unpublish, which has cleared that login, and in setup-sharing --remove.
func TestAnUnreadNodeMayBeThisComputersOwn(t *testing.T) {
	const kept = "Note: recipe-box may also be shared from recipe-box, so its tags and guest rule stay in your policy. " +
		"If that device is an old one, delete it on the Machines page, then run `ovenlight setup-sharing --remove recipe-box`."
	cfg := notesOnly()
	cfg.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317, Shareable: true})
	for name, run := range map[string]func(p *paths) error{
		"unpublish": func(p *paths) error {
			return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "recipe-box"})
		},
		"setup-sharing --remove": func(p *paths) error {
			if err := notesOnly().Save(p.config); err != nil {
				return err
			}
			return cmdSetupSharing([]string{"--config", p.config, "--state", p.state, "--remove", "recipe-box"})
		},
	} {
		t.Run(name, func(t *testing.T) {
			p, f := recordsFixture(t, cfg, "yes", "yes")
			f.SetPolicy(writtenPolicy(t, "notes", "recipe-box"))
			damageLogin(t, p.state, "recipe-box")
			out, errOut, err := captureOutput(t, func() error { return run(p) })
			if err != nil || !strings.Contains(out, kept) || !strings.Contains(string(f.Policy), "recipe-box") {
				t.Errorf("%v\n%s%s", err, out, errOut)
			}
		})
	}
}

// A shareable app whose node never signed in had no device to delete and no tile on a phone,
// so unpublish speaks of neither, whether the connector confirms it or not. Its tags and
// guest rule still go.
func TestUnpublishAShareableAppThatNeverSignedIn(t *testing.T) {
	unfinished, err := json.Marshal(map[string][]byte{"_machinekey": []byte("privkey:c0ffee")})
	if err != nil {
		t.Fatal(err)
	}
	for name, tc := range map[string]struct {
		state   string // the node's saved state
		refused bool   // the connector doesn't confirm it
		want    string
	}{
		"key refused":         {"", false, "Unpublished recipe-box. Its guests are removed when the connector next starts.\nIts tags and guest rule can go from your tailnet policy too.\n\n"},
		"sign-in unfinished":  {string(unfinished), false, "Unpublished recipe-box. Its guests are removed when the connector next starts.\nIts tags and guest rule can go from your tailnet policy too.\n\n"},
		"connector unwilling": {string(unfinished), true, "Unpublished recipe-box. The connector didn't confirm it (a node is still starting); its guests are removed once it does, or when it next starts.\nIts tags and guest rule stay"},
	} {
		t.Run(name, func(t *testing.T) {
			cfg := notesOnly()
			cfg.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317, Shareable: true})
			p, f := recordsFixture(t, cfg, "yes")
			f.Devices = f.Devices[:1]
			f.SetPolicy(writtenPolicy(t, "notes", "recipe-box"))
			if err := jsonfile.Save(sharingPath(p.state), sharingState{}); err != nil {
				t.Fatal(err)
			}
			saveLogin(t, p.state, "recipe-box", "")
			if tc.state != "" {
				if err := os.MkdirAll(nodeDir(p.state, "recipe-box"), 0o700); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(filepath.Join(nodeDir(p.state, "recipe-box"), "tailscaled.state"), []byte(tc.state), 0o600); err != nil {
					t.Fatal(err)
				}
			}
			if tc.refused {
				answerControl(t, p, controlReply{Error: "a node is still starting"})
			}
			out, errOut, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "recipe-box"}) })
			if err != nil || !strings.HasPrefix(out, tc.want) || strings.Contains(out, "Its node") || strings.Contains(out, "on your phone") {
				t.Errorf("%v\n%s%s", err, out, errOut)
			}
			if gone := !strings.Contains(string(f.Policy), "recipe-box"); gone == tc.refused {
				t.Errorf("its rules gone from the policy: %v", gone)
			}
		})
	}
}

// With the state of such an app not cleared, it says only that, and which folder to delete.
func TestAnUnclearedAppThatNeverSignedInClaimsNoDeletion(t *testing.T) {
	state, outside := t.TempDir(), t.TempDir()
	if err := os.Mkdir(filepath.Join(outside, "notes"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := plantLink(outside, filepath.Join(state, "nodes")); err != nil {
		t.Fatal(err)
	}
	p := &paths{config: filepath.Join(t.TempDir(), "config.json"), state: state}
	said, deleted := forgetAppNode(p, "notes")
	if deleted || !strings.HasPrefix(said, "Its state here couldn't be cleared (") || !strings.HasSuffix(said, "): delete "+nodeDir(state, "notes")+" before publishing it again.") {
		t.Errorf("deleted %v: %s", deleted, said)
	}
}

// Another connector's node for an app of the same slug carries the same tag but isn't
// this connector's: publish --shareable refuses while it's there, and unpublishing the
// app here deletes only this connector's own node, known by its ID whatever name it came
// up under, and none for an app whose node never logged in.
func TestSameSlugOnAnotherConnector(t *testing.T) {
	f, run, _ := setupFixture(t, "yes\n")
	tag := policy.AppTag("notes")
	f.Devices = append(f.Devices,
		tsapi.Device{ID: "4", NodeID: "nNotesThere", Name: "notes.tail1.ts.net", Hostname: "notes", Tags: []string{tag}},
		tsapi.Device{ID: "5", NodeID: "nNotesHere", Name: "notes-1.tail1.ts.net", Hostname: "notes", Tags: []string{tag}},
		tsapi.Device{ID: "6", NodeID: "nPlantsThere", Name: "plants.tail1.ts.net", Hostname: "plants", Tags: []string{policy.AppTag("plants")}})
	writeNodeID(t, run.stateDir, "notes", "nNotesHere")
	if err := os.MkdirAll(nodeDir(run.stateDir, "plants"), 0o700); err != nil {
		t.Fatal(err)
	}
	run.apps, run.known = []string{"notes", "plants"}, []string{"coach", "notes", "plants"}
	if _, err := run.apply(t.Context()); err == nil || !strings.HasPrefix(err.Error(), "notes.tail1.ts.net (tagged tag:ovenlight-app-notes) and plants.tail1.ts.net (tagged tag:ovenlight-app-plants) in your tailnet") {
		t.Fatalf("with another connector's notes and plants: %v", err)
	}
	if len(f.PolicyWrites) != 0 {
		t.Fatal("the policy changed")
	}

	p := &paths{config: filepath.Join(t.TempDir(), "config.json"), state: run.stateDir}
	t.Setenv("OVENLIGHT_DEV", "1") // the fake API is plain http
	if err := tsapi.SaveCredentials(credentialsPath(p.config), f.TokenCredentials()); err != nil {
		t.Fatal(err)
	}
	if msg, deleted := forgetAppNode(p, "notes"); !strings.Contains(msg, "deleted from your tailnet") || !deleted {
		t.Errorf("unpublishing notes: %s", msg)
	}
	if msg, deleted := forgetAppNode(p, "plants"); msg != "" || deleted {
		t.Errorf("unpublishing plants, which never logged in: %s", msg)
	}
	var left []string
	for _, d := range f.Devices {
		left = append(left, d.NodeID)
	}
	if !slices.Equal(left, []string{"nMBP", "nPhone", "nCoach", "nNotesThere", "nPlantsThere"}) {
		t.Errorf("devices left: %v", left)
	}

	// With only its own node tagged, renamed notes-1, the change goes ahead.
	writeNodeID(t, run.stateDir, "notes", "nNotesHere")
	f.Devices = append(f.Devices[:3], tsapi.Device{ID: "5", NodeID: "nNotesHere", Name: "notes-1.tail1.ts.net", Hostname: "notes", Tags: []string{tag}})
	run.apps, run.known = []string{"notes"}, []string{"coach", "notes"}
	if _, err := run.apply(t.Context()); err != nil {
		t.Errorf("with only this connector's notes: %v", err)
	}
}

// Without a terminal, setup-sharing and a policy change of publish's say what they change
// and give the command to run in one, as it was given.
func TestPolicyChangesWithoutATerminalGiveTheCommand(t *testing.T) {
	was := fromTerminal
	t.Cleanup(func() { fromTerminal = was })
	fromTerminal = func() bool { return false }
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: dir}
	args := []string{"--config", p.config, "--state", p.state, "--owner-label", "Alex's apps"}
	if err, want := cmdSetupSharing(args), "setup-sharing changes your tailnet policy, so you run it yourself in a terminal window and type yes (there is no --yes). Open one and run:\n  "+
		terminalCommand("setup-sharing", args); err == nil || err.Error() != want {
		t.Errorf("setup-sharing: %v\nwant %s", err, want)
	}
	if err, want := changeAppPolicy(p, &Config{}, "publish --shareable", "ovenlight publish coach --shareable", nil, nil, "", ""),
		"publish --shareable changes your tailnet policy, so you run it yourself in a terminal window and type yes (there is no --yes). Open one and run:\n  ovenlight publish coach --shareable"; err == nil || err.Error() != want {
		t.Errorf("publish --shareable: %v\nwant %s", err, want)
	}
}

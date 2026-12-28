package main

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// releaseBase is where releases come from: each in its version's folder, beside the
// signed index, latest.json. Only a test-key build fetches updates from elsewhere
// (updateBase).
const releaseBase = "https://downloads.ovenlight.app/connector"

// installDocs has the verified install steps, for a release that needs its install script
// and for an owner who installs one by hand.
const installDocs = "https://github.com/snowy-ghost/ovenlight/blob/master/docs/connector.md#check-a-download-first"

// olderDocs has the verified steps to install an older release.
const olderDocs = "https://github.com/snowy-ghost/ovenlight/blob/master/docs/connector.md#install-a-release-by-hand"

// archiveName is this system's release archive.
func archiveName() string {
	name := "macos.tar.gz"
	switch runtime.GOOS {
	case "linux":
		name = "linux-" + runtime.GOARCH + ".tar.gz"
	case "windows":
		name = "windows-" + runtime.GOARCH + ".zip"
	}
	return "ovenlight-connector-" + name
}

// semver reads "1.2.3", without a pre-release part or a leading zero.
func semver(s string) ([3]int, bool) {
	var v [3]int
	parts := strings.Split(s, ".")
	if len(parts) != 3 {
		return v, false
	}
	for i, p := range parts {
		n, err := strconv.Atoi(p)
		if err != nil || n < 0 || strconv.Itoa(n) != p {
			return v, false
		}
		v[i] = n
	}
	return v, true
}

func less(a, b [3]int) bool {
	for i := range a {
		if a[i] != b[i] {
			return a[i] < b[i]
		}
	}
	return false
}

// updateIndex is a signed index: the latest release, the oldest without a known security
// problem, the oldest that may update by binary alone, when it was signed (in seconds),
// and the SHA-256 of each of the latest release's archives. latest and secure stay
// top-level strings, so 1.0.x's doctor still reads them.
type updateIndex struct {
	Latest         string            `json:"latest"`
	Secure         string            `json:"secure"`
	ReinstallBelow string            `json:"reinstallBelow"`
	Serial         int64             `json:"serial"`
	Archives       map[string]string `json:"archives"`

	latest, secure, below [3]int
}

// maxIndexBytes caps an index and its signature. 1.0.x's doctor reads only this much.
const maxIndexBytes = 4096

// readIndex checks an index's signature in namespace, then reads it.
func readIndex(data, sig []byte, namespace string) (*updateIndex, error) {
	if len(data) > maxIndexBytes {
		return nil, errors.New("the index is over 4 KB")
	}
	if err := verifySig(data, sig, namespace); err != nil {
		return nil, err
	}
	return parseIndex(data)
}

// parseIndex reads an index whose signature was checked, now or when it was accepted:
// every version set, and the latest at least secure and reinstallBelow.
func parseIndex(data []byte) (*updateIndex, error) {
	var idx updateIndex
	if err := json.Unmarshal(data, &idx); err != nil {
		return nil, errors.New("the index can't be read")
	}
	var okL, okS, okR bool
	idx.latest, okL = semver(idx.Latest)
	idx.secure, okS = semver(idx.Secure)
	idx.below, okR = semver(idx.ReinstallBelow)
	if !okL || !okS || !okR || idx.Serial <= 0 || less(idx.latest, idx.secure) || less(idx.latest, idx.below) {
		return nil, errors.New("the index isn't complete")
	}
	return &idx, nil
}

// readAgainst reads an index and its signature in namespace, and judges it against the
// index held (nil before the first), which is local state and never checked again: it
// can't lower the held index's secure or reinstallBelow, whatever the scripts allowed. It
// returns the held index too, parsed.
func readAgainst(held, data, sig []byte, namespace string) (idx, h *updateIndex, err error) {
	if idx, err = readIndex(data, sig, namespace); err != nil || held == nil {
		return idx, nil, err
	}
	if h, err = parseIndex(held); err != nil {
		return nil, nil, err
	}
	if less(idx.secure, h.secure) || less(idx.below, h.below) {
		return nil, nil, errors.New("the index lowers secure or reinstallBelow")
	}
	return idx, h, nil
}

// checkIndex reads a fetched latest.json and its signature against the index held. The
// same bytes are a verified check with nothing new. A higher serial replaces the held
// index (fresh). Anything else is refused, and isn't a verified check.
func checkIndex(held, data, sig []byte) (idx *updateIndex, fresh bool, err error) {
	idx, h, err := readAgainst(held, data, sig, nsLatest)
	switch {
	case err != nil:
		return nil, false, err
	case bytes.Equal(data, held):
		return idx, false, nil
	case h != nil && idx.Serial <= h.Serial:
		return nil, false, errors.New("the index is older than the one held")
	}
	return idx, true, nil
}

// updateTarget is the release idx names for a connector at version v, and when it's due:
// two days after this computer first saw it named (seen), or at once when v is below
// secure. There's none ("") when the latest isn't newer than v, so never a downgrade, and
// when v is below reinstallBelow (script): an update replaces only the binary, so that
// release needs its install script.
func updateTarget(v string, idx *updateIndex, seen time.Time) (target string, due time.Time, script bool) {
	cur, ok := semver(v)
	switch {
	case !ok || !less(cur, idx.latest):
		return "", time.Time{}, false
	case less(cur, idx.below):
		return "", time.Time{}, true
	case less(cur, idx.secure):
		return idx.Latest, seen, false
	}
	return idx.Latest, seen.Add(48 * updateHour), false
}

// dayTime is t's local time of day on the updater's clock. A test-key build may shorten
// the updater's hour, and with it the day, which still runs from 00:00 to 24:00.
func dayTime(t time.Time) time.Duration {
	h, m, s := t.Local().Clock()
	wall := time.Duration(h)*time.Hour + time.Duration(m)*time.Minute + time.Duration(s)*time.Second + time.Duration(t.Nanosecond())
	return wall % (24 * updateHour) * (time.Hour / updateHour)
}

// updateClient fetches updates. It follows no redirect, which could lead off the release
// host, and its transport is the relay's and the Tailscale API's (see push.NewTransport),
// whose proxy the network can choose on Windows, so a proxy's refusal is told in our own
// words. Go dials apart from the request, so a fetch that stalls (stallTimeout) leaves its
// dial running until its own bound: 30 seconds for the TCP connection, and for a TLS
// handshake a minute.
var updateClient = &http.Client{
	Transport: func() *http.Transport {
		tr := push.NewTransport()
		tr.TLSHandshakeTimeout = time.Minute
		tr.OnProxyConnectResponse = func(_ context.Context, _ *url.URL, _ *http.Request, r *http.Response) error {
			if r.StatusCode != http.StatusOK {
				return proxyRefused(r.StatusCode)
			}
			return nil
		}
		return tr
	}(),
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

// proxyRefused is a proxy's refusal of a CONNECT, by its status code.
type proxyRefused int

func (c proxyRefused) Error() string {
	return fmt.Sprintf("the proxy refused the connection: %d %s", int(c), http.StatusText(int(c)))
}

// downloadTimeout bounds an archive's download: the cap at 1 Mbit/s takes 18 minutes.
const downloadTimeout = 30 * time.Minute

// fetchIndex fetches the published index and its signature from base, within a minute.
func fetchIndex(ctx context.Context, base string) (data, sig []byte, err error) {
	ctx, cancel := context.WithTimeout(ctx, time.Minute)
	defer cancel()
	if data, err = fetchSmall(ctx, base+"/latest.json"); err == nil {
		sig, err = fetchSmall(ctx, base+"/latest.json.sig")
	}
	return data, sig, err
}

// fetchSmall reads a file of at most maxIndexBytes.
func fetchSmall(ctx context.Context, url string) ([]byte, error) {
	resp, err := get(ctx, url)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(io.LimitReader(resp.Body, maxIndexBytes+1))
	if err == nil && len(b) > maxIndexBytes {
		err = errors.New(url + " is over 4 KB")
	}
	return b, err
}

// get fetches url, refusing anything but a 200. Its caller caps what it reads. Its
// errors, and its body's, are in our own words: Go's can carry text from whoever is on the
// network (a certificate's names, a proxy's or a server's reply, the reason a server sent),
// and an update's error reaches status, doctor and the owner's agent. The log keeps Go's.
//
// A fetch that waits stallTimeout with nothing arriving fails.
func get(ctx context.Context, url string) (*http.Response, error) {
	s := newStaller(ctx)
	req, err := http.NewRequestWithContext(s.ctx, http.MethodGet, url, nil)
	if err != nil {
		s.stop()
		return nil, err
	}
	resp, err := updateClient.Do(req)
	if err != nil {
		err = s.err(err)
		s.stop()
		return nil, netError(url, err)
	}
	if resp.StatusCode != http.StatusOK {
		resp.Body.Close()
		s.stop()
		return nil, fmt.Errorf("%s: %d %s", url, resp.StatusCode, http.StatusText(resp.StatusCode))
	}
	s.timer.Reset(stallTimeout)
	resp.Body = netBody{resp.Body, url, s}
	return resp, nil
}

// stallTimeout is how long a fetch waits with nothing arriving: for its connection, a
// proxy's CONNECT, TLS and the response's headers together, then for each read of its
// body. A release host, proxy or middlebox that takes the connection and goes silent then
// fails the fetch, rather than holding the updater, and its lock, until the fetch's own
// deadline (30 minutes for an archive). A slow download goes on while its data arrives.
// On Windows, Go's timers count the time asleep, so a fetch under way when the computer
// sleeps for longer than this fails on wake. A download that fails so is tried again the
// next night, as any failed one is (planUpdate). Tests shorten it.
var stallTimeout = time.Minute

// errStalled is the cause of a fetch's stall: Go's error for a network read past its
// deadline, which netError calls a timeout.
var errStalled = os.ErrDeadlineExceeded

// staller cancels a fetch's context, with errStalled, once its timer fires: stallTimeout
// after the fetch starts, and after each read that brought data.
type staller struct {
	ctx    context.Context
	cancel context.CancelCauseFunc
	timer  *time.Timer
}

func newStaller(ctx context.Context) *staller {
	ctx, cancel := context.WithCancelCause(ctx)
	return &staller{ctx, cancel, time.AfterFunc(stallTimeout, func() { cancel(errStalled) })}
}

// err is err, led by errStalled when the fetch stalled and err doesn't carry it: netError
// then calls it a timeout, and its log keeps Go's error, which tells a stall before the
// reply from one in the body. Go's HTTP/1 reports the cause, and its HTTP/2 a canceled
// request as canceled.
func (s *staller) err(err error) error {
	if context.Cause(s.ctx) == errStalled && !errors.Is(err, errStalled) {
		return fmt.Errorf("%w: %w", errStalled, err)
	}
	return err
}

// stop ends the fetch's context once it's done with.
func (s *staller) stop() {
	s.timer.Stop()
	s.cancel(nil)
}

// netBody is a response body whose read errors are in our own words, and that fails once
// nothing has arrived for stallTimeout.
type netBody struct {
	io.ReadCloser
	url string
	s   *staller
}

func (b netBody) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	if n > 0 {
		b.s.timer.Reset(stallTimeout)
	}
	if err != nil && err != io.EOF {
		err = netError(b.url, b.s.err(err))
	}
	return n, err
}

func (b netBody) Close() error {
	err := b.ReadCloser.Close()
	b.s.stop()
	return err
}

// netError is why a fetch of url failed, in our own words, and logs Go's, quoted so that
// it stays on one line.
func netError(url string, err error) error {
	log.Printf("updates: fetching %s: %q", url, err)
	var (
		refused proxyRefused
		timeout interface{ Timeout() bool }
		dns     *net.DNSError
		cert    *tls.CertificateVerificationError
	)
	what := "the connection failed"
	switch {
	case errors.As(err, &refused):
		what = refused.Error()
	case errors.Is(err, context.DeadlineExceeded), errors.As(err, &timeout) && timeout.Timeout():
		what = "it timed out"
	case errors.As(err, &dns):
		what = "a name didn't resolve"
	case errors.As(err, &cert):
		what = "the server's certificate didn't verify"
	}
	return fmt.Errorf("%s: %s", url, what)
}

// downloadArchive fetches this system's archive of idx's latest release, from its
// version's folder under base, into bin/ovenlight.download (bin is the bin folder, or the
// folder refreshUninstall writes into), hashing as it streams, within downloadTimeout and
// maxArchiveBytes. The file is always new, with any old one deleted first, and it's kept
// only when its SHA-256 is the one idx lists.
func downloadArchive(ctx context.Context, base, bin string, idx *updateIndex) (string, error) {
	path := filepath.Join(bin, "ovenlight.download")
	f, err := createNew(path, 0o600)
	if err != nil {
		return "", err
	}
	name := archiveName()
	want, ok := idx.Archives[name]
	if !ok {
		f.Close()
		os.Remove(path)
		return "", errors.New("the index lists no " + name)
	}
	ctx, cancel := context.WithTimeout(ctx, downloadTimeout)
	defer cancel()
	h := sha256.New()
	var n int64
	resp, err := get(ctx, base+"/"+idx.Latest+"/"+name)
	if err == nil {
		n, err = io.Copy(io.MultiWriter(f, h), io.LimitReader(resp.Body, maxArchiveBytes+1))
		resp.Body.Close()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	switch {
	case err != nil:
	case n > maxArchiveBytes:
		err = errors.New(name + " is over the size cap")
	case hex.EncodeToString(h.Sum(nil)) != want:
		err = errors.New(name + " doesn't match the index")
	}
	if err != nil {
		os.Remove(path)
		return "", err
	}
	return path, nil
}

// extractBinary takes the connector out of a downloaded archive of version, by its exact
// name, ovenlight-connector-<version>/ovenlight (ovenlight.exe on Windows), into
// bin/ovenlight.next (ovenlight.next.exe).
func extractBinary(archive, bin, version string) (string, error) {
	exe, next := "ovenlight", "ovenlight.next"
	if runtime.GOOS == "windows" {
		exe, next = "ovenlight.exe", "ovenlight.next.exe"
	}
	out := filepath.Join(bin, next)
	if err := extractEntry(archive, strings.HasSuffix(archiveName(), ".zip"), "ovenlight-connector-"+version+"/"+exe, out); err != nil {
		return "", err
	}
	return out, nil
}

// extractEntry copies the first entry named name out of a .zip or .tar.gz archive into
// out, a new file with any old one deleted first, synced to disk, within maxArchiveBytes.
// Nothing else in the archive is written anywhere. The archive is the one the signed
// index lists. The updater takes out the binary, which checkNext runs, and the uninstall
// script (refreshUninstall).
func extractEntry(archive string, zipped bool, name, out string) (err error) {
	f, err := createNew(out, 0o755)
	if err != nil {
		return err
	}
	defer func() {
		if cerr := f.Close(); err == nil {
			err = cerr
		}
		if err != nil {
			os.Remove(out)
		}
	}()
	var r io.Reader
	if zipped {
		z, err := zip.OpenReader(archive)
		if err != nil {
			return err
		}
		defer z.Close()
		for _, e := range z.File {
			if e.Name == name {
				rc, err := e.Open()
				if err != nil {
					return err
				}
				defer rc.Close()
				r = rc
				break
			}
		}
	} else {
		a, err := os.Open(archive)
		if err != nil {
			return err
		}
		defer a.Close()
		gz, err := gzip.NewReader(a)
		if err != nil {
			return err
		}
		for tr := tar.NewReader(gz); r == nil; {
			h, err := tr.Next()
			if err == io.EOF {
				break
			} else if err != nil {
				return err
			}
			if h.Name == name {
				r = tr
			}
		}
	}
	if r == nil {
		return errors.New("the archive has no " + name)
	}
	n, err := io.Copy(f, io.LimitReader(r, maxArchiveBytes+1))
	if err == nil && n > maxArchiveBytes {
		err = errors.New("the archive's " + name + " is over the size cap")
	}
	if err != nil {
		return err
	}
	return f.Sync()
}

// createNew creates path as a new file, deleting any old one first, so nothing written
// earlier, or still open or running, is written into.
func createNew(path string, perm os.FileMode) (*os.File, error) {
	if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	return os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, perm)
}

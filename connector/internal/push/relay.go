package push

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"

	"tailscale.com/net/tshttpproxy"
)

// DefaultRelay is Pilot Light's relay. OVENLIGHT_RELAY_URL replaces it, for development.
const DefaultRelay = "https://relay.ovenlight.app"

// MaxBatch is the most messages one send carries.
const MaxBatch = 100

// Outgoing is one sealed message for one phone, as the relay takes it.
type Outgoing struct {
	To     Address `json:"to"`
	Grant  string  `json:"grant"` // the registration's: the relay sends only if To allows it
	Sealed string  `json:"sealed"`
	// Collapse is the computer's alert key on its Offline Alert and its all-clear, which the
	// relay gives APNs as apns-collapse-id, so the all-clear replaces the alert in place.
	Collapse string `json:"collapse,omitempty"`
}

// Result is what became of one Outgoing: StatusSent, StatusGone (the push service no
// longer takes the address, so its registrations go), StatusNotAllowed, StatusFailed, or
// for an alert StatusPhoneLimit. A failed one has the push service's reason, and Passing,
// the relay's word on whether it may go through if tried again: the service couldn't be
// reached or answered 429 or 5xx, or FCM turned down the relay's access token, which the
// relay signs again for the next send.
type Result struct {
	Status  string `json:"status"`
	Reason  string `json:"reason,omitempty"`
	Passing bool   `json:"passing,omitempty"`
}

const (
	StatusSent   = "sent"
	StatusGone   = "gone"
	StatusFailed = "failed"
	// StatusNotAllowed is a push the relay didn't send: the phone at that address doesn't
	// allow its grant (it removed the app, or has no binding at the relay), so the
	// registrations at that address with that grant go without it (see Registry.Refused).
	StatusNotAllowed = "not_allowed"
	// StatusPhoneLimit is an alert the relay didn't send: the connector sent alerts to
	// as many phones as it may in the last 30 days, and this one isn't among them.
	StatusPhoneLimit = "phone_limit"
)

// Relay codes the connector acts on.
const (
	CodeNotSubscribed     = "not_subscribed"
	CodeTooManyConnectors = "too_many_connectors"
	CodeClosed            = "closed" // support closed the purchase to every connector but those it named
	CodeRateLimited       = "rate_limited"
	CodeStale             = "stale"
	CodeOverQuota         = "over_quota"
	CodeNotYours          = "not_yours"
	CodeTooLarge          = "too_large"
	CodeBusy              = "busy"
)

// ReasonDay is a send's rate_limited refusal for the purchase's 2,000 messages a day, each
// phone a message reaches counting one. The relay doesn't say which limit refused it, so
// Relay.do tells it by the route and the pause: every other limit on /v1/send asks for a
// minute or less, and another route's pause until midnight is one of that route's own.
const ReasonDay = "day"

// relayCodes are every code the relay sends: those above, and those the connector only shows.
var relayCodes = []string{CodeNotSubscribed, CodeTooManyConnectors, CodeClosed, CodeRateLimited, CodeStale, CodeOverQuota, CodeNotYours, CodeTooLarge, CodeBusy,
	"bad_request", "not_found", "unavailable"}

// Error is the relay's refusal.
type Error struct {
	Status     int
	Code       string
	Message    string // the connector's own, for a refusal Hold answers in the relay's place
	RetryAfter time.Duration
	Seq        int64  // a stale answer's: the seq the relay holds, 0 when it doesn't say
	Reason     string // ReasonDay for a send refused for the day's messages, else ""
}

// WroteNothing is whether the relay answered that it wrote nothing, so still holds what it
// held: a 4xx, or busy. Any other answer may come after it wrote.
func (e *Error) WroteNothing() bool { return e.Status/100 == 4 || e.Code == CodeBusy }

func (e *Error) Error() string {
	if e.Message != "" {
		return e.Message
	}
	return fmt.Sprintf("the relay answered %d %s", e.Status, e.Code)
}

// Relay talks to Pilot Light's relay. Every request carries the owner's purchase, as a
// proof from the store that sold it, and the connector's ID.
type Relay struct {
	Base string
	// Answered takes what each answer the relay took says of the proof sent: until when
	// the purchase counts, and the newer proof the relay holds for it (a renewal or a
	// replaced token), "" for none, which the connector keeps in place of its own.
	Answered func(sent, newer string, until time.Time)
	// Hold, when set, answers a request under proof in the relay's place: an error it
	// returns, the request returns without sending anything. A check-in or a stop it
	// never answers: their caller holds them itself, as a watch the relay may hold for
	// the computer needs them to reach it.
	Hold func(proof string) error
	// Done, when set, takes how each request under proof that Hold let go ended.
	Done func(proof string, err error)
	// Dated, when set, takes the relay's time as each answer's Date header puts it, zero
	// when it carries none.
	Dated func(time.Time)
	// Pass, when set, gives the pass a check-in or stop under proof carries, "" for none:
	// the one the relay last answered for its purchase (Beat.Pass), which counts it in that
	// purchase's own lane there, apart from whatever else the computer's address sends.
	Pass func(proof string) string
}

// Send hands the relay sealed messages, MaxBatch at a time, and returns what became of
// each, in order. It stops at the first batch the relay refuses. With none it sends one
// empty batch, which asks the relay about the purchase alone.
func (r *Relay) Send(ctx context.Context, proof, connector string, msgs []Outgoing) ([]Result, error) {
	return batched(ctx, r, "/v1/send", proof, connector, "messages", msgs)
}

// batched posts items to path as field, MaxBatch at a time, and returns what became of
// each, in order. It stops at the first batch the relay refuses. With none it sends one
// empty batch.
func batched[T any](ctx context.Context, r *Relay, path, proof, connector, field string, items []T) ([]Result, error) {
	var results []Result
	for start := 0; start == 0 || start < len(items); start += MaxBatch {
		batch := items[start:min(start+MaxBatch, len(items))]
		if batch == nil {
			batch = []T{} // the relay takes a list, never null
		}
		var reply struct {
			Results []Result `json:"results"`
		}
		err := r.post(ctx, path, proof, map[string]any{"connector": connector, field: batch}, &reply)
		if err != nil {
			return results, err
		}
		if len(reply.Results) != len(batch) {
			return results, fmt.Errorf("the relay answered %d results for %d %s", len(reply.Results), len(batch), field)
		}
		results = append(results, reply.Results...)
	}
	return results, nil
}

// The relay's line for one computer: it sends the computer's notifications to at most
// LinePhones phones in 30 days, with SleepPlaces more kept for its Offline Alerts, so the
// Offline Alert reaches SleepLinePhones. A phone's place frees up 30 days after its last.
const (
	LinePhones      = 15
	SleepPlaces     = 5
	SleepLinePhones = LinePhones + SleepPlaces
)

// Beat is the relay's answer to a check-in, or a stop's AlertedAt.
type Beat struct {
	Watching bool `json:"watching"`
	// Refused is the down messages, by index, the relay won't send: phones past its
	// line of SleepLinePhones.
	Refused []int `json:"refused"`
	// NotAllowed is the down messages, by index, whose phone doesn't allow their grant:
	// the relay neither sends nor watches them, and they take no place in its line.
	NotAllowed []int `json:"notAllowed"`
	// AlertedAt is when the relay delivered this computer's Offline Alert, in Unix seconds,
	// on every check-in and stop after that until one echoes it as heard: none otherwise.
	AlertedAt int64 `json:"alertedAt"`
	// Pass is what the relay answers a Play purchase's check-ins with for the later
	// check-ins and stops to carry (Relay.Pass). It's for Proof, the newer proof the answer
	// holds, or for the one sent when that's "".
	Pass  string `json:"pass"`
	Proof string `json:"proof"`
}

// Heartbeat checks in for the next every, with the Offline Alert the relay sends if no
// check-in follows in time. With no down messages the relay stops watching. A quietUntil
// that isn't zero holds the alert until every twice and a minute after it. A heard that
// isn't zero is the AlertedAt the connector last heard and keeps, which the relay then
// answers no more.
func (r *Relay) Heartbeat(ctx context.Context, proof, connector string, every time.Duration, quietUntil time.Time, down []Outgoing, heard int64) (Beat, error) {
	if down == nil {
		down = []Outgoing{}
	}
	body := map[string]any{"connector": connector, "every": int(every / time.Second), "down": down}
	if !quietUntil.IsZero() {
		body["quietUntil"] = quietUntil.Unix()
	}
	if heard != 0 {
		body["alertedAt"] = heard
	}
	return r.checkIn(ctx, "/v1/heartbeat", proof, body)
}

// Stop tells the relay to stop watching the connector, as for an uninstall, so no sleep
// alert follows. It answers AlertedAt and takes heard as Heartbeat does.
func (r *Relay) Stop(ctx context.Context, proof, connector string, heard int64) (Beat, error) {
	body := map[string]any{"connector": connector}
	if heard != 0 {
		body["alertedAt"] = heard
	}
	return r.checkIn(ctx, "/v1/heartbeat/stop", proof, body)
}

// checkIn posts a check-in or stop with the pass Pass gives for proof.
func (r *Relay) checkIn(ctx context.Context, path, proof string, body map[string]any) (Beat, error) {
	if r.Pass != nil {
		if pass := r.Pass(proof); pass != "" {
			body["pass"] = pass
		}
	}
	var beat Beat
	err := r.post(ctx, path, proof, body, &beat)
	return beat, err
}

// post sends body, with the proof, as JSON.
func (r *Relay) post(ctx context.Context, path, proof string, body map[string]any, reply any) error {
	body["proof"] = proof
	data, err := json.Marshal(body)
	if err != nil {
		return err
	}
	return r.do(ctx, http.MethodPost, path, proof, data, http.Header{"Content-Type": {"application/json"}}, reply, maxAnswer)
}

// maxAnswer is the most of an answer from the relay the connector reads, but for the
// index's, whose missing names are as many as the up to 4 MiB of names it sends:
// maxIndexAnswer.
const maxAnswer, maxIndexAnswer = 1 << 20, 8 << 20

// requestTimeout is how long a request to the relay may take: 20 seconds, plus what its
// body needs at 32 KiB a second, so an 8 MiB body has over four minutes on a slow uplink.
// An index is timed on twice its names, as its answer lists the ones the relay lacks.
func requestTimeout(size int) time.Duration {
	return 20*time.Second + time.Duration(size)*time.Second/(32<<10)
}

// NewTransport is Go's default transport for the connector's own requests to the internet,
// with two changes. An HTTP/2 connection that hears nothing for 15 seconds is asked whether
// it's still there and closed 30 later with no answer, as after a network change that left
// it dead: a request would otherwise wait on it until the system gives it up, many minutes.
// The 30 leave the question time to get past an upload on a slow line. And it takes the
// proxy Tailscale does, signing in to it as Tailscale does: on Windows, the system's when
// the environment names none. The log keeps neither its address nor its sign-in from the
// lookup or a CONNECT, though main's logTo has to drop the line Tailscale's own lookup
// writes. The error of a dial, or of a connection that breaks, can name the address, never
// the sign-in.
func NewTransport() *http.Transport {
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.HTTP2 = &http.HTTP2Config{SendPingTimeout: 15 * time.Second, PingTimeout: 30 * time.Second}
	tr.Proxy = func(req *http.Request) (*url.URL, error) {
		if proxy, err := http.ProxyFromEnvironment(req); proxy != nil || err != nil {
			return proxy, err
		}
		// The network's proxy script gets the URL, so a mailbox object's name stays out of it.
		host := &http.Request{URL: &url.URL{Scheme: req.URL.Scheme, Host: req.URL.Host}}
		return tshttpproxy.ProxyFromEnvironment(host.WithContext(req.Context()))
	}
	tshttpproxy.SetTransportGetProxyConnectHeader(tr)
	tr.OnProxyConnectResponse = nil // it logs each CONNECT, with the proxy and part of its sign-in
	return tr
}

// relayClient follows no redirect, so the proof in a request's body goes to the relay
// alone: a redirect is an answer like any other.
var relayClient = &http.Client{
	Transport:     NewTransport(),
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

// do sends one request carrying proof, reads up to max of the answer, hands Dated its
// time, Answered what it says of the proof, and Done how it ended.
func (r *Relay) do(ctx context.Context, method, path, proof string, data []byte, header http.Header, reply any, max int64) (err error) {
	if r.Hold != nil && !strings.HasPrefix(path, "/v1/heartbeat") {
		if err := r.Hold(proof); err != nil {
			return err
		}
	}
	if r.Done != nil {
		defer func() { r.Done(proof, err) }()
	}
	size := len(data)
	if path == "/v1/box/index" {
		size *= 2
	}
	ctx, cancel := context.WithTimeout(ctx, requestTimeout(size))
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, method, r.Base+path, bytes.NewReader(data))
	if err != nil {
		return bare(err)
	}
	for name, values := range header {
		req.Header[name] = values
	}
	req.Header.Set("User-Agent", "ovenlight-connector") // no version: the relay needs none
	resp, err := relayClient.Do(req)
	if err != nil {
		return bare(err)
	}
	defer resp.Body.Close()
	if r.Dated != nil {
		date, _ := http.ParseTime(resp.Header.Get("Date")) // zero when it carries none
		r.Dated(date)
	}
	answer, err := io.ReadAll(io.LimitReader(resp.Body, max))
	if err != nil {
		return err
	}
	if resp.StatusCode != http.StatusOK {
		// What the relay says reaches the owner's agent, in status and in what notify
		// answers, so it's taken only as the connector knows it: a code the relay sends,
		// none of the relay's own text, and a Retry-After of a day at most, its longest limit.
		e := &Error{Status: resp.StatusCode}
		var fields struct {
			Code string `json:"code"`
		}
		if json.Unmarshal(answer, &fields) == nil && slices.Contains(relayCodes, fields.Code) {
			e.Code = fields.Code
		}
		if s, err := strconv.Atoi(resp.Header.Get("Retry-After")); err == nil && s > 0 {
			e.RetryAfter = time.Duration(min(s, 24*60*60)) * time.Second
		}
		if path == "/v1/send" && e.Code == CodeRateLimited && e.RetryAfter > time.Minute {
			e.Reason = ReasonDay
		}
		// A box PUT's stale names the seq the relay holds, a whole number within a double's
		// exact range. Read apart from the code, so a malformed seq can't lose it.
		var named struct {
			Seq json.Number `json:"seq"`
		}
		if e.Code == CodeStale && json.Unmarshal(answer, &named) == nil {
			if seq, err := strconv.ParseInt(string(named.Seq), 10, 64); err == nil && seq > 0 && seq <= 1<<53-1 {
				e.Seq = seq
			}
		}
		return e
	}
	var said struct {
		Proof string    `json:"proof"`
		Until time.Time `json:"until"`
	}
	if json.Unmarshal(answer, &said) == nil && (said.Proof != "" || !said.Until.IsZero()) && r.Answered != nil {
		r.Answered(proof, said.Proof, said.Until)
	}
	if reply == nil {
		return nil
	}
	if err := json.Unmarshal(answer, reply); err != nil {
		return fmt.Errorf("the relay's answer: %w", err)
	}
	return nil
}

// bare is a request's error without the URL net/http puts in it, which for the mailbox
// names a box object, whose name reads its ciphertext. What callers test stays: a timeout
// (net.Error) and a cancellation (errors.Is with the context's error).
func bare(err error) error {
	if e, ok := err.(*url.Error); ok {
		return e.Err
	}
	return err
}

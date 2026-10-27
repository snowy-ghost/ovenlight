package push

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// DefaultRelay is Pilot Light's relay. OVENLIGHT_RELAY_URL replaces it, for development.
const DefaultRelay = "https://relay.ovenlight.app"

// MaxBatch is the most messages one send carries.
const MaxBatch = 100

// Outgoing is one sealed message for one phone, as the relay takes it.
type Outgoing struct {
	To     Address `json:"to"`
	Sealed string  `json:"sealed"`
}

// Result is what became of one Outgoing: StatusSent, StatusGone (the push service no
// longer takes the address, so its registrations go), StatusFailed, or for an alert
// StatusPhoneLimit.
type Result struct {
	Status string `json:"status"`
	Reason string `json:"reason,omitempty"`
}

const (
	StatusSent   = "sent"
	StatusGone   = "gone"
	StatusFailed = "failed"
	// StatusPhoneLimit is an alert the relay didn't send: the connector sent alerts to
	// as many phones as it may in the last 30 days, and this one isn't among them.
	StatusPhoneLimit = "phone_limit"
)

// Passing reports whether a failed result may go through if tried again: the push
// service couldn't be reached, failed itself or asked for a pause, or FCM turned down the
// relay's access token, which the relay signs again for the next send. The reasons are
// APNs's and FCM's.
func (res Result) Passing() bool {
	switch res.Reason {
	case "Unreachable", "TooManyRequests", "InternalServerError", "ServiceUnavailable", "Shutdown",
		"UNAVAILABLE", "INTERNAL", "QUOTA_EXCEEDED", "UNAUTHENTICATED":
		return true
	}
	code, ok := strings.CutPrefix(res.Reason, "HTTP ")
	return ok && (code == "429" || strings.HasPrefix(code, "5"))
}

// Relay codes the connector acts on.
const (
	CodeNotSubscribed     = "not_subscribed"
	CodeTooManyConnectors = "too_many_connectors"
	CodeRateLimited       = "rate_limited"
	CodeStale             = "stale"
	CodeOverQuota         = "over_quota"
	CodeNotYours          = "not_yours"
	CodeTooLarge          = "too_large"
	CodeBusy              = "busy"
)

// Error is the relay's refusal.
type Error struct {
	Status     int
	Code       string
	Message    string // the connector's own, for a refusal Hold answers in the relay's place
	RetryAfter time.Duration
}

func (e *Error) Error() string {
	if e.Message != "" {
		return e.Message
	}
	return fmt.Sprintf("the relay answered %d %s", e.Status, e.Code)
}

// Relay talks to Pilot Light's relay. Every request carries the owner's purchase, as a
// proof from the store that sold it, and the connector's ID.
type Relay struct {
	Base      string
	UserAgent string
	// Answered takes what each answer the relay took says of the proof sent: until when
	// the purchase counts, and the newer proof the relay holds for it (a renewal or a
	// replaced token), "" for none, which the connector keeps in place of its own.
	Answered func(sent, newer string, until time.Time)
	// Hold, when set, answers a request under proof in the relay's place: an error it
	// returns, the request returns without sending anything.
	Hold func(proof string) error
	// Done, when set, takes how each request under proof ended, Hold's answer included.
	Done func(proof string, err error)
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

// Heartbeat checks in for the next every, with the sleep alert the relay sends if no
// check-in follows in time. With no down messages the relay stops watching. Refused is
// the down messages, by index, the relay won't send: phones past the 10-phone line.
func (r *Relay) Heartbeat(ctx context.Context, proof, connector string, every time.Duration, down []Outgoing) (watching bool, refused []int, err error) {
	if down == nil {
		down = []Outgoing{}
	}
	var reply struct {
		Watching bool  `json:"watching"`
		Refused  []int `json:"refused"`
	}
	err = r.post(ctx, "/v1/heartbeat", proof, map[string]any{"connector": connector,
		"every": int(every / time.Second), "down": down}, &reply)
	return reply.Watching, reply.Refused, err
}

// Stop tells the relay the connector is stopping on purpose, so no sleep alert follows.
func (r *Relay) Stop(ctx context.Context, proof, connector string) error {
	return r.post(ctx, "/v1/heartbeat/stop", proof, map[string]any{"connector": connector}, nil)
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
func requestTimeout(size int) time.Duration {
	return 20*time.Second + time.Duration(size)*time.Second/(32<<10)
}

// do sends one request carrying proof, reads up to max of the answer, hands Answered what
// it says of the proof, and Done how it ended.
func (r *Relay) do(ctx context.Context, method, path, proof string, data []byte, header http.Header, reply any, max int64) (err error) {
	if r.Done != nil {
		defer func() { r.Done(proof, err) }()
	}
	if r.Hold != nil {
		if err := r.Hold(proof); err != nil {
			return err
		}
	}
	ctx, cancel := context.WithTimeout(ctx, requestTimeout(len(data)))
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, method, r.Base+path, bytes.NewReader(data))
	if err != nil {
		return err
	}
	for name, values := range header {
		req.Header[name] = values
	}
	if r.UserAgent != "" {
		req.Header.Set("User-Agent", r.UserAgent)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	answer, err := io.ReadAll(io.LimitReader(resp.Body, max))
	if err != nil {
		return err
	}
	if resp.StatusCode != http.StatusOK {
		// What the relay says reaches the owner's agent, in status and in what notify
		// answers, so it's taken only as the connector knows it: a code of lowercase words,
		// none of the relay's own text, and a Retry-After of a day at most, its longest limit.
		e := &Error{Status: resp.StatusCode}
		var fields struct {
			Code string `json:"code"`
		}
		if json.Unmarshal(answer, &fields) == nil && len(fields.Code) <= 40 && strings.Trim(fields.Code, "abcdefghijklmnopqrstuvwxyz_") == "" {
			e.Code = fields.Code
		}
		if s, err := strconv.Atoi(resp.Header.Get("Retry-After")); err == nil && s > 0 {
			e.RetryAfter = time.Duration(min(s, 24*60*60)) * time.Second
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

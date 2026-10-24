package push

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"time"
)

// DefaultRelay is Pilot Light's relay. OVENLIGHT_RELAY_URL replaces it, for development.
const DefaultRelay = "https://relay.ovenlight.app"

// MaxBatch is the most messages one send carries.
const MaxBatch = 100

// Outgoing is one sealed message for one device, as the relay takes it.
type Outgoing struct {
	Token   string `json:"token"`
	Sandbox bool   `json:"sandbox"`
	Sealed  string `json:"sealed"`
}

// Result is what became of one Outgoing: StatusSent, StatusGone (APNs no longer takes
// the token, so its registration goes) or StatusFailed.
type Result struct {
	Status string `json:"status"`
	Reason string `json:"reason,omitempty"`
}

const (
	StatusSent   = "sent"
	StatusGone   = "gone"
	StatusFailed = "failed"
)

// Relay codes the connector acts on.
const (
	CodeNotSubscribed     = "not_subscribed"
	CodeTooManyConnectors = "too_many_connectors"
	CodeRateLimited       = "rate_limited"
	CodeStale             = "stale"
	CodeOverQuota         = "over_quota"
	CodeNotYours          = "not_yours"
	CodeTooLarge          = "too_large"
)

// Error is the relay's refusal.
type Error struct {
	Status     int
	Code       string
	Message    string
	RetryAfter time.Duration
}

func (e *Error) Error() string {
	if e.Message != "" {
		return e.Message
	}
	return fmt.Sprintf("the relay answered %d %s", e.Status, e.Code)
}

// Relay talks to Pilot Light's relay. Every request carries the owner's purchase, as
// StoreKit signed it, and the connector's ID.
type Relay struct {
	Base      string
	UserAgent string
	// Renewed takes the newer signed transaction the relay answers with when Apple holds
	// one, so the connector keeps it in place of its own.
	Renewed func(transaction string)
}

// Send hands the relay sealed messages, MaxBatch at a time, and returns what became of
// each, in order. It stops at the first batch the relay refuses.
func (r *Relay) Send(ctx context.Context, transaction, connector string, msgs []Outgoing) ([]Result, error) {
	var results []Result
	for start := 0; start < len(msgs); start += MaxBatch {
		batch := msgs[start:min(start+MaxBatch, len(msgs))]
		var reply struct {
			Results []Result `json:"results"`
		}
		err := r.post(ctx, "/v1/send", map[string]any{"transaction": transaction, "connector": connector, "messages": batch}, &reply)
		if err != nil {
			return results, err
		}
		if len(reply.Results) != len(batch) {
			return results, fmt.Errorf("the relay answered %d results for %d messages", len(reply.Results), len(batch))
		}
		results = append(results, reply.Results...)
	}
	return results, nil
}

// Heartbeat checks in for the next every, with the sleep alert the relay sends if no
// check-in follows in time. With no down messages the relay stops watching.
func (r *Relay) Heartbeat(ctx context.Context, transaction, connector string, every time.Duration, down []Outgoing) (watching bool, err error) {
	if down == nil {
		down = []Outgoing{}
	}
	var reply struct {
		Watching bool `json:"watching"`
	}
	err = r.post(ctx, "/v1/heartbeat", map[string]any{"transaction": transaction, "connector": connector,
		"every": int(every / time.Second), "down": down}, &reply)
	return reply.Watching, err
}

// Stop tells the relay the connector is stopping on purpose, so no sleep alert follows.
func (r *Relay) Stop(ctx context.Context, transaction, connector string) error {
	return r.post(ctx, "/v1/heartbeat/stop", map[string]any{"transaction": transaction, "connector": connector}, nil)
}

func (r *Relay) post(ctx context.Context, path string, body, reply any) error {
	data, err := json.Marshal(body)
	if err != nil {
		return err
	}
	return r.do(ctx, http.MethodPost, path, data, http.Header{"Content-Type": {"application/json"}}, reply)
}

// requestTimeout is how long a request to the relay may take: 20 seconds, plus what its
// body needs at 32 KiB a second, so an 8 MiB body has over four minutes on a slow uplink.
func requestTimeout(size int) time.Duration {
	return 20*time.Second + time.Duration(size)*time.Second/(32<<10)
}

func (r *Relay) do(ctx context.Context, method, path string, data []byte, header http.Header, reply any) error {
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
	answer, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return err
	}
	if resp.StatusCode != http.StatusOK {
		e := &Error{Status: resp.StatusCode}
		var fields struct {
			Error string `json:"error"`
			Code  string `json:"code"`
		}
		if json.Unmarshal(answer, &fields) == nil {
			e.Code, e.Message = fields.Code, fields.Error
		}
		if s, err := strconv.Atoi(resp.Header.Get("Retry-After")); err == nil && s > 0 {
			e.RetryAfter = time.Duration(s) * time.Second
		}
		return e
	}
	var renewed struct {
		Transaction string `json:"transaction"`
	}
	if json.Unmarshal(answer, &renewed) == nil && renewed.Transaction != "" && r.Renewed != nil {
		r.Renewed(renewed.Transaction)
	}
	if reply == nil {
		return nil
	}
	if err := json.Unmarshal(answer, reply); err != nil {
		return fmt.Errorf("the relay's answer: %w", err)
	}
	return nil
}

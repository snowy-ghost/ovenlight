package push

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"time"
)

// The mailbox's kinds of object, as the relay names them: kind/name.
const (
	BoxBody     = "c"
	BoxManifest = "m"
	BoxStarter  = "s"
)

// StatusPaced is a wake the relay held back: the device was woken twice in the last hour.
const StatusPaced = "paced"

// Stored is what the connector keeps in the mailbox, in bytes, and how much it may.
type Stored struct {
	Used  int64 `json:"used"`
	Quota int64 `json:"quota"`
}

// Device is one phone to wake.
type Device struct {
	Token   string `json:"token"`
	Sandbox bool   `json:"sandbox"`
}

// staleTries is how often Put sends a body or starter whose write lost a race (409 stale).
const staleTries = 3

// Put stores one object in the mailbox: kind is BoxBody, BoxManifest (with its seq) or
// BoxStarter (with its expiry). A body's or starter's write that loses a race with
// another is sent again. A manifest's 409 stale is final: the relay holds a newer one.
func (r *Relay) Put(ctx context.Context, transaction, connector, kind, name string, data []byte, seq int64, expires time.Time) (Stored, error) {
	header := http.Header{
		"Content-Type":        {"application/octet-stream"},
		"Authorization":       {"Bearer " + transaction},
		"Ovenlight-Connector": {connector},
	}
	switch kind {
	case BoxManifest:
		header.Set("Ovenlight-Seq", strconv.FormatInt(seq, 10))
	case BoxStarter:
		header.Set("Ovenlight-Expires", strconv.FormatInt(expires.UnixMilli(), 10))
	}
	var stored Stored
	var err error
	for try := 1; try <= staleTries; try++ {
		err = r.do(ctx, http.MethodPut, "/v1/box/"+kind+"/"+name, data, header, &stored)
		var e *Error
		if kind == BoxManifest || !errors.As(err, &e) || e.Code != CodeStale {
			break
		}
	}
	return stored, err
}

// Index sends the connector's full list of objects, as kind/name. The relay deletes this
// connector's objects the list leaves out and answers the listed ones it lacks.
func (r *Relay) Index(ctx context.Context, transaction, connector string, names []string) (missing []string, stored Stored, err error) {
	if names == nil {
		names = []string{}
	}
	var reply struct {
		Missing []string `json:"missing"`
		Stored
	}
	err = r.post(ctx, "/v1/box/index", map[string]any{"transaction": transaction, "connector": connector, "names": names}, &reply)
	return reply.Missing, reply.Stored, err
}

// Wake asks the relay for a background push to each device, MaxBatch at a time, so it
// checks its mailbox, and returns what became of each, in order: StatusSent, StatusGone,
// StatusFailed or StatusPaced. It stops at the first batch the relay refuses.
func (r *Relay) Wake(ctx context.Context, transaction, connector string, devices []Device) ([]Result, error) {
	var results []Result
	for start := 0; start < len(devices); start += MaxBatch {
		batch := devices[start:min(start+MaxBatch, len(devices))]
		var reply struct {
			Results []Result `json:"results"`
		}
		err := r.post(ctx, "/v1/wake", map[string]any{"transaction": transaction, "connector": connector, "devices": batch}, &reply)
		if err != nil {
			return results, err
		}
		if len(reply.Results) != len(batch) {
			return results, fmt.Errorf("the relay answered %d results for %d devices", len(reply.Results), len(batch))
		}
		results = append(results, reply.Results...)
	}
	return results, nil
}

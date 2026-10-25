package push

import (
	"context"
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

// Device is one phone to wake, with the revocation it carries, if any: a sealed removed
// or off manifest, the same bytes as its m/ object, in standard base64.
type Device struct {
	To     Address `json:"to"`
	Record string  `json:"record,omitempty"`
}

// Put stores one object in the mailbox: kind is BoxBody, BoxManifest (with its seq) or
// BoxStarter (with its expiry).
func (r *Relay) Put(ctx context.Context, proof, connector, kind, name string, data []byte, seq int64, expires time.Time) error {
	header := http.Header{
		"Content-Type":        {"application/octet-stream"},
		"Authorization":       {"Bearer " + proof},
		"Ovenlight-Connector": {connector},
	}
	switch kind {
	case BoxManifest:
		header.Set("Ovenlight-Seq", strconv.FormatInt(seq, 10))
	case BoxStarter:
		header.Set("Ovenlight-Expires", strconv.FormatInt(expires.UnixMilli(), 10))
	}
	return r.do(ctx, http.MethodPut, "/v1/box/"+kind+"/"+name, data, header, nil)
}

// Index sends the connector's full list of objects, as kind/name. The relay deletes this
// connector's objects the list leaves out and answers the listed ones it lacks.
func (r *Relay) Index(ctx context.Context, proof, connector string, names []string) ([]string, error) {
	if names == nil {
		names = []string{}
	}
	var reply struct {
		Missing []string `json:"missing"`
	}
	err := r.post(ctx, "/v1/box/index", map[string]any{"proof": proof, "connector": connector, "names": names}, &reply)
	return reply.Missing, err
}

// Wake asks the relay for a background push to each device, MaxBatch at a time, so it
// checks its mailbox, and returns what became of each, in order: StatusSent, StatusGone,
// StatusFailed or StatusPaced. It stops at the first batch the relay refuses.
func (r *Relay) Wake(ctx context.Context, proof, connector string, devices []Device) ([]Result, error) {
	var results []Result
	for start := 0; start < len(devices); start += MaxBatch {
		batch := devices[start:min(start+MaxBatch, len(devices))]
		var reply struct {
			Results []Result `json:"results"`
		}
		err := r.post(ctx, "/v1/wake", map[string]any{"proof": proof, "connector": connector, "devices": batch}, &reply)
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

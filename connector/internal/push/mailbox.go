package push

import (
	"context"
	"encoding/json"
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
	return r.do(ctx, http.MethodPut, "/v1/box/"+kind+"/"+name, proof, data, header, nil, maxAnswer)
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
	body := map[string]any{"connector": connector, "names": names, "proof": proof}
	data, err := json.Marshal(body)
	if err != nil {
		return nil, err
	}
	err = r.do(ctx, http.MethodPost, "/v1/box/index", proof, data, http.Header{"Content-Type": {"application/json"}}, &reply, maxIndexAnswer)
	return reply.Missing, err
}

// Wake asks the relay for a background push to each device, MaxBatch at a time, so it
// checks its mailbox, and returns what became of each, in order: StatusSent, StatusGone,
// StatusFailed or StatusPaced. It stops at the first batch the relay refuses.
func (r *Relay) Wake(ctx context.Context, proof, connector string, devices []Device) ([]Result, error) {
	if len(devices) == 0 {
		return nil, nil
	}
	return batched(ctx, r, "/v1/wake", proof, connector, "devices", devices)
}

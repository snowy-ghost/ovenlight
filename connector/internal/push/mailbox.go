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

// MaxManifest is the most a manifest takes as JSON: the relay's cap on an m/ object, less
// room for the seal and the seq.
const MaxManifest = 1<<20 - 1<<10

// StatusPaced is a wake the relay held back: the device was woken twice in the last hour.
const StatusPaced = "paced"

// Device is one phone to wake, with the revocation it carries, if any: a sealed removed
// or off manifest, the same bytes as its m/ object, in standard base64.
type Device struct {
	To     Address `json:"to"`
	Record string  `json:"record,omitempty"`
}

// Put stores one object in the mailbox: kind is BoxBody, BoxManifest (with its seq) or
// BoxStarter (with its expiry). It returns the day's writes the relay says the purchase
// has left, or -1 when it doesn't say.
func (r *Relay) Put(ctx context.Context, proof, connector, kind, name string, data []byte, seq int64, expires time.Time) (int, error) {
	header := boxHeader("application/octet-stream", proof, connector)
	switch kind {
	case BoxManifest:
		header.Set("Ovenlight-Seq", strconv.FormatInt(seq, 10))
	case BoxStarter:
		header.Set("Ovenlight-Expires", strconv.FormatInt(expires.UnixMilli(), 10))
	}
	reply := struct {
		Writes *int `json:"writes"`
	}{}
	if err := r.do(ctx, http.MethodPut, "/v1/box/"+kind+"/"+name, proof, data, header, &reply, maxAnswer); err != nil || reply.Writes == nil {
		return -1, err
	}
	return *reply.Writes, nil
}

// boxHeader carries the proof and the connector's ID for a PUT or an index, whose body
// the relay reads only once they pass.
func boxHeader(contentType, proof, connector string) http.Header {
	return http.Header{"Content-Type": {contentType}, "Authorization": {"Bearer " + proof}, "Ovenlight-Connector": {connector}}
}

// Index sends the connector's full list of objects, as kind/name. The relay deletes this
// connector's objects the list leaves out and answers the listed ones it lacks. One for a
// round that sends only revocations says so, and the relay lets it in on the room it keeps
// for them.
func (r *Relay) Index(ctx context.Context, proof, connector string, names []string, revocation bool) ([]string, error) {
	if names == nil {
		names = []string{}
	}
	var reply struct {
		Missing []string `json:"missing"`
	}
	data, err := json.Marshal(map[string]any{"names": names})
	if err != nil {
		return nil, err
	}
	header := boxHeader("application/json", proof, connector)
	if revocation {
		header.Set("Ovenlight-Revocation", "1")
	}
	err = r.do(ctx, http.MethodPost, "/v1/box/index", proof, data, header, &reply, maxIndexAnswer)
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

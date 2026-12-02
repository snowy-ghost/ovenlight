package push

import (
	"context"
	"encoding/json"
	"io"
	"math"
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

// Device is one phone to wake, with its grant, as an Outgoing's, and the revocation it
// carries, if any: a sealed removed or off manifest, the same bytes as its m/ object, in
// standard base64.
type Device struct {
	To     Address `json:"to"`
	Grant  string  `json:"grant"`
	Record string  `json:"record,omitempty"`
}

// Put stores one object in the mailbox: kind is BoxBody, BoxManifest (with its seq) or
// BoxStarter (with its expiry, and its seq when above 0, which the relay then holds it
// to as a manifest's: with none it's never stale). It returns the day's writes the relay says the purchase
// has left, the relay's UTC day it counts them in, as days since 1970, and the purchase's
// computers that wrote that day, this one included, or -1, 0 and 0 when it doesn't say
// all three, or says fewer than 0 writes, or 2^31 writes or computers or more.
func (r *Relay) Put(ctx context.Context, proof, connector, kind, name string, data []byte, seq int64, expires time.Time) (left int, day int64, computers int, err error) {
	header := boxHeader("application/octet-stream", proof, connector)
	switch kind {
	case BoxManifest:
		header.Set("Ovenlight-Seq", strconv.FormatInt(seq, 10))
	case BoxStarter:
		header.Set("Ovenlight-Expires", strconv.FormatInt(expires.UnixMilli(), 10))
		if seq > 0 {
			header.Set("Ovenlight-Seq", strconv.FormatInt(seq, 10))
		}
	}
	reply := struct {
		Writes    *int   `json:"writes"`
		Day       *int64 `json:"day"`
		Computers int    `json:"computers"`
	}{}
	if err := r.do(ctx, http.MethodPut, "/v1/box/"+kind+"/"+name, proof, data, header, &reply, maxAnswer); err != nil || reply.Writes == nil || reply.Day == nil || reply.Computers < 1 ||
		*reply.Writes < 0 || *reply.Writes > math.MaxInt32 || reply.Computers > math.MaxInt32 {
		return -1, 0, 0, err
	}
	return *reply.Writes, *reply.Day, reply.Computers, nil
}

// Get reads one manifest or starter back as a phone does, by kind and name, with no proof:
// the relay answers only `User-Agent: Ovenlight`. It reads at most the relay's cap on such
// an object, and returns nil with no error when the relay holds none (a 404, as for a
// starter it holds back). Its answer dates nothing and sets no hold, since it goes past do.
func (r *Relay) Get(ctx context.Context, kind, name string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, requestTimeout(0)) // a small PUT's
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, r.Base+"/v1/box/"+kind+"/"+name, nil)
	if err != nil {
		return nil, bare(err)
	}
	req.Header.Set("User-Agent", "Ovenlight")
	resp, err := relayClient.Do(req)
	if err != nil {
		return nil, bare(err)
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case http.StatusOK:
		return io.ReadAll(io.LimitReader(resp.Body, maxAnswer))
	case http.StatusNotFound:
		return nil, nil
	}
	return nil, &Error{Status: resp.StatusCode}
}

// boxHeader carries the proof and the connector's ID for a PUT or an index, whose body
// the relay reads only once they pass.
func boxHeader(contentType, proof, connector string) http.Header {
	return http.Header{"Content-Type": {contentType}, "Authorization": {"Bearer " + proof}, "Ovenlight-Connector": {connector}}
}

// Index sends the connector's full list of objects, as kind/name, with seq above every
// earlier index's. The relay deletes this connector's objects the list leaves out and
// answers the listed ones it lacks, or refuses it stale, changing nothing, when it applied
// one with a seq as high.
func (r *Relay) Index(ctx context.Context, proof, connector string, names []string, seq int64) ([]string, error) {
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
	header.Set("Ovenlight-Seq", strconv.FormatInt(seq, 10))
	err = r.do(ctx, http.MethodPost, "/v1/box/index", proof, data, header, &reply, maxIndexAnswer)
	return reply.Missing, err
}

// Wake asks the relay for a background push to each device, MaxBatch at a time, so it
// checks its mailbox, and returns what became of each, in order: StatusSent, StatusGone,
// StatusNotAllowed, StatusFailed or StatusPaced. It stops at the first batch the relay refuses.
func (r *Relay) Wake(ctx context.Context, proof, connector string, devices []Device) ([]Result, error) {
	if len(devices) == 0 {
		return nil, nil
	}
	return batched(ctx, r, "/v1/wake", proof, connector, "devices", devices)
}

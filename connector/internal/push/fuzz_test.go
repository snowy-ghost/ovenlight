package push

import (
	"context"
	"encoding/json"
	"math"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

// Whatever the relay answers a PUT, Put takes a word on the day's writes only when the
// answer says all three, writes, day and computers, within what the pacing math can use:
// writes at least 0, computers at least 1 (this one), both under 2^31. Saying it back gives
// the same word.
func FuzzPutAnswer(f *testing.F) {
	for _, s := range []string{
		`{"used": 12, "quota": 1073741824, "writes": 4321, "day": 20395, "computers": 3}`,
		`{"writes": 4800, "day": 20396, "computers": 1}`,
		`{"writes": 0, "day": 20396, "computers": 10}`,
		`{"writes": 4800, "day": 20396}`,
		`{"writes": 4800, "day": 20396, "computers": 0}`,
		`{"writes": 4800, "day": 20396, "computers": 9223372036854775807}`,
		`{"writes": 9223372036854775807, "day": 20396, "computers": 1}`,
		`{"writes": 2147483647, "day": -1, "computers": 2147483647}`,
		`{"writes": -5, "day": 20396, "computers": 2}`,
		`{"writes": null, "day": 20396, "computers": 1}`,
		`{"proof": "apple:newer", "until": "2026-12-01T00:00:00Z", "writes": 5, "day": 20396, "computers": 2}`,
		`{"Writes": 5, "DAY": 20396, "computers": 2}`,
		`{"writes": 5.0, "day": 20396, "computers": 2}`,
		`{"writes": 5, "day": 20396, "computers": 2, "writes": null}`,
		`{}`, `null`, `[]`, ``,
	} {
		f.Add([]byte(s))
	}
	var answer atomic.Pointer[[]byte]
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Write(*answer.Load())
	}))
	f.Cleanup(srv.Close)
	put := func(t *testing.T, body []byte) (int, int64, int, error) {
		answer.Store(&body)
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		start := time.Now()
		left, day, computers, err := (&Relay{Base: srv.URL}).Put(ctx, "apple:jws", "conn", BoxBody, "abc", []byte("x"), 0, time.Time{})
		if d := time.Since(start); d > 5*time.Second {
			t.Errorf("Put took %s on %q", d, body)
		}
		return left, day, computers, err
	}
	f.Fuzz(func(t *testing.T, body []byte) {
		if len(body) > maxAnswer {
			return
		}
		left, day, computers, err := put(t, body)
		// What store relies on: a word only with left >= 0, and then computers the room
		// math multiplies, and left it adds 1 to, both within 2^31.
		if err != nil && (left != -1 || day != 0 || computers != 0) {
			t.Errorf("an error came with a word: %d, %d, %d, %v on %q", left, day, computers, err, body)
		}
		if left >= 0 && (left > math.MaxInt32 || computers < 1 || computers > math.MaxInt32) {
			t.Errorf("took a word past its bounds: %d, %d, %d on %q", left, day, computers, body)
		}
		if left < 0 && (left != -1 || day != 0 || computers != 0) {
			t.Errorf("no word, yet %d, %d, %d on %q", left, day, computers, body)
		}
		var said struct {
			Writes    *int   `json:"writes"`
			Day       *int64 `json:"day"`
			Computers *int   `json:"computers"`
		}
		if json.Unmarshal(body, &said) == nil && err == nil && said.Writes != nil && said.Day != nil && said.Computers != nil &&
			*said.Writes >= 0 && *said.Writes <= math.MaxInt32 && *said.Computers >= 1 && *said.Computers <= math.MaxInt32 {
			if left != *said.Writes || day != *said.Day || computers != *said.Computers {
				t.Errorf("%q said %d, %d, %d, but Put took %d, %d, %d", body, *said.Writes, *said.Day, *said.Computers, left, day, computers)
			}
		}
		if left < 0 {
			return
		}
		again, _ := json.Marshal(map[string]any{"writes": left, "day": day, "computers": computers})
		l2, d2, c2, err := put(t, again)
		if err != nil || l2 != left || d2 != day || c2 != computers {
			t.Errorf("saying %s back gave %d, %d, %d, %v", again, l2, d2, c2, err)
		}
	})
}

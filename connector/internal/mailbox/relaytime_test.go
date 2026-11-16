package mailbox

import (
	"encoding/json"
	"testing"
	"time"
)

// TestRelayTimeSavesAsTimeDid checks a ledger with relay times saves byte for byte as one
// did while they were time.Time, zero ones left out, and reads back as it was. Each golden
// is what c2158dba's code wrote for the same record.
func TestRelayTimeSavesAsTimeDid(t *testing.T) {
	east := time.FixedZone("", -5*60*60)
	for _, c := range []struct {
		rec    Record
		golden string
	}{{
		rec: Record{
			Bodies: map[string]Chunk{},
			Slots: map[string]Slot{"s/a": {App: "a", Host: "a.ts.net", Kind: KindStarter, Seq: 7,
				Sent: time.Date(2026, 11, 12, 9, 30, 0, 0, east), Owed: time.Date(2026, 11, 1, 0, 0, 0, 5, time.UTC),
				Hold: RelayDate(time.Date(2027, 1, 2, 3, 4, 5, 0, east))}},
			Writes: Writes{Left: 900, Day: 20404, For: "ab", Computers: 2, PaceAt: RelayDate(time.Date(2026, 11, 12, 14, 45, 0, 123456789, time.UTC)),
				PaceLeft: 910, OwnerAt: RelayDate(time.Date(2026, 11, 12, 14, 30, 0, 0, time.UTC)), PaceRefused: 3},
			Rebuilding: &Rebuild{Until: time.Date(2026, 11, 13, 1, 2, 3, 400000000, east), Slots: map[string]bool{}, Bodies: map[string]bool{}},
		},
		golden: `{"bodies":{},"slots":{"s/a":{"app":"a","host":"a.ts.net","kind":"starter","seq":7,"sent":"2026-11-12T09:30:00-05:00","owed":"2026-11-01T00:00:00.000000005Z","hold":"2027-01-02T03:04:05-05:00"}},"writes":{"left":900,"day":20404,"for":"ab","computers":2,"paceAt":"2026-11-12T14:45:00.123456789Z","paceLeft":910,"ownerAt":"2026-11-12T14:30:00Z","paceRefused":3},"rebuilding":{"until":"2026-11-13T01:02:03.4-05:00","slots":{},"bodies":{}}}`,
	}, {
		rec:    Record{Slots: map[string]Slot{"m/b": {App: "b", Kind: KindCopy, Seq: 1}}},
		golden: `{"bodies":null,"slots":{"m/b":{"app":"b","host":"","kind":"copy","seq":1}}}`,
	}} {
		data, err := json.Marshal(c.rec)
		if err != nil {
			t.Fatal(err)
		}
		if string(data) != c.golden {
			t.Errorf("saved as\n%s\nwant\n%s", data, c.golden)
		}
		var back Record
		if err := json.Unmarshal([]byte(c.golden), &back); err != nil {
			t.Fatal(err)
		}
		w, want := back.Writes, c.rec.Writes
		if !w.PaceAt.Equal(want.PaceAt) || !w.OwnerAt.Equal(want.OwnerAt) || !w.GuestAt.Equal(want.GuestAt) {
			t.Errorf("writes read back as %+v, want %+v", w, want)
		}
		for key, slot := range c.rec.Slots {
			if got := back.Slots[key].Hold; !got.Equal(slot.Hold) {
				t.Errorf("%s's hold read back as %v, want %v", key, got, slot.Hold)
			}
		}
		if again, _ := json.Marshal(back); string(again) != c.golden {
			t.Errorf("read and saved again as\n%s\nwant\n%s", again, c.golden)
		}
	}
}

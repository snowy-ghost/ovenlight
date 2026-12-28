package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"runtime"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"testing/fstest"
	"time"
	_ "time/tzdata" // America/New_York and Europe/Berlin on any test machine

	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// Pilot Light's tests never ask this computer whether it sleeps with its lid: a test that
// cares says.
func init() { lidCheck = func() (bool, error) { return false, nil } }

// setAlerts turns the sleep alert on or off, as the owner does.
func setAlerts(p *pilot, on bool) error {
	return p.setAlertSettings(alertSettings{setOn: true, on: &on})
}

func zone(t *testing.T, name string) *time.Location {
	t.Helper()
	loc, err := time.LoadLocation(name)
	if err != nil {
		t.Fatal(err)
	}
	return loc
}

// The sleep alert is on by default, and off on a computer with a battery that sleeps when
// its lid closes, asked again at most hourly. The owner's setting outranks the default,
// and null goes back to it.
func TestSleepAlertDefaultByBatteryAndLid(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	var laptop atomic.Bool
	var checks atomic.Int32
	laptop.Store(true)
	d.pilot.lid.check = func() (bool, error) { checks.Add(1); return laptop.Load(), nil }
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	beats := func() int { return len(relay.calls("/v1/heartbeat")) }

	if v := d.pilot.view(); v.Alerts || !v.AlertsDefault {
		t.Fatalf("a laptop's view: alerts %v, default %v", v.Alerts, v.AlertsDefault)
	}
	d.heartbeat()
	if beats() != 0 {
		t.Fatal("a laptop checked in by default")
	}
	on := true
	d.pilot.setAlertSettings(alertSettings{setOn: true, on: &on})
	d.heartbeat()
	if v := d.pilot.view(); beats() != 1 || !v.Alerts || v.AlertsDefault {
		t.Fatalf("turned on: %d check-ins, alerts %v, default %v", beats(), v.Alerts, v.AlertsDefault)
	}
	d.pilot.setAlertSettings(alertSettings{setOn: true})
	clock.add(time.Minute)
	d.heartbeat()
	if v := d.pilot.view(); beats() != 2 || d.pilot.st.Watched != "" || v.Alerts || !v.AlertsDefault {
		t.Fatalf("back to the default: %d check-ins, watched %q, alerts %v", beats(), d.pilot.st.Watched, v.Alerts)
	}

	// Set up as a server since (disablesleep), the laptop's alert comes on within the hour,
	// past the one more empty check-in that follows the watch's end.
	laptop.Store(false)
	for clock.now().Before(wireT0.Add(time.Hour - time.Minute)) {
		clock.add(time.Minute)
		d.heartbeat()
	}
	if beats() != 3 {
		t.Fatal("asked about the lid again within the hour")
	}
	clock.add(time.Minute)
	d.heartbeat()
	if v := d.pilot.view(); beats() != 4 || d.pilot.st.Watched == "" || !v.Alerts || !v.AlertsDefault {
		t.Fatalf("an hour on: %d check-ins, alerts %v", beats(), v.Alerts)
	}
	if n := checks.Load(); n != 2 {
		t.Errorf("asked about the lid %d times in an hour, not 2", n)
	}
}

func TestSleepsWithLidChecks(t *testing.T) {
	// A Mac's: an internal battery, not a UPS's. TestSleepCheck covers disablesleep.
	const laptop = "Now drawing from 'AC Power'\n -InternalBattery-0 (id=4653155)\t100%; charged; 0:00 remaining present: true\n"
	const ups = "Now drawing from 'AC Power'\n -CP1500PFCLCD (id=1234)\t100%; AC attached; not charging present: true\n"
	for batt, want := range map[string]bool{laptop: true, "Now drawing from 'AC Power'\n": false, ups: false} {
		if internalBattery(batt) != want {
			t.Errorf("%q: %v", batt, !want)
		}
	}

	for _, c := range []struct {
		name string
		fs   fstest.MapFS
		want bool
	}{
		{"a laptop", fstest.MapFS{"AC/type": {Data: []byte("Mains\n")}, "BAT0/type": {Data: []byte("Battery\n")}}, true},
		{"a laptop's battery with a scope", fstest.MapFS{"BAT1/type": {Data: []byte("Battery\n")}, "BAT1/scope": {Data: []byte("System\n")}}, true},
		{"a desktop with a wireless mouse", fstest.MapFS{"AC/type": {Data: []byte("Mains\n")},
			"hidpp_battery_0/type": {Data: []byte("Battery\n")}, "hidpp_battery_0/scope": {Data: []byte("Device\n")}}, false},
		{"a server", fstest.MapFS{}, false},
	} {
		if got, err := linuxBattery(c.fs); got != c.want || err != nil {
			t.Errorf("%s: %v", c.name, got)
		}
	}

	awake := []byte("[Sleep]\nAllowSuspend=no\nAllowHibernation=no\n")
	masked := &fstest.MapFile{Data: []byte("/dev/null"), Mode: fs.ModeSymlink}
	for _, c := range []struct {
		name string
		fs   fstest.MapFS
		want bool
	}{
		{"systemd's defaults", fstest.MapFS{}, true},
		{"always-on.md's setting", fstest.MapFS{"etc/systemd/sleep.conf.d/stay-awake.conf": {Data: awake}}, false},
		{"in the main file", fstest.MapFS{"etc/systemd/sleep.conf": {Data: []byte("# comment\n[Sleep]\n AllowSuspend = 0 \n")}}, false},
		{"outside [Sleep]", fstest.MapFS{"etc/systemd/sleep.conf": {Data: []byte("[Other]\nAllowSuspend=no\n")}}, true},
		{"a drop-in after the main file", fstest.MapFS{"etc/systemd/sleep.conf": {Data: awake},
			"usr/lib/systemd/sleep.conf.d/10-vendor.conf": {Data: []byte("[Sleep]\nAllowSuspend=yes\n")}}, true},
		{"drop-ins in filename order across directories", fstest.MapFS{"etc/systemd/sleep.conf.d/50-awake.conf": {Data: awake},
			"usr/lib/systemd/sleep.conf.d/60-vendor.conf": {Data: []byte("[Sleep]\nAllowSuspend=true\n")}}, true},
		{"a later drop-in's no", fstest.MapFS{"etc/systemd/sleep.conf.d/50-vendor.conf": {Data: []byte("[Sleep]\nAllowSuspend=yes\n")},
			"run/systemd/sleep.conf.d/60-awake.conf": {Data: awake}}, false},
		{"/etc's drop-in in place of /usr/lib's of the same name", fstest.MapFS{"etc/systemd/sleep.conf.d/stay-awake.conf": {Data: []byte("")},
			"usr/lib/systemd/sleep.conf.d/stay-awake.conf": {Data: awake}}, true},
		{"/etc's main file in place of /usr/lib's", fstest.MapFS{"etc/systemd/sleep.conf": {Data: []byte("[Sleep]\n")},
			"usr/lib/systemd/sleep.conf": {Data: awake}}, true},
		{"/usr/lib's main file", fstest.MapFS{"usr/lib/systemd/sleep.conf": {Data: awake}}, false},
		{"a value systemd ignores", fstest.MapFS{"etc/systemd/sleep.conf.d/a.conf": {Data: awake},
			"etc/systemd/sleep.conf.d/b.conf": {Data: []byte("[Sleep]\nAllowSuspend=maybe\n")}}, false},
		{"not a .conf", fstest.MapFS{"etc/systemd/sleep.conf.d/stay-awake.conf.bak": {Data: awake}}, true},
		{"suspend.target masked", fstest.MapFS{"etc/systemd/system/suspend.target": masked}, false},
		{"sleep.target masked for now", fstest.MapFS{"run/systemd/system/sleep.target": masked}, false},
		{"a suspend.target of its own", fstest.MapFS{"etc/systemd/system/suspend.target": {Data: []byte("[Unit]\n")}}, true},
		{"logind ignoring the lid", fstest.MapFS{"etc/systemd/logind.conf.d/lid.conf": {Data: []byte("[Login]\nHandleLidSwitch=ignore\n")}}, false},
		{"logind ignoring it plugged in", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitchExternalPower=ignore\n")}}, false},
		{"logind locking it", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=lock\n")}}, false},
		{"logind ignoring it but suspending plugged in", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=ignore\nHandleLidSwitchExternalPower=suspend\n")}}, true},
		{"logind hibernating plugged in", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=ignore\nHandleLidSwitchExternalPower=hibernate\n")}}, true},
		{"logind ignoring both, from the main file and a drop-in", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitchExternalPower=ignore\n")},
			"usr/lib/systemd/logind.conf.d/50-lid.conf": {Data: []byte("[Login]\nHandleLidSwitch=ignore\n")}}, false},
		{"logind's lid set back by a later drop-in", fstest.MapFS{"etc/systemd/logind.conf.d/10-lid.conf": {Data: []byte("[Login]\nHandleLidSwitch=ignore\n")},
			"usr/lib/systemd/logind.conf.d/20-vendor.conf": {Data: []byte("[Login]\nHandleLidSwitch=suspend\n")}}, true},
		{"logind hibernating at the lid, AllowSuspend=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=hibernate\n")},
			"etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowSuspend=no\n")}}, true},
		{"logind hibernating at the lid, AllowHibernation=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=hibernate\n")},
			"etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowHibernation=no\n")}}, false},
		{"logind hybrid-sleeping at the lid, AllowSuspend=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitchExternalPower=hybrid-sleep\n")},
			"etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowSuspend=no\n")}}, false},
		{"logind hybrid-sleeping at the lid, AllowHibernation=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitchExternalPower=hybrid-sleep\n")},
			"etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowHibernation=no\n")}}, false},
		{"logind hibernating at the lid, suspend.target masked", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=hibernate\n")},
			"etc/systemd/system/suspend.target": masked}, true},
		{"logind hybrid-sleeping at the lid", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitchExternalPower=hybrid-sleep\n")}}, true},
		{"logind suspending then hibernating at the lid", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=suspend-then-hibernate\n")}}, true},
		{"logind suspending then hibernating, AllowHibernation=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=suspend-then-hibernate\n")},
			"etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowHibernation=no\n")}}, false},
		{"logind suspending then hibernating, AllowSuspendThenHibernate=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=suspend-then-hibernate\n")},
			"etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowSuspendThenHibernate=no\n")}}, false},
		{"logind suspending then hibernating, AllowSuspendThenHibernate=yes over AllowSuspend=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=suspend-then-hibernate\n")},
			"etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowSuspend=no\nAllowSuspendThenHibernate=yes\n")}}, true},
		{"logind suspending then hibernating, its target masked", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=suspend-then-hibernate\n")},
			"etc/systemd/system/suspend-then-hibernate.target": masked}, false},
		{"logind suspending then hibernating, suspend.target masked", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=suspend-then-hibernate\n")},
			"etc/systemd/system/suspend.target": masked}, true},
		{"logind hybrid-sleeping, AllowHybridSleep=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitchExternalPower=hybrid-sleep\n")},
			"etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowHybridSleep=no\n")}}, false},
		{"logind hybrid-sleeping, AllowHybridSleep=yes over AllowHibernation=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitchExternalPower=hybrid-sleep\n")},
			"etc/systemd/sleep.conf.d/awake.conf": {Data: []byte("[Sleep]\nAllowHibernation=no\nAllowHybridSleep=yes\n")}}, true},
		{"logind hybrid-sleeping, its target masked", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitchExternalPower=hybrid-sleep\n")},
			"run/systemd/system/hybrid-sleep.target": masked}, false},
		{"logind sleeping at the lid", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=sleep\n")}}, true},
		{"logind sleeping, AllowSuspend=no, which hibernates", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=sleep\n")}, "etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowSuspend=no\n")}}, true},
		{"logind sleeping, AllowSuspend=no and AllowHibernation=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=sleep\n")}, "etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowSuspend=no\nAllowHibernation=no\n")}}, false},
		{"logind sleeping, suspend.target masked", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=sleep\n")}, "etc/systemd/system/suspend.target": masked}, true},
		{"logind sleeping, sleep.target masked", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=sleep\n")}, "etc/systemd/system/sleep.target": masked}, false},
		{"logind sleeping by suspend alone, AllowSuspend=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=sleep\nSleepOperation=suspend\n")}, "etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowSuspend=no\n")}}, false},
		{"logind sleeping by hibernate alone, AllowHibernation=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=sleep\nSleepOperation=hibernate\n")}, "etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowHibernation=no\n")}}, false},
		{"logind sleeping, SleepOperation= set back to its default", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=sleep\nSleepOperation=suspend\nSleepOperation=\n")}, "etc/systemd/sleep.conf": {Data: []byte("[Sleep]\nAllowSuspend=no\n")}}, true},
		{"logind powering off at the lid", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=poweroff\n")}}, true},
		{"logind powering off at the lid, suspend masked and AllowSuspend=no", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitchExternalPower=poweroff\n")},
			"etc/systemd/system/suspend.target": masked, "etc/systemd/sleep.conf.d/stay-awake.conf": {Data: awake}}, true},
		{"logind halting, ignoring it on battery", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Login]\nHandleLidSwitch=ignore\nHandleLidSwitchExternalPower=halt\n")}}, true},
		{"logind's lid outside [Login]", fstest.MapFS{"etc/systemd/logind.conf": {Data: []byte("[Sleep]\nHandleLidSwitch=ignore\n")}}, true},
	} {
		if got, err := linuxSuspends(c.fs); got != c.want || err != nil {
			t.Errorf("%s: %v %v", c.name, got, err)
		}
	}

	lid := func(ac, dc int) string {
		return "Power Scheme GUID: 381b4222-f694-41f0-9685-ff5bb260df2e  (Balanced)\n" +
			"  Subgroup GUID: 4f971e89-eebd-4455-a8de-9e59040e7347  (Power buttons and lid)\n" +
			"    Power Setting GUID: 5ca83367-6e45-459f-a27b-476b1d01c936  (Lid close action)\n" +
			"      Possible Setting Index: 000\n      Possible Setting Friendly Name: Do nothing\n" +
			"      Possible Setting Index: 001\n      Possible Setting Friendly Name: Sleep\n" +
			fmt.Sprintf("    Current AC Power Setting Index: 0x%08x\n    Current DC Power Setting Index: 0x%08x\n", ac, dc)
	}
	for _, c := range []struct {
		name, out string
		want      bool
	}{
		{"sleep", lid(1, 1), true},
		{"hibernate", lid(2, 2), true},
		{"do nothing plugged in", lid(0, 1), false},
		{"unreadable", "The system cannot find the file specified.", false},
	} {
		if got := windowsLidSleeps(c.out); got != c.want {
			t.Errorf("%s: %v", c.name, got)
		}
	}
}

func quietEnd(q quietHours, alert time.Time, within time.Duration) time.Time {
	_, end := q.window(alert, within)
	return end
}

// Quiet hours end where the alert would land, or after the first window that begins
// within a span of it: across midnight, and with a change of clocks inside them, a time
// the change skips moving forward and one it repeats being its first pass.
func TestQuietHoursEnd(t *testing.T) {
	ny, berlin := zone(t, "America/New_York"), zone(t, "Europe/Berlin")
	at := func(month time.Month, day, hour, min int) time.Time {
		return time.Date(2026, month, day, hour, min, 0, 0, ny)
	}
	utc := func(month time.Month, day, hour, min int) time.Time {
		return time.Date(2026, month, day, hour, min, 0, 0, time.UTC)
	}
	night, none := quietHours{"23:00", "07:00"}, time.Time{}
	for _, c := range []struct {
		name        string
		q           quietHours
		alert, want time.Time
	}{
		{"before midnight", night, at(10, 27, 23, 30), at(10, 28, 7, 0)},
		{"after midnight", night, at(10, 28, 3, 0), at(10, 28, 7, 0)},
		{"at its start", night, at(10, 27, 23, 0), at(10, 28, 7, 0)},
		{"at its end", night, at(10, 28, 7, 0), none},
		{"just before it", night, at(10, 27, 22, 59), none},
		{"midday", night, at(10, 28, 12, 0), none},
		{"in a daytime window", quietHours{"09:00", "17:00"}, at(10, 28, 16, 59), at(10, 28, 17, 0)},
		{"after a daytime window", quietHours{"09:00", "17:00"}, at(10, 28, 17, 30), none},

		// 8 March 2026 in New York: 2:00 EST becomes 3:00 EDT.
		{"across the spring change", night, at(3, 8, 1, 0), utc(3, 8, 11, 0)},
		{"ending in the skipped hour", quietHours{"01:00", "02:30"}, at(3, 8, 1, 45), utc(3, 8, 7, 30)},
		{"starting in the skipped hour, before 3:30", quietHours{"02:30", "06:00"}, utc(3, 8, 7, 15), none},
		{"starting in the skipped hour, after 3:30", quietHours{"02:30", "06:00"}, utc(3, 8, 7, 45), utc(3, 8, 10, 0)},
		// 1 November 2026 in New York: 2:00 EDT becomes 1:00 EST, so 1:00 to 2:00 comes twice.
		{"across the fall change", night, utc(11, 1, 6, 30), utc(11, 1, 12, 0)},
		{"ending in the repeated hour, in its first pass", quietHours{"23:00", "01:30"}, utc(11, 1, 5, 20), utc(11, 1, 5, 30)},
		{"ending in the repeated hour, in its second pass", quietHours{"23:00", "01:30"}, utc(11, 1, 6, 10), none},
		{"starting in the repeated hour", quietHours{"01:30", "06:00"}, utc(11, 1, 5, 45), utc(11, 1, 11, 0)},

		// Berlin's changes come at 1:00 UTC, east of it, where Go resolves both the other way.
		{"Berlin, ending in the skipped hour", quietHours{"01:00", "02:30"}, utc(3, 29, 0, 45).In(berlin), utc(3, 29, 1, 30)},
		{"Berlin, ending in the repeated hour, first pass", quietHours{"23:00", "02:30"}, utc(10, 25, 0, 20).In(berlin), utc(10, 25, 0, 30)},
		{"Berlin, ending in the repeated hour, second pass", quietHours{"23:00", "02:30"}, utc(10, 25, 1, 40).In(berlin), none},
	} {
		alert := c.alert
		if alert.Location() == time.UTC {
			alert = alert.In(ny)
		}
		if got := quietEnd(c.q, alert, 0); !got.Equal(c.want) {
			t.Errorf("%s: %v, want %v", c.name, got.UTC(), c.want.UTC())
		}
	}
	// Within an hour of the alert, as a late one may land.
	for _, c := range []struct {
		name        string
		q           quietHours
		alert, want time.Time
	}{
		{"one that begins within", night, at(10, 27, 22, 30), at(10, 28, 7, 0)},
		{"a short one that begins and ends within", quietHours{"22:40", "22:50"}, at(10, 27, 22, 30), at(10, 27, 22, 50)},
		{"one that begins within, after midnight", quietHours{"00:10", "06:00"}, at(10, 27, 23, 30), at(10, 28, 6, 0)},
		{"one that begins past within", night, at(10, 27, 21, 30), none},
		// The change to summer time skips 02:00, so last night's window ends at 03:00 and
		// tonight's begins at 03:30, within: the alert waits for the later end.
		{"two within, across the change to summer time", quietHours{"03:30", "02:00"}, at(3, 8, 1, 50), at(3, 9, 2, 0)},
	} {
		if got := quietEnd(c.q, c.alert, time.Hour); !got.Equal(c.want) {
			t.Errorf("%s: %v, want %v", c.name, got.UTC(), c.want.UTC())
		}
	}
	// The two within are one, from the first's start.
	if from, _ := (quietHours{"03:30", "02:00"}).window(at(3, 8, 1, 50), time.Hour); !from.Equal(at(3, 7, 3, 30)) {
		t.Errorf("two within start at %v", from)
	}
}

// The last check-in before a restart carries an until of its own, no quiet hours' end, so
// its alert says none.
func TestARestartsAlertNamesNoQuietHours(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	d.pilot.loc = zone(t, "America/New_York")
	clock.t = time.Date(2026, 10, 27, 12, 0, 0, 0, d.pilot.loc)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	if err := d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: &quietHours{"12:12", "12:14"}}); err != nil {
		t.Fatal(err)
	}
	d.heartbeat()
	clock.add(heartbeatEvery)
	d.endHeartbeat()
	beats := relay.calls("/v1/heartbeat")
	var msg push.DownMessage
	openMessage(t, phone, beats[len(beats)-1].Body["down"].([]any)[0].(map[string]any)["sealed"].(string), &msg)
	if len(beats) != 2 || msg.Until != clock.now().Add(restartGrace).Unix() || msg.QuietFrom != 0 {
		t.Errorf("%d check-ins, the last from %d until %d", len(beats), msg.QuietFrom, msg.Until)
	}
}

// Quiet hours that begin after the alert would land and end before the phones would sound
// it as late as they do, however short, are its until, so one the relay sends late into
// them comes quietly.
func TestShortQuietHoursAheadAreTheAlertsUntil(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ny := zone(t, "America/New_York")
	d.pilot.loc = ny
	clock.t = time.Date(2026, 10, 27, 22, 0, 0, 0, ny)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	if err := d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: &quietHours{"22:20", "22:50"}}); err != nil {
		t.Fatal(err)
	}
	d.pilot.noteAwake()
	d.heartbeat()
	beats := relay.calls("/v1/heartbeat")
	body := beats[len(beats)-1].Body
	var msg push.DownMessage
	openMessage(t, phone, body["down"].([]any)[0].(map[string]any)["sealed"].(string), &msg)
	if end := time.Date(2026, 10, 27, 22, 50, 0, 0, ny); body["quietUntil"] != nil || msg.Until != end.Unix() {
		t.Errorf("quietUntil %v, until %d, want none and %d", body["quietUntil"], msg.Until, end.Unix())
	}
}

// While the alert would land in quiet hours, two check-ins and a minute on, the check-in
// sends their end and the alert carries it, with the computer's key, which also goes to
// the relay as the alert's collapse key. A computer that sleeps through them and wakes 5
// minutes after checks in at once, inside the relay's wait, with no wakeQuiet.
func TestQuietHoursHoldTheAlert(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ny := zone(t, "America/New_York")
	d.pilot.loc = ny
	clock.t = time.Date(2026, 10, 27, 22, 0, 0, 0, ny)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	start, end := time.Date(2026, 10, 27, 23, 0, 0, 0, ny), time.Date(2026, 10, 28, 7, 0, 0, 0, ny)
	if err := d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: &quietHours{"23:00", "07:00"}}); err != nil {
		t.Fatal(err)
	}
	beat := func() (map[string]any, push.DownMessage) {
		t.Helper()
		d.pilot.noteAwake()
		d.heartbeat()
		beats := relay.calls("/v1/heartbeat")
		body := beats[len(beats)-1].Body
		out := body["down"].([]any)[0].(map[string]any)
		var msg push.DownMessage
		openMessage(t, phone, out["sealed"].(string), &msg)
		if key := d.pilot.st.AlertKey; len(key) != 22 || msg.Key != key || out["collapse"] != key {
			t.Fatalf("the alert's key %q, collapse %v, kept %q", msg.Key, out["collapse"], key)
		}
		return body, msg
	}

	// 22:00: the alert would land at 22:11, and sound until 22:53, all before them.
	if body, msg := beat(); body["quietUntil"] != nil || msg.Until != 0 || msg.QuietFrom != 0 {
		t.Fatalf("quiet hours sent for an alert outside them: %v, from %d until %d", body["quietUntil"], msg.QuietFrom, msg.Until)
	}
	// 22:45: it would land at 22:56, so the relay doesn't hold it, but sent late it may
	// land in them, so it comes quietly, and says since when it should.
	for range 8 {
		clock.add(heartbeatEvery)
		beat()
	}
	clock.add(heartbeatEvery)
	if body, msg := beat(); body["quietUntil"] != nil || msg.Until != end.Unix() || msg.QuietFrom != start.Unix() {
		t.Fatalf("at 22:45: quietUntil %v, from %d until %d, want none, %d and %d", body["quietUntil"], msg.QuietFrom, msg.Until, start.Unix(), end.Unix())
	}
	clock.add(heartbeatEvery)
	if body, msg := beat(); body["quietUntil"] != float64(end.Unix()) || msg.Until != end.Unix() || msg.QuietFrom != start.Unix() {
		t.Fatalf("at 22:50: quietUntil %v, from %d until %d, want %d and %d", body["quietUntil"], msg.QuietFrom, msg.Until, start.Unix(), end.Unix())
	}

	clock.add(end.Add(5 * time.Minute).Sub(clock.now())) // asleep through them
	d.pilot.noteAwake()
	d.heartbeat()
	if n := len(relay.calls("/v1/heartbeat")); n != 12 {
		t.Fatalf("no check-in on waking 5 minutes after quiet hours, before the relay's alert at 7:11: %d", n)
	}
}

// The relay's hold outlives the process that set it: a connector that stops in quiet
// hours, restarts, and sleeps before its first check-in wakes 5 minutes after they end
// and checks in at once, inside the relay's wait, as it would have without the restart.
func TestRestartKeepsTheRelaysHold(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ny := zone(t, "America/New_York")
	d.pilot.loc = ny
	clock.t = time.Date(2026, 10, 27, 22, 50, 0, 0, ny)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	if err := d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: &quietHours{"23:00", "07:00"}}); err != nil {
		t.Fatal(err)
	}
	d.pilot.noteAwake()
	d.heartbeat()
	clock.add(2 * time.Hour)
	d.pilot.noteAwake()
	d.heartbeat()
	d.endHeartbeat()
	beats := relay.calls("/v1/heartbeat")
	if end := time.Date(2026, 10, 28, 7, 0, 0, 0, ny); len(beats) != 3 || beats[2].Body["quietUntil"] != float64(end.Unix()) {
		t.Fatalf("before the restart: %d check-ins", len(beats))
	}

	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now, again.wake.boot, again.loc = relay.URL, clock.now, clock.sinceBoot, ny
	d.pilot = again
	clock.add(20 * time.Second) // inside the relay's minute
	d.pilot.noteAwake()
	d.heartbeat()
	clock.add(time.Date(2026, 10, 28, 7, 5, 0, 0, ny).Sub(clock.now())) // asleep
	for range 2 {
		clock.add(30 * time.Second)
		d.pilot.noteAwake()
		d.heartbeat()
	}
	if n := len(relay.calls("/v1/heartbeat")); n != 4 {
		t.Fatalf("no check-in in the minute after waking at 7:05, before the relay's alert at 7:11: %d check-ins", n-3)
	}
}

// After the relay delivers the sleep alert, the check-ins it takes answer alertedAt, and
// the connector sends the owner's phones one all-clear for it, with the alert's key as
// its collapse key: none for the relay's repeat or after a restart. A phone it failed for
// that may pass gets it again, 5 minutes on and doubling, for a day. The alert turned off
// still sends what's owed, and what the check-in that ends its watch owes.
func TestAllClear(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ctx := context.Background()
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	register(d.nodes["coach"], samDevAfterClaim(t, d), newDevice(t, "b2").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	alerted := func(at int64) {
		relay.mu.Lock()
		relay.alertedAt = at
		relay.mu.Unlock()
	}
	sends := func() []relayCall { return relay.calls("/v1/send") }
	step := func(d2 time.Duration) {
		clock.add(d2)
		d.heartbeat()
		d.allClear(ctx)
	}

	step(0)
	if len(sends()) != 0 {
		t.Fatal("an all-clear before any alert")
	}
	at := wireT0.Unix() + 660 // two check-ins and a minute on, while the computer slept
	alerted(at)
	step(15 * time.Minute)
	if len(sends()) != 1 {
		t.Fatalf("all-clears after the relay's alertedAt: %d", len(sends()))
	}
	msgs := sends()[0].Body["messages"].([]any)
	if len(msgs) != 1 || tokenOf(msgs[0]) != phone.token || msgs[0].(map[string]any)["collapse"] != d.pilot.st.AlertKey || d.pilot.st.AlertKey == "" {
		t.Fatalf("the all-clear went to %v", msgs)
	}
	var up push.UpMessage
	openMessage(t, phone, msgs[0].(map[string]any)["sealed"].(string), &up)
	if up.V != 1 || up.Kind != "up" || up.Computer != computerName() || up.Key != d.pilot.st.AlertKey || up.ID == "" || up.At != clock.now().Unix() {
		t.Fatalf("the all-clear = %+v", up)
	}
	step(heartbeatEvery)
	again, err := openPilot(d.stateDir)
	if err != nil || len(sends()) != 1 || again.st.AlertedAt != at {
		t.Fatalf("after the relay's repeat: %d all-clears, kept %d (%v)", len(sends()), again.st.AlertedAt, err)
	}

	// A failure that may pass goes again 5 minutes on, then 10, with the same message.
	alerted(at + 3600)
	relay.setResult(phone.token, push.Result{Status: push.StatusFailed, Passing: true})
	step(heartbeatEvery)
	var tries []int
	for _, wait := range []time.Duration{0, 4 * time.Minute, time.Minute, 9 * time.Minute} {
		clock.add(wait)
		d.allClear(ctx)
		tries = append(tries, len(sends()))
	}
	relay.setResult(phone.token, push.Result{Status: push.StatusSent})
	for range 60 {
		clock.add(time.Minute)
		d.allClear(ctx)
	}
	if want := []int{2, 2, 3, 3}; fmt.Sprint(tries) != fmt.Sprint(want) || len(sends()) != 4 {
		t.Fatalf("tries %v then %d, want %v then 4", tries, len(sends()), want)
	}
	if first, last := sends()[1].Body["messages"].([]any)[0], sends()[3].Body["messages"].([]any)[0]; first.(map[string]any)["collapse"] != last.(map[string]any)["collapse"] {
		t.Fatal("a retry changed its collapse key")
	}

	// Failing all day, it's tried at 0, 5, 15, 35, 75, 155, 315, 635, 1275 and, the last
	// try inside its day, 1435 minutes.
	alerted(at + 7200)
	relay.setResult(phone.token, push.Result{Status: push.StatusFailed, Passing: true})
	step(heartbeatEvery)
	before := len(sends()) - 1
	for range 2 * 24 * 60 {
		clock.add(time.Minute)
		d.allClear(ctx)
	}
	if n := len(sends()) - before; n != 10 {
		t.Fatalf("tries in two days of failures: %d, not 10", n)
	}

	// The alert turned off still sends the all-clear owed, as the alert it follows went,
	// or the newer one the check-in ending its watch owes. Once it's back on, the
	// check-ins echo that, so the relay answers it no more.
	alerted(at + 10800)
	step(heartbeatEvery)
	n := len(sends())
	setAlerts(d.pilot, false)
	relay.setResult(phone.token, push.Result{Status: push.StatusSent})
	alerted(at + 14400)
	step(time.Minute)
	if beats := relay.calls("/v1/heartbeat"); len(beats[len(beats)-1].Body["down"].([]any)) != 0 {
		t.Fatal("no stop")
	}
	for range 30 {
		clock.add(time.Minute)
		d.allClear(ctx)
	}
	if len(sends()) != n+1 {
		t.Fatalf("all-clears with the alert off: %d, not 1", len(sends())-n)
	}
	setAlerts(d.pilot, true)
	for range 3 {
		step(time.Minute)
	}
	if len(sends()) != n+1 {
		t.Fatalf("all-clears once the alert is back on: %d", len(sends())-n-1)
	}
	alerted(at + 18000)
	setAlerts(d.pilot, false)
	step(time.Minute)
	if len(sends()) != n+2 {
		t.Fatalf("all-clears for the next alert, its watch ended: %d, not 1", len(sends())-n-1)
	}
}

// alertTest is a daemon for the all-clear's tests, with one phone and the purchase, and
// awake, which runs the heartbeat loop and the all-clear for span, a tick each 30 seconds.
func alertTest(t *testing.T) (d *daemon, relay *fakeRelay, clock *testClock, phone device, awake func(span time.Duration)) {
	d, relay, clock = pilotDaemon(t)
	phone = newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	awake = func(span time.Duration) {
		for end := clock.now().Add(span); clock.now().Before(end); {
			clock.add(30 * time.Second)
			d.pilot.noteAwake()
			d.heartbeat()
			d.allClear(context.Background())
		}
	}
	return d, relay, clock, phone, awake
}

// alertRelay sets what the relay holds of the alert and the answers it loses.
func alertRelay(relay *fakeRelay, alertedAt int64, lost int) {
	relay.mu.Lock()
	defer relay.mu.Unlock()
	relay.alertedAt, relay.lostAnswers = alertedAt, lost
}

// A relay that refuses the all-clear's send can be at fault itself, as a bad version or
// one rolled back is, so the all-clear stays owed, and goes again 5 minutes on.
func TestAllClearThroughARefusal(t *testing.T) {
	for _, refusal := range []*push.Error{{Status: http.StatusBadRequest, Code: "bad_request"}, {Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed}} {
		t.Run(refusal.Code, func(t *testing.T) {
			d, relay, _, phone, awake := alertTest(t)
			awake(time.Minute)
			refused := false
			relay.mu.Lock()
			relay.refuseFor = func(path string) *push.Error {
				if path != "/v1/send" || refused {
					return nil
				}
				refused = true
				return refusal
			}
			relay.mu.Unlock()
			alertRelay(relay, wireT0.Unix()+660, 0)
			awake(5 * time.Minute)
			if sends := relay.calls("/v1/send"); len(sends) != 1 || d.pilot.st.AllClear == nil {
				t.Fatalf("refused: /v1/send calls %d, owed %v", len(sends), d.pilot.st.AllClear)
			}
			awake(6 * time.Minute)
			sends := relay.calls("/v1/send")
			if len(sends) != 2 || d.pilot.st.AllClear != nil || tokenOf(sends[1].Body["messages"].([]any)[0]) != phone.token {
				t.Fatalf("after the refusal: /v1/send calls %d, owed %v", len(sends), d.pilot.st.AllClear)
			}
		})
	}
}

// A send the relay refuses with a Retry-After goes again once it ends, not 5 minutes on,
// and once it has gone nothing stays owed. In all but the first case the sends before the
// 429 fail in a way that may pass, so it answers a later try: the one 5 minutes on, where
// a day's Retry-After ends past the all-clear's day and leaves it no try, or the day's
// last, 5 minutes before the day ends, where a minute's Retry-After ends inside the day
// and still leaves it one.
func TestAllClearWaitsOutTheRelaysRetryAfter(t *testing.T) {
	for _, c := range []struct {
		name    string
		limited int           // the send the relay answers 429, from 1
		after   time.Duration // its Retry-After
		again   int           // the sends once it ends
	}{{"3 hours", 1, 3 * time.Hour, 1}, {"past its day", 2, 24 * time.Hour, 0}, {"into its last 5 minutes", 10, time.Minute, 1}} {
		t.Run(c.name, func(t *testing.T) {
			d, relay, clock, phone, awake := alertTest(t)
			awake(time.Minute)
			if c.limited > 1 {
				relay.setResult(phone.token, push.Result{Status: push.StatusFailed, Passing: true})
			}
			sent := 0
			var limitedAt time.Time
			relay.mu.Lock()
			relay.refuseFor = func(path string) *push.Error {
				if path != "/v1/send" {
					return nil
				}
				if sent++; sent != c.limited {
					return nil
				}
				limitedAt = clock.now()
				return &push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited, RetryAfter: c.after}
			}
			relay.mu.Unlock()
			alertRelay(relay, wireT0.Unix()+660, 0)
			awake(6 * time.Minute)
			sends := func() int { return len(relay.calls("/v1/send")) }
			for i := 0; sends() < c.limited && i < 24*60; i++ {
				clock.add(time.Minute)
				d.allClear(t.Context())
			}
			if sends() != c.limited || d.pilot.st.AllClear == nil {
				t.Fatalf("before the 429: /v1/send calls %d, owed %v", sends(), d.pilot.st.AllClear)
			}
			relay.setResult(phone.token, push.Result{Status: push.StatusSent})
			relay.mu.Lock()
			end := limitedAt.Add(c.after)
			relay.mu.Unlock()
			for clock.now().Before(end.Add(-time.Minute)) {
				clock.add(time.Minute)
				d.allClear(t.Context())
			}
			clock.add(end.Sub(clock.now()) - time.Nanosecond)
			d.allClear(t.Context())
			if sends() != c.limited {
				t.Fatalf("a nanosecond before the Retry-After ends: /v1/send calls %d", sends())
			}
			clock.add(time.Nanosecond)
			d.allClear(t.Context())
			if sends() != c.limited+c.again {
				t.Fatalf("as the Retry-After ends: /v1/send calls %d, want %d", sends(), c.limited+c.again)
			}
			for range 2 * 60 {
				clock.add(time.Minute)
				d.allClear(t.Context())
			}
			if sends() != c.limited+c.again || d.pilot.st.AllClear != nil {
				t.Fatalf("after the Retry-After: /v1/send calls %d, want %d, owed %v", sends(), c.limited+c.again, d.pilot.st.AllClear)
			}
		})
	}
}

// The all-clear's retry wait runs on the wall clock: allClear strips the monotonic reading
// from the time it reads, so the next try it sets carries none. This test's clock carries a
// monotonic reading that moves with its wall clock, so it can't make the two drift as a
// sleep does: it checks only that the reading is stripped.
func TestAllClearRetryWaitIsOnTheWallClock(t *testing.T) {
	d, relay, clock, phone, awake := alertTest(t)
	start := time.Now()
	d.pilot.now = func() time.Time { return start.Add(clock.now().Sub(start.Round(0))) }
	awake(time.Minute)
	relay.setResult(phone.token, push.Result{Status: push.StatusFailed, Passing: true})
	alertRelay(relay, wireT0.Unix()+660, 0)
	awake(6 * time.Minute)
	d.pilot.mu.Lock()
	next := d.pilot.upNext
	d.pilot.mu.Unlock()
	if next.IsZero() || next != next.Round(0) { // == sees the monotonic reading, which Round(0) strips
		t.Fatalf("the all-clear's next try %v, want one set and with no monotonic reading", next)
	}
}

// The relay answers alertedAt until a check-in echoes it, so answers lost on the way back
// lose no all-clear: the first that comes owes it, saved before the next echoes it, and
// it goes once.
func TestAllClearAfterLostAnswers(t *testing.T) {
	d, relay, _, _, awake := alertTest(t)
	awake(time.Minute)
	at := wireT0.Unix() + 660
	alertRelay(relay, at, 2)
	awake(6 * time.Minute) // the next check-in and its retry a minute on lose their answers
	if n, owed := len(relay.calls("/v1/heartbeat")), d.pilot.st.AllClear; n != 3 || owed != nil {
		t.Fatalf("with the answers lost: %d check-ins, owed %v", n, owed)
	}
	awake(10 * time.Minute)
	beats := relay.calls("/v1/heartbeat")
	echoed := 0
	for _, b := range beats {
		if b.Body["alertedAt"] == float64(at) {
			echoed++
		}
	}
	relay.mu.Lock()
	left := relay.alertedAt
	relay.mu.Unlock()
	if len(relay.calls("/v1/send")) != 1 || d.pilot.st.AllClear != nil || d.pilot.st.AlertedAt != at || echoed == 0 || left != 0 {
		t.Fatalf("all-clears %d, owed %v, kept %d, echoed by %d check-ins, the relay still holding %d", len(relay.calls("/v1/send")), d.pilot.st.AllClear, d.pilot.st.AlertedAt, echoed, left)
	}
}

// A connector that stops with the alert off ends the watch with the relay's stop, which
// answers alertedAt as a check-in does: the all-clear it owes is saved, and the next start
// sends it.
func TestAllClearAfterAStopWithTheAlertOff(t *testing.T) {
	d, relay, clock, _, awake := alertTest(t)
	awake(time.Minute)
	at := wireT0.Unix() + 660
	alertRelay(relay, at, 0)
	if err := setAlerts(d.pilot, false); err != nil {
		t.Fatal(err)
	}
	d.endHeartbeat()
	if stops := relay.calls("/v1/heartbeat/stop"); len(stops) != 1 || d.pilot.st.Watched != "" {
		t.Fatalf("stops %d, watched %v", len(stops), d.pilot.st.Watched != "")
	}
	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now, again.wake.boot = relay.URL, clock.now, clock.sinceBoot
	d.pilot = again
	awake(time.Minute)
	if sends := relay.calls("/v1/send"); len(sends) != 1 || again.st.AlertedAt != at {
		t.Fatalf("all-clears after the stop and a start: %d, kept %d", len(sends), again.st.AlertedAt)
	}
}

// A check-in whose answer is lost may have armed the relay's watch where none was: the
// alert turned off then, or by a start after the process ended, ends that watch.
func TestAlertOffAfterALostAnswer(t *testing.T) {
	for _, restart := range []bool{false, true} {
		t.Run(fmt.Sprint("restart ", restart), func(t *testing.T) {
			d, relay, clock, _, awake := alertTest(t)
			alertRelay(relay, 0, 1)
			awake(30 * time.Second)
			if n := len(relay.calls("/v1/heartbeat")); n != 1 || d.pilot.st.Watched != "" {
				t.Fatalf("check-ins %d, watched %v", n, d.pilot.st.Watched != "")
			}
			if restart {
				again, err := openPilot(d.stateDir)
				if err != nil {
					t.Fatal(err)
				}
				again.relay.Base, again.now, again.wake.boot = relay.URL, clock.now, clock.sinceBoot
				d.pilot = again
			}
			if err := setAlerts(d.pilot, false); err != nil {
				t.Fatal(err)
			}
			awake(2 * time.Minute)
			beats := relay.calls("/v1/heartbeat")
			if last := beats[len(beats)-1]; len(beats) != 2 || len(last.Body["down"].([]any)) != 0 {
				t.Fatalf("no check-in ended the watch the lost answer may have armed: %d check-ins", len(beats))
			}
		})
	}
}

// A check-in whose answer is lost may have armed the relay's watch from when it went, so
// a wake after the last taken check-in's alarm but before that one's checks in at once.
func TestWakeAfterALostAnswer(t *testing.T) {
	d, relay, clock, _, awake := alertTest(t)
	awake(time.Minute)
	alertRelay(relay, 0, 1)
	for len(relay.calls("/v1/heartbeat")) < 2 {
		awake(30 * time.Second)
	}
	clock.add(8 * time.Minute) // asleep past the taken check-in's alarm
	awake(30 * time.Second)
	if n := len(relay.calls("/v1/heartbeat")); n != 3 || d.pilot.st.Watched == "" {
		t.Fatalf("no check-in on waking before the alarm the lost answer's check-in set: %d check-ins", n-2)
	}
}

// A relay whose Date runs ahead has the computer's alert news on the phones at most
// relayAhead longer than an honest one: its until, the end of quiet hours, is at most that
// past the longest quiet hours after the alert would land.
func TestALyingDateBoundsTheAlert(t *testing.T) {
	d, relay, clock, phone, awake := alertTest(t)
	relay.mu.Lock()
	relay.date = func() time.Time { return clock.now().Add(240 * time.Hour) }
	relay.mu.Unlock()
	d.pilot.loc = time.UTC
	from := clock.now().Add(24 * time.Hour).UTC()
	quiet := &quietHours{From: fmt.Sprintf("%02d:00", from.Hour()), To: fmt.Sprintf("%02d:00", (from.Hour()+23)%24)}
	if err := d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: quiet}); err != nil {
		t.Fatal(err)
	}
	awake(6 * time.Minute)
	beats := relay.calls("/v1/heartbeat")
	var msg push.DownMessage
	openMessage(t, phone, beats[len(beats)-1].Body["down"].([]any)[0].(map[string]any)["sealed"].(string), &msg)
	ahead := time.Unix(max(msg.At, msg.Until), 0).Sub(clock.now())
	if len(beats) < 2 || ahead <= relayAhead || ahead > relayAhead+maxQuiet+2*heartbeatEvery+time.Minute {
		t.Fatalf("the alert's news starts %v after it's sealed", ahead)
	}
}

// The phones order a computer's alert and all-clear by their times, so stamps go on from
// the last one kept where the computer's clock was set back, as after a power cut on a
// computer with no clock of its own, and a later alert outranks that all-clear.
func TestAllClearNewerThanItsAlertAfterAClockSetBack(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	down := func() push.DownMessage {
		t.Helper()
		d.heartbeat()
		beats := relay.calls("/v1/heartbeat")
		var msg push.DownMessage
		openMessage(t, phone, beats[len(beats)-1].Body["down"].([]any)[0].(map[string]any)["sealed"].(string), &msg)
		return msg
	}

	first := down()
	relay.mu.Lock()
	relay.alertedAt = first.At + 660
	relay.mu.Unlock()
	clock.add(time.Hour)
	clock.step(-90 * time.Minute) // the power back, the clock 30 minutes behind the alert
	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now, again.wake.boot = relay.URL, clock.now, clock.sinceBoot
	d.pilot = again
	// The restart's first check-in goes before any answer dates the relay's clock.
	if restarted := down(); restarted.At <= first.At {
		t.Fatalf("the alert after the restart at %d isn't newer than the one before it, %d", restarted.At, first.At)
	}
	d.allClear(context.Background())
	sends := relay.calls("/v1/send")
	if len(sends) != 1 {
		t.Fatalf("all-clears: %d", len(sends))
	}
	var up push.UpMessage
	openMessage(t, phone, sends[0].Body["messages"].([]any)[0].(map[string]any)["sealed"].(string), &up)
	if up.At <= first.At {
		t.Fatalf("the all-clear's at %d isn't newer than its alert's, %d", up.At, first.At)
	}
	clock.add(heartbeatEvery) // the clock still behind
	if next := down(); next.At <= up.At {
		t.Fatalf("the next alert's at %d isn't newer than the all-clear's, %d", next.At, up.At)
	}
}

// With the computer's clock behind the relay's, the alert a check-in leaves with the relay,
// which it sends if the next check-in doesn't come, is no older than the all-clear that
// check-in's answer owes, so the phones show it over the all-clear, and both are on the
// relay's time.
func TestHeldAlertNoOlderThanItsAllClearOnAClockBehind(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	relayNow := func() time.Time { return clock.now().Add(30 * time.Second) }
	relay.mu.Lock()
	relay.date = relayNow
	relay.mu.Unlock()
	d.heartbeat()
	clock.add(15 * time.Minute) // asleep, and the relay sent the alert a moment ago
	relay.mu.Lock()
	relay.alertedAt = relayNow().Unix() - 1
	relay.mu.Unlock()
	d.heartbeat()
	d.allClear(context.Background())
	beats, sends := relay.calls("/v1/heartbeat"), relay.calls("/v1/send")
	if len(beats) != 2 || len(sends) != 1 {
		t.Fatalf("%d check-ins and %d all-clears", len(beats), len(sends))
	}
	var held push.DownMessage
	var up push.UpMessage
	openMessage(t, phone, beats[1].Body["down"].([]any)[0].(map[string]any)["sealed"].(string), &held)
	openMessage(t, phone, sends[0].Body["messages"].([]any)[0].(map[string]any)["sealed"].(string), &up)
	if held.At < up.At {
		t.Fatalf("the held alert's at %d is older than the all-clear's, %d", held.At, up.At)
	}
	if held.At != relayNow().Unix() {
		t.Fatalf("the held alert's at %d isn't the relay's time, %d", held.At, relayNow().Unix())
	}
}

// An alertedAt ten years ahead, from a relay's clock gone wrong, stamps nothing: the alerts
// after it stay on the relay's time, and the honest alertedAt that follows still owes its
// all-clear.
func TestAlertedAtTenYearsAheadThenHonest(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ctx := context.Background()
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	relay.mu.Lock()
	relay.date, relay.alertedAt = clock.now, clock.now().AddDate(10, 0, 0).Unix()
	relay.mu.Unlock()
	for _, alertedAt := range []int64{0, clock.now().Unix() + 240, clock.now().Unix() + 540} {
		if alertedAt != 0 {
			relay.mu.Lock()
			relay.alertedAt = alertedAt
			relay.mu.Unlock()
		}
		d.heartbeat()
		d.allClear(ctx)
		clock.add(heartbeatEvery)
	}
	beats := relay.calls("/v1/heartbeat")
	for i, beat := range beats {
		var msg push.DownMessage
		openMessage(t, phone, beat.Body["down"].([]any)[0].(map[string]any)["sealed"].(string), &msg)
		if ahead := time.Unix(msg.At, 0).Sub(clock.now()); ahead > 24*time.Hour {
			t.Errorf("check-in %d's alert is stamped %v ahead", i, ahead)
		}
	}
	if sends := relay.calls("/v1/send"); len(beats) != 3 || len(sends) != 3 {
		t.Fatalf("%d all-clears for %d check-ins, each with its own alertedAt", len(sends), len(beats))
	}
}

// PUT /v1/pilot-light/alerts takes any of on and quiet, null for the default or none, and
// answers the view. A bad body changes nothing.
func TestPilotLightAlertSettings(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	d.pilot.loc = zone(t, "America/New_York")
	n := d.nodes["coach"]
	whoIsAs(n, ownerID)
	put := func(body string) (int, map[string]any) {
		t.Helper()
		rec := adminCall(n, "PUT", "/v1/pilot-light/alerts", body)
		var v map[string]any
		json.Unmarshal(rec.Body.Bytes(), &v)
		return rec.Code, v
	}
	shows := func(v map[string]any) string {
		return fmt.Sprintf("%v %v %v", v["alerts"], v["alertsDefault"], v["quiet"])
	}
	for _, c := range []struct{ body, want string }{
		{`{"quiet": {"from": "23:00", "to": "07:00"}}`, "true true map[from:23:00 to:07:00]"},
		{`{"on": false}`, "false false map[from:23:00 to:07:00]"},
		{`{"on": null, "quiet": {"from": "09:30", "to": "17:00"}}`, "true true map[from:09:30 to:17:00]"},
		{`{"quiet": null}`, "true true <nil>"},
		{`{"on": true}`, "true false <nil>"},
	} {
		code, v := put(c.body)
		if code != 200 || shows(v) != c.want {
			t.Fatalf("%s: %d %s, want %s", c.body, code, shows(v), c.want)
		}
	}
	if code, v := put(`{"quiet": {"from": "22:00", "to": "06:00"}}`); code != 200 || v["utcOffset"] != float64(-240) || v["computer"] != computerName() {
		t.Fatalf("the view's offset and name: %d %v %v", code, v["utcOffset"], v["computer"])
	}
	for _, bad := range []string{
		`{}`, `{"on": "yes"}`, `{"quiet": "23:00-07:00"}`, `not json`,
		`{"on": false, "quiet": {"from": "23:00", "to": "23:00"}}`,
		`{"quiet": {"from": "24:00", "to": "07:00"}}`,
		`{"quiet": {"from": "7:00", "to": "08:00"}}`,
		`{"quiet": {"from": "23:00"}}`,
		`{"quiet": {"from": "07:00", "to": "06:30"}}`, // 23 and a half hours
	} {
		if code, _ := put(bad); code != 400 {
			t.Errorf("%s: %d", bad, code)
		}
	}
	again, err := openPilot(d.stateDir)
	if err != nil || again.st.Alerts == nil || !*again.st.Alerts || *again.st.Quiet != (quietHours{"22:00", "06:00"}) {
		t.Fatalf("saved: %+v (%v)", again.st, err)
	}
	if code, _ := put(`{"quiet": {"from": "07:00", "to": "06:00"}}`); code != 200 {
		t.Errorf("23 hours: %d", code)
	}
}

func TestPilotLightCommandArgs(t *testing.T) {
	for args, want := range map[string]string{
		"":                         "",
		"alerts on":                `{"on":true}`,
		"alerts off":               `{"on":false}`,
		"alerts default":           `{"on":null}`,
		"alerts quiet 23:00-07:00": `{"quiet":{"from":"23:00","to":"07:00"}}`,
		"alerts quiet off":         `{"quiet":null}`,
		"alerts quiet":             "usage",
		"alerts quiet 23:00":       "usage",
		"alerts maybe":             "usage",
		"uninstalling":             "uninstalling",
	} {
		req, err := pilotLightRequest(strings.Fields(args))
		got := string(req.Alerts)
		if req.Cmd != "pilot-light" {
			got = req.Cmd
		}
		if err != nil {
			got = strings.Fields(err.Error())[0]
			got = strings.TrimSuffix(got, ":")
		}
		if got != want {
			t.Errorf("%q: %s, want %s", args, got, want)
		}
	}
}

// Quiet hours typed with spaces get the command's usage, not a hint about quoting a value.
func TestPilotLightQuietWithSpaces(t *testing.T) {
	if err := cmdPilotLight(strings.Fields("alerts quiet 23:00 - 07:00")); err == nil || err.Error() != pilotLightUsage {
		t.Errorf("got %v", err)
	}
}

// The e2e shortens wakeQuiet in development only, within 0 to 10 minutes.
func TestWakeQuietForDevelopment(t *testing.T) {
	for _, c := range []struct {
		dev, seconds string
		want         time.Duration
	}{
		{"", "", wakeQuiet},
		{"", "30", wakeQuiet},
		{"1", "", wakeQuiet},
		{"1", "30", 30 * time.Second},
		{"1", "0", 0},
		{"1", "-5", 0},
		{"1", "3600", 10 * time.Minute},
	} {
		t.Setenv("OVENLIGHT_DEV", c.dev)
		t.Setenv("OVENLIGHT_WAKE_QUIET_SECONDS", c.seconds)
		if got := wakeQuietFor(); got != c.want {
			t.Errorf("OVENLIGHT_DEV=%q OVENLIGHT_WAKE_QUIET_SECONDS=%q: %v", c.dev, c.seconds, got)
		}
		p, err := openPilot(t.TempDir())
		if err != nil || p.wakeQuiet != c.want {
			t.Errorf("the pilot's wakeQuiet: %v (%v)", p.wakeQuiet, err)
		}
	}
}

// An all-clear still owed survives a restart: the connector seals it again, with the same
// ID and time, for every owner phone, until it's delivered or its day of tries ends.
func TestAllClearOwedAcrossRestarts(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ctx := context.Background()
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	sends := func() []relayCall { return relay.calls("/v1/send") }
	restart := func() {
		t.Helper()
		again, err := openPilot(d.stateDir)
		if err != nil {
			t.Fatal(err)
		}
		again.relay.Base, again.now = relay.URL, clock.now
		d.pilot = again
	}
	opened := func(i int) push.UpMessage {
		t.Helper()
		var up push.UpMessage
		openMessage(t, phone, sends()[i].Body["messages"].([]any)[0].(map[string]any)["sealed"].(string), &up)
		return up
	}

	d.heartbeat()
	relay.mu.Lock()
	relay.alertedAt = wireT0.Unix() + 600
	relay.mu.Unlock()
	relay.setResult(phone.token, push.Result{Status: push.StatusFailed, Passing: true})
	clock.add(heartbeatEvery)
	d.heartbeat()
	d.allClear(ctx)
	first := opened(0)

	// Restarted before the retry, it waits for the config, which names the owner's phones,
	// and then sends the same all-clear again at once. One that fails again waits 5
	// minutes, as a first failure does.
	clock.add(time.Minute)
	restart()
	d.mu.Lock()
	d.loaded = false
	d.mu.Unlock()
	d.allClear(ctx)
	if n := len(sends()); n != 1 {
		t.Fatalf("all-clears before the config loads: %d, not 1", n)
	}
	d.mu.Lock()
	d.loaded = true
	d.mu.Unlock()
	d.allClear(ctx)
	if n := len(sends()); n != 2 {
		t.Fatalf("all-clears after a restart: %d, not 2", n)
	}
	if again := opened(1); again != first {
		t.Fatalf("the all-clear after a restart = %+v, was %+v", again, first)
	}

	clock.add(5*time.Minute - time.Second)
	d.allClear(ctx)
	if n := len(sends()); n != 2 {
		t.Fatalf("all-clears within 5 minutes of a failed resumed one: %d, not 2", n)
	}

	// Delivered, it's owed no more, even after another restart.
	relay.setResult(phone.token, push.Result{Status: push.StatusSent})
	clock.add(time.Second)
	d.allClear(ctx)
	restart()
	for range 30 {
		clock.add(time.Minute)
		d.allClear(ctx)
	}
	if n := len(sends()); n != 3 {
		t.Fatalf("all-clears once delivered: %d, not 3", n)
	}

	// One past its day of tries isn't resumed.
	relay.mu.Lock()
	relay.alertedAt += 3600
	relay.mu.Unlock()
	relay.setResult(phone.token, push.Result{Status: push.StatusFailed, Passing: true})
	clock.add(heartbeatEvery)
	d.heartbeat()
	d.allClear(ctx)
	clock.add(25 * time.Hour)
	restart()
	d.allClear(ctx)
	if n := len(sends()); n != 4 {
		t.Fatalf("all-clears after their day: %d, not 4", n)
	}
	if d.pilot.st.AllClear != nil {
		t.Fatalf("still owed after its day: %+v", d.pilot.st.AllClear)
	}
}

// A change to the settings checks in once the relay takes one, so it no longer holds an
// alert to quiet hours just turned off.
func TestAlertSettingsCheckInAtOnce(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ny := zone(t, "America/New_York")
	d.pilot.loc = ny
	clock.t = time.Date(2026, 10, 27, 23, 30, 0, 0, ny)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: &quietHours{"23:00", "07:00"}})
	d.heartbeat()
	<-d.pilot.poke
	clock.add(time.Minute)
	if err := d.pilot.setAlertSettings(alertSettings{setQuiet: true}); err != nil {
		t.Fatal(err)
	}
	if len(d.pilot.poke) != 1 {
		t.Error("the heartbeat loop wasn't poked")
	}
	d.heartbeat()
	beats := relay.calls("/v1/heartbeat")
	if len(beats) != 2 || beats[1].Body["quietUntil"] != nil {
		t.Fatalf("after quiet hours were turned off: %d check-ins, quietUntil %v", len(beats), beats[len(beats)-1].Body["quietUntil"])
	}
}

// A change that lands while a check-in reads the settings goes in the next one, a minute
// on, rather than waiting out the five.
func TestAlertSettingsChangedMidCheckIn(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ny := zone(t, "America/New_York")
	d.pilot.loc = ny
	clock.t = time.Date(2026, 10, 27, 22, 50, 0, 0, ny)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	clock.add(2 * time.Minute)
	d.pilot.lid.at = time.Time{} // the next check-in asks again
	d.pilot.lid.check = func() (bool, error) {
		d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: &quietHours{"23:00", "07:00"}})
		return false, nil
	}
	d.pilot.pokeHeartbeat()
	d.heartbeat()
	clock.add(time.Minute)
	d.heartbeat()
	beats := relay.calls("/v1/heartbeat")
	if len(beats) != 3 || beats[2].Body["quietUntil"] == nil {
		t.Fatalf("a minute after quiet hours were set mid-check-in: %d check-ins", len(beats))
	}
}

// The first lid check is waited for, failed or not. A later one that's slow holds up only
// the caller that runs it, the others answering from the last good result, or no. A check
// that fails, as a command past lidCheckTimeout does, leaves that answer standing, and
// the next check waits the hour as after a good one.
func TestLidCheckWaitsOnlyForTheFirst(t *testing.T) {
	results := make(chan error)
	started := make(chan struct{}, 1)
	w := lidWatch{check: func() (bool, error) { started <- struct{}{}; return true, <-results }}
	ask := func(at time.Time) chan bool {
		answer := make(chan bool, 1)
		go func() { answer <- w.sleepsWithLid(at) }()
		return answer
	}
	// A caller that wrongly waits on a check hears nothing until the test ends it, so this
	// bounds only a hang: an answer due comes however busy the run.
	answered := func(answer chan bool) (bool, bool) {
		select {
		case got := <-answer:
			return got, true
		case <-time.After(10 * time.Second):
			return false, false
		}
	}

	// The first check fails: the callers waiting on it hear no, and it isn't kept.
	first := ask(wireT0)
	<-started
	waiting := ask(wireT0)
	select {
	case <-waiting:
		t.Fatal("a caller didn't wait for the first lid check")
	case <-time.After(200 * time.Millisecond):
	}
	results <- errors.New("timed out")
	if got, ok := answered(first); !ok || got {
		t.Fatalf("a failed first check: %v %v", got, ok)
	}
	if got, ok := answered(waiting); !ok || got {
		t.Fatalf("waiting on a failed first check: %v %v", got, ok)
	}

	// Within the hour, no call tries again.
	if got, ok := answered(ask(wireT0.Add(59 * time.Minute))); !ok || got {
		t.Fatalf("a call within the hour of a failed check: %v %v", got, ok)
	}
	select {
	case <-started:
		t.Fatal("a failed check ran again within the hour")
	default:
	}

	// An hour on, the next call tries again, and a caller meanwhile hears no at once.
	again := ask(wireT0.Add(time.Hour))
	<-started
	if got, ok := answered(ask(wireT0.Add(time.Hour))); !ok || got {
		t.Fatalf("a caller during a retry: %v %v", got, ok)
	}
	results <- nil
	if got, ok := answered(again); !ok || !got {
		t.Fatalf("the check after a failure: %v %v", got, ok)
	}

	// An hour on, a slow check holds up no one else, and a failed one leaves the last
	// result standing for the hour.
	later := ask(wireT0.Add(2 * time.Hour))
	<-started
	if got, ok := answered(ask(wireT0.Add(2 * time.Hour))); !ok || !got {
		t.Fatalf("a caller during a later check: %v %v", got, ok)
	}
	results <- errors.New("timed out")
	if got, ok := answered(later); !ok || !got {
		t.Fatalf("a failed later check: %v %v", got, ok)
	}
	if got, ok := answered(ask(wireT0.Add(2*time.Hour + time.Minute))); !ok || !got {
		t.Fatalf("a call after a failed later check: %v %v", got, ok)
	}
	select {
	case <-started:
		t.Fatal("a failed check ran again within the hour")
	default:
	}
	retry := ask(wireT0.Add(3 * time.Hour))
	select {
	case <-started:
		results <- nil
	case <-time.After(10 * time.Second):
		t.Fatal("no check an hour after a failed one")
	}
	<-retry

	if runtime.GOOS == "windows" {
		return
	}
	defer func(was time.Duration) { lidCheckTimeout = was }(lidCheckTimeout)
	lidCheckTimeout = 100 * time.Millisecond
	start := time.Now()
	if _, err := lidCommand("sleep", "30"); err == nil || time.Since(start) > 3*time.Second {
		t.Fatalf("a command that hangs: %v after %v", err, time.Since(start))
	}
}

// A resumed all-clear goes only to the phones still owed it.
func TestAllClearResumesForThePhonesOwed(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ctx := context.Background()
	mac, pixel := newDevice(t, "a1"), newDevice(t, "c3")
	register(d.nodes["coach"], ownerID, mac.body(true))
	register(d.nodes["coach"], Identity{Login: ownerID.Login, Name: "Alex", DeviceID: "nPixel"}, pixel.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	relay.mu.Lock()
	relay.alertedAt = wireT0.Unix() + 600
	relay.mu.Unlock()
	relay.setResult(pixel.token, push.Result{Status: push.StatusFailed, Passing: true})
	clock.add(heartbeatEvery)
	d.heartbeat()
	d.allClear(ctx)
	if msgs := relay.calls("/v1/send")[0].Body["messages"].([]any); len(msgs) != 2 {
		t.Fatalf("the all-clear went to %d phones, not 2", len(msgs))
	}

	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now = relay.URL, clock.now
	d.pilot = again
	d.allClear(ctx)
	sends := relay.calls("/v1/send")
	if len(sends) != 2 {
		t.Fatalf("all-clears after a restart: %d, not 2", len(sends))
	}
	if msgs := sends[1].Body["messages"].([]any); len(msgs) != 1 || tokenOf(msgs[0]) != pixel.token {
		t.Fatalf("the resumed all-clear went to %v", msgs)
	}
}

// An all-clear the relay answers not_allowed for one of a phone's grants goes again
// with the phone's other grant: the phone isn't left showing this computer asleep.
func TestAllClearNotAllowedTriesThePhonesOtherGrant(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ctx := context.Background()
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318})
	d.nodes["notes"].setOwner(d.cfg.Owner)
	phoneB := newDevice(t, "a1")
	phoneA := phoneB
	phoneA.grant = newDevice(t, "c3").grant
	register(d.nodes["coach"], ownerID, phoneB.body(true))
	clock.add(time.Minute)
	notes := d.nodes["notes"]
	whoIsAs(notes, ownerID)
	rec := httptest.NewRecorder()
	notes.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "https://notes.tail1.ts.net"+pushPath, strings.NewReader(phoneA.body(true)))) // the phone's latest
	if rec.Code != 200 {
		t.Fatalf("notes: %d %s", rec.Code, rec.Body)
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	relay.mu.Lock()
	relay.alertedAt = wireT0.Unix() + 600
	relay.mu.Unlock()
	clock.add(heartbeatEvery)
	d.heartbeat()
	relay.mu.Lock()
	relay.notAllowed[phoneA.grant] = true
	relay.mu.Unlock()
	d.allClear(ctx)
	clock.add(allClearWait + time.Second)
	d.allClear(ctx)
	var grants []string
	for _, send := range relay.calls("/v1/send") {
		for _, m := range send.Body["messages"].([]any) {
			if tokenOf(m) == phoneB.token {
				grants = append(grants, grantOf(m))
			}
		}
	}
	if !slices.Equal(grants, []string{phoneA.grant, phoneB.grant}) || d.pilot.st.AllClear != nil {
		t.Errorf("the all-clear's grants for the phone: %q, still owed %v", grants, d.pilot.st.AllClear)
	}
}

// The all-clear goes to the phones the alert went to: the ones the relay took in the
// check-in that armed it, not one it refused past its line, nor one registered since. They
// are kept with the check-in, so a restart before the alert goes keeps them too.
func TestAllClearGoesWhereTheAlertWent(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	ctx := context.Background()
	mac, pixel, ipad := newDevice(t, "a1"), newDevice(t, "c3"), newDevice(t, "d4")
	register(d.nodes["coach"], ownerID, mac.body(true))
	register(d.nodes["coach"], Identity{Login: ownerID.Login, Name: "Alex", DeviceID: "nPixel"}, pixel.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	relay.mu.Lock()
	relay.sleepRefused[pixel.token] = true
	relay.mu.Unlock()
	d.heartbeat()

	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now, again.wake.boot = relay.URL, clock.now, d.pilot.wake.boot
	d.pilot = again
	register(d.nodes["coach"], Identity{Login: ownerID.Login, Name: "Alex", DeviceID: "nPad"}, ipad.body(true))
	relay.mu.Lock()
	relay.sleepRefused, relay.alertedAt = map[string]bool{}, wireT0.Unix()+600
	relay.mu.Unlock()
	clock.add(heartbeatEvery)
	d.heartbeat()
	d.allClear(ctx)
	sends := relay.calls("/v1/send")
	if len(sends) != 1 {
		t.Fatalf("all-clears: %d, not 1", len(sends))
	}
	if msgs := sends[0].Body["messages"].([]any); len(msgs) != 1 || tokenOf(msgs[0]) != mac.token {
		t.Fatalf("the all-clear went to %v", msgs)
	}
}

// A phone added under a check-in whose answer was lost may have had the alert that
// check-in armed, so the all-clear goes to it too.
func TestAllClearGoesWhereALostCheckInsAlertWent(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	mac, ipad := newDevice(t, "a1"), newDevice(t, "d4")
	register(d.nodes["coach"], ownerID, mac.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	register(d.nodes["coach"], Identity{Login: ownerID.Login, Name: "Alex", DeviceID: "nPad"}, ipad.body(true))
	relay.mu.Lock()
	relay.lostAnswers = 1
	relay.mu.Unlock()
	clock.add(heartbeatEvery)
	d.heartbeat()
	relay.mu.Lock()
	relay.alertedAt = clock.now().Unix() + 600
	relay.mu.Unlock()
	clock.add(heartbeatEvery)
	d.heartbeat()
	d.allClear(context.Background())
	sends := relay.calls("/v1/send")
	if len(sends) != 1 {
		t.Fatalf("all-clears: %d, not 1", len(sends))
	}
	var to []string
	for _, m := range sends[0].Body["messages"].([]any) {
		to = append(to, tokenOf(m))
	}
	if slices.Sort(to); !slices.Equal(to, []string{mac.token, ipad.token}) {
		t.Fatalf("the all-clear went to %v", to)
	}
}

// A restart after the alert went, with no owner recorded: the owner is the person coach's
// saved login names, so a check-in goes before its node is back and finds their phone. It's
// answered alertedAt, and the all-clear goes, just once.
func TestAllClearAfterARestartWithNoOwnerRecorded(t *testing.T) {
	d, relay, clock, coach, phone := restartWithNoOwner(t)
	ctx := context.Background()
	relay.mu.Lock()
	relay.alertedAt = wireT0.Unix() + 600
	relay.mu.Unlock()
	clock.add(40 * time.Minute)
	d.heartbeat()
	d.allClear(ctx)
	d.mu.Lock()
	d.nodes["coach"] = coach
	d.mu.Unlock()
	for range 3 {
		clock.add(time.Minute)
		d.heartbeat()
		d.allClear(ctx)
	}
	sends := relay.calls("/v1/send")
	if len(sends) != 1 {
		t.Fatalf("%d all-clears, not 1", len(sends))
	}
	var up push.UpMessage
	openMessage(t, phone, sends[0].Body["messages"].([]any)[0].(map[string]any)["sealed"].(string), &up)
	if up.Kind != "up" {
		t.Fatalf("sent %+v", up)
	}
}

// With no owner recorded, a node that comes back from a restart needing its login again
// still counts as the owner its saved login names, and serves nobody: no check-in goes,
// so the relay's watch sends the alert.
func TestARestartWithNoOwnerAndASignedOutNodeSendsTheAlert(t *testing.T) {
	d, relay, clock, coach, _ := restartWithNoOwner(t)
	coach.applyStatus(signedOut(coach)) // its saved state, but no network map
	d.mu.Lock()
	d.nodes["coach"] = coach
	d.mu.Unlock()
	if !d.oneOwner().is(ownerID.Login) {
		t.Errorf("the owner is %+v", d.oneOwner())
	}
	before := len(relay.calls("/v1/heartbeat"))
	for range 30 {
		clock.add(time.Minute)
		d.heartbeat()
	}
	if beats := relay.calls("/v1/heartbeat"); len(beats) != before || d.pilot.st.Watched == "" {
		t.Fatalf("%d check-ins with the node signed out, watched %q", len(beats)-before, d.pilot.st.Watched)
	}
}

// restartWithNoOwner is pilotDaemon with no owner recorded: coach's node is the owner's
// untagged one, and the relay watches for the owner's phone. Then the connector restarts,
// and coach's node, returned, isn't back yet, as after reload reads the config and before
// it starts the node.
func restartWithNoOwner(t *testing.T) (*daemon, *fakeRelay, *testClock, *appNode, device) {
	t.Helper()
	d, relay, clock := pilotDaemon(t)
	coach, phone := d.nodes["coach"], newDevice(t, "a1")
	d.mu.Lock()
	d.cfg.Owner = ""
	d.mu.Unlock()
	coach.setOwner("")
	saveLogin(t, d.stateDir, "coach", ownerID.Login)
	coach.applyStatus(signedInAs(coach, ownerID.Login))
	if rec := register(coach, ownerID, phone.body(true)); rec.Code != http.StatusOK {
		t.Fatalf("registering: %d %s", rec.Code, rec.Body)
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	if d.pilot.st.Watched == "" {
		t.Fatal("the relay isn't watching")
	}

	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now = relay.URL, clock.now
	d.pilot = again
	d.mu.Lock()
	delete(d.nodes, "coach")
	d.persons = nil
	d.adoptPersonsLocked(savedPersons(d.stateDir, d.cfg.Apps))
	d.mu.Unlock()
	return d, relay, clock, coach, phone
}

// At a start, until the config is read no app lists the owner's phones, so the heartbeat
// neither checks in nor stops a watch the relay holds. The first read brings the check-in
// at once.
func TestHeartbeatWaitsForTheConfig(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	clock.add(heartbeatEvery)
	d.mu.Lock()
	d.loaded = false // as at a start, or while config.json can't be read
	cfg := d.cfg
	d.mu.Unlock()
	d.startHeartbeat()
	time.Sleep(100 * time.Millisecond)
	if n, stops := len(relay.calls("/v1/heartbeat")), len(relay.calls("/v1/heartbeat/stop")); n != 1 || stops != 0 {
		t.Fatalf("before the config is read: %d check-ins and %d stops after the first", n-1, stops)
	}
	if err := cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	if err := d.reload(); err != nil {
		t.Fatal(err)
	}
	waitFor(t, func() bool { return len(relay.calls("/v1/heartbeat")) == 2 }, "a check-in")
	if down := len(relay.calls("/v1/heartbeat")[1].Body["down"].([]any)); down != 1 {
		t.Fatalf("the check-in carried %d alerts", down)
	}
	close(d.stopping())
	d.awaitHeartbeatEnd()
}

// A phone owed the all-clear stays owed while another goes on or is answered, until the
// relay answers for it or its day ends: one the relay refused gets it once it registers
// again, though the other phone took it meanwhile.
func TestAllClearKeepsAnUnreachableSiblingOwed(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	a, b := newDevice(t, "a1"), newDevice(t, "b2")
	register(d.nodes["coach"], ownerID, a.body(true))
	other := ownerID
	other.DeviceID = "nOther"
	register(d.nodes["coach"], other, b.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	relay.mu.Lock()
	relay.alertedAt = wireT0.Unix() + 600
	relay.mu.Unlock()
	clock.add(heartbeatEvery)
	d.heartbeat()

	relay.mu.Lock()
	relay.notAllowed[a.grant] = true
	relay.mu.Unlock()
	relay.setResult(b.token, push.Result{Status: push.StatusFailed, Passing: true})
	d.allClear(t.Context())
	if owed := d.pilot.st.AllClear; owed == nil || !slices.Contains(owed.To, a.address().ID()) {
		t.Fatal("A was not owed after not_allowed")
	}

	clock.add(allClearWait + time.Second)
	d.allClear(t.Context())
	if owed := d.pilot.st.AllClear; owed == nil || !slices.Contains(owed.To, a.address().ID()) || !slices.Contains(owed.To, b.address().ID()) {
		t.Fatalf("B failing again left owed %+v, want A and B", owed)
	}

	relay.setResult(b.token, push.Result{Status: push.StatusSent})
	clock.add(2*allClearWait + time.Second)
	d.allClear(t.Context())
	if owed := d.pilot.st.AllClear; owed == nil || !slices.Equal(owed.To, []string{a.address().ID()}) {
		t.Fatalf("B's all-clear left owed %+v, want A alone", owed)
	}

	again := a
	again.grant = newDevice(t, "zz").grant
	register(d.nodes["coach"], ownerID, again.body(true))
	clock.add(time.Second)
	d.allClear(t.Context())
	sends := relay.calls("/v1/send")
	if msgs := sends[len(sends)-1].Body["messages"].([]any); len(msgs) != 1 || tokenOf(msgs[0]) != a.token || grantOf(msgs[0]) != again.grant || d.pilot.st.AllClear != nil {
		t.Errorf("the last all-clear went to %v, still owed %+v", msgs, d.pilot.st.AllClear)
	}
}

// An all-clear owed to every owner phone, as when no alert's phones were recorded, stays
// owed to one it couldn't seal for once the others have it: it goes when that phone can
// take it, within its day.
func TestAllClearToEveryPhoneKeepsOneNotSealedForOwed(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	a, b := newDevice(t, "a1"), newDevice(t, "b2")
	register(d.nodes["coach"], ownerID, a.body(true))
	d.pilot.reg.Set(push.Registration{App: "coach", Device: "nOld", UserID: ownerID.Login, Owner: true, Sleep: true,
		To: b.address(), Grant: b.grant, Key: base64.StdEncoding.EncodeToString(make([]byte, 32)), Updated: wireT0})
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.pilot.mu.Lock()
	d.pilot.st.AllClear = &owedAllClear{ID: push.NewID(), At: wireT0.Unix(), Until: clock.now().Add(allClearFor)}
	d.pilot.mu.Unlock()
	d.allClear(t.Context())
	sends := relay.calls("/v1/send")
	if len(sends) != 1 {
		t.Fatalf("%d all-clears, not 1", len(sends))
	}
	if msgs := sends[0].Body["messages"].([]any); len(msgs) != 1 || tokenOf(msgs[0]) != a.token {
		t.Fatalf("the all-clear went to %v", msgs)
	}
	if owed := d.pilot.st.AllClear; owed == nil || !slices.Equal(owed.To, []string{b.address().ID()}) {
		t.Errorf("still owed %+v, want the phone not sealed for", owed)
	}
}

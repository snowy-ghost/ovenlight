package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"slices"
	"strings"
	"time"
)

// notifyRequest is the notify control command's message, and whom it's for: everyone
// who uses the app, or people by user ID, guest name, or the owner's login or label.
type notifyRequest struct {
	To       []string `json:"to,omitempty"`
	Everyone bool     `json:"everyone,omitempty"`
	Title    string   `json:"title"`
	Body     string   `json:"body,omitempty"`
	Path     string   `json:"path,omitempty"`
}

// handlePilotControl answers the notify and pilot-light control commands.
func (d *daemon) handlePilotControl(req controlRequest, reply controlReply) controlReply {
	if d.pilot == nil {
		return controlReply{Error: "this connector has no Pilot Light"}
	}
	switch req.Cmd {
	case "notify":
		if req.Notify == nil {
			return controlReply{Error: "nothing to send"}
		}
		n := d.node(req.Slug)
		if n == nil {
			return controlReply{Error: fmt.Sprintf("no app %q is published here; see ovenlight status", req.Slug)}
		}
		to, err := d.resolvePeople(n.App(), n.ownerLogin(), req.Notify.To)
		if err != nil {
			return controlReply{Error: err.Error()}
		}
		ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
		defer cancel()
		sent, err := d.notify(ctx, req.Slug, to, req.Notify.Everyone, req.Notify.Title, req.Notify.Body, req.Notify.Path)
		if err != nil {
			return controlReply{Error: err.Error()}
		}
		reply.Notified = &sent
	case "pilot-light":
		if req.Alerts != nil {
			if err := d.pilot.setAlerts(*req.Alerts); err != nil {
				return controlReply{Error: err.Error()}
			}
		}
	}
	v := d.pilot.view()
	reply.PilotLight = &v
	return reply
}

// resolvePeople turns what the owner typed into user IDs as apps see them: a user ID, a
// guest's name, or the owner's login or label.
func (d *daemon) resolvePeople(app App, owner string, refs []string) ([]string, error) {
	cfg := d.config()
	var ids []string
	for _, ref := range refs {
		ref = strings.TrimSpace(ref)
		switch {
		case ref == "":
			continue
		case strings.HasPrefix(ref, "guest:"):
			ids = append(ids, ref)
			continue
		case owner != "" && (sameUser(ref, owner) || cfg.OwnerLabel != "" && strings.EqualFold(ref, cfg.OwnerLabel)):
			ids = append(ids, owner)
			continue
		}
		var people []string
		d.sh.mu.Lock()
		for _, g := range d.sh.st.Guests {
			if g.Active() && g.App == app.Slug && strings.EqualFold(g.Name, ref) && !slices.Contains(people, g.UserID()) {
				people = append(people, g.UserID())
			}
		}
		d.sh.mu.Unlock()
		switch len(people) {
		case 0:
			return nil, fmt.Errorf("nobody called %q uses %s: give a guest's name or ID (see ovenlight guests), or the owner's login", ref, app.Name)
		case 1:
			ids = append(ids, people[0])
		default:
			return nil, fmt.Errorf("more than one guest of %s is called %q; use their ID from ovenlight guests", app.Name, ref)
		}
	}
	return ids, nil
}

// listFlag is a flag that may be given more than once.
type listFlag []string

func (l *listFlag) String() string { return strings.Join(*l, ", ") }

func (l *listFlag) Set(v string) error {
	*l = append(*l, v)
	return nil
}

func cmdNotify(args []string) error {
	fs, p := newFlags("notify")
	var to listFlag
	fs.Var(&to, "to", "who it's for: a guest's name or ID, or the owner's login (again for more)")
	everyone := fs.Bool("everyone", false, "everyone who uses the app")
	title := fs.String("title", "", "the notification's title")
	body := fs.String("body", "", "its text")
	path := fs.String("path", "", "where a tap opens the app, such as /today")
	asJSON := fs.Bool("json", false, "machine-readable output")
	pos, err := parseArgs(fs, args, 1)
	if err != nil {
		return err
	}
	switch {
	case len(pos) != 1:
		return errors.New("name the app: ovenlight notify <slug> --to <person> --title <text>")
	case *everyone == (len(to) > 0):
		return errors.New("say who it's for: --to <person> (again for more), or --everyone")
	}
	reply, err := callDaemonWith(p.state, controlRequest{Cmd: "notify", Slug: pos[0],
		Notify: &notifyRequest{To: to, Everyone: *everyone, Title: *title, Body: *body, Path: *path}}, 90*time.Second)
	if err != nil {
		return daemonRequired(p, err)
	}
	sent := 0
	if reply.Notified != nil {
		sent = *reply.Notified
	}
	if *asJSON {
		return json.NewEncoder(os.Stdout).Encode(map[string]int{"devices": sent})
	}
	switch sent {
	case 0:
		fmt.Println("Sent to no device: nobody it's for has a device that takes this app's notifications yet. Ovenlight registers an iPhone when it opens the app there.")
	case 1:
		fmt.Println("Sent to 1 device.")
	default:
		fmt.Printf("Sent to %d devices.\n", sent)
	}
	return nil
}

func cmdPilotLight(args []string) error {
	fs, p := newFlags("pilot-light")
	asJSON := fs.Bool("json", false, "machine-readable output")
	pos, err := parseArgs(fs, args, 2)
	if err != nil {
		return err
	}
	req := controlRequest{Cmd: "pilot-light"}
	switch {
	case len(pos) == 0:
	case len(pos) == 2 && pos[0] == "alerts" && (pos[1] == "on" || pos[1] == "off"):
		on := pos[1] == "on"
		req.Alerts = &on
	default:
		return errors.New("usage: ovenlight pilot-light [alerts on|off]")
	}
	reply, err := callDaemonWith(p.state, req, 15*time.Second)
	if err != nil {
		return daemonRequired(p, err)
	}
	if *asJSON {
		enc := json.NewEncoder(os.Stdout)
		enc.SetIndent("", "  ")
		return enc.Encode(reply.PilotLight)
	}
	fmt.Println(pilotLine(reply.PilotLight))
	return nil
}

func upperFirst(s string) string {
	if s == "" {
		return s
	}
	return strings.ToUpper(s[:1]) + s[1:]
}

// pilotLine is Pilot Light in a line, for status and pilot-light.
func pilotLine(v *pilotView) string {
	if v == nil {
		return "Pilot Light: the running connector predates it; restart it."
	}
	devices := fmt.Sprintf("%d devices take notifications", v.Devices)
	if v.Devices == 1 {
		devices = "1 device takes notifications"
	}
	alert := "the sleep alert is on"
	if !v.Alerts {
		alert = "the sleep alert is off (ovenlight pilot-light alerts on)"
	}
	switch {
	case v.Active && v.Grace:
		return fmt.Sprintf("Pilot Light: on for now, though its renewal hasn't arrived since %s. Opening Ovenlight on the iPhone that bought it sends it. %s, %s.",
			v.Expires.Local().Format("2 Jan 2006"), upperFirst(alert), devices)
	case v.Active:
		return fmt.Sprintf("Pilot Light: on until %s, %s, %s.", v.Expires.Local().Format("2 Jan 2006"), alert, devices)
	case v.Expires != nil:
		return fmt.Sprintf("Pilot Light: ended %s. Opening Ovenlight on the iPhone that bought it sends a renewal. %s.",
			v.Expires.Local().Format("2 Jan 2006"), upperFirst(devices))
	}
	return "Pilot Light: off. The owner subscribes in Ovenlight on their iPhone, under Settings."
}

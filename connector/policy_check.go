package main

import (
	"fmt"
	"strings"

	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
)

// policyFindings is what a check of the tailnet policy found: what in it lets guest devices
// reach more than their apps, and the shareable apps its rules for are gone.
type policyFindings struct {
	risks []string
	lost  []lostApp
}

// lostApp is a shareable app the policy lacks a tag or the guest rule of, as after an edit
// in the admin console, or a push of a policy kept in git.
type lostApp struct{ slug, name string }

// judgePolicy checks a policy for the sync, doctor and a new invite alike. tags are the
// guest tags devices may still join with (see prospectiveTags).
func judgePolicy(body []byte, devices []policy.Device, tags []string, cfg *Config) (f policyFindings, err error) {
	if f.risks, err = policy.GuestExposure(body, devices, tags); err != nil {
		return f, err
	}
	for _, app := range cfg.Apps {
		if !app.Shareable {
			continue
		}
		missing, err := policy.Missing(body, app.Slug)
		if err != nil {
			return f, err
		}
		if len(missing) > 0 {
			f.lost = append(f.lost, lostApp{app.Slug, app.Name})
		}
	}
	return f, nil
}

// lostRules says the policy lacks the rules of these apps, at least one.
func lostRules(apps []lostApp) string {
	names := make([]string, len(apps))
	for i, app := range apps {
		names[i] = app.name
	}
	return fmt.Sprintf("Your tailnet policy no longer has Ovenlight's rules for %s, so guests can't open %s", andList(names, 0), itThem(len(apps)))
}

// policyWarning is what status says of a policy check, "" when it found nothing.
func policyWarning(f policyFindings) string {
	warning := exposureWarning(f.risks)
	if len(f.lost) == 0 {
		return warning
	}
	if warning != "" {
		warning += ". "
	}
	return warning + lostRules(f.lost)
}

// exposureWarning is what status, guests and doctor say of risks, "" for none.
func exposureWarning(risks []string) string {
	if len(risks) == 0 {
		return ""
	}
	return "the tailnet policy lets guest devices reach more than their apps: " + strings.Join(risks, ". ")
}

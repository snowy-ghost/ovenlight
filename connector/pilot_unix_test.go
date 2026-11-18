//go:build unix

package main

import (
	"os"
	"strings"
	"testing"
)

// An app the connector runs finds its notify token in its environment, after the login
// shell's, so a variable of the same name there can't stand in for it.
func TestAppsTheConnectorRunsGetTheirNotifyToken(t *testing.T) {
	s, dir := testSupervisors(t, quick)
	s.appEnv = func(slug string) []string { return []string{"OVENLIGHT_NOTIFY_TOKEN=tok-" + slug} }
	s.findEnv = func() ([]string, error) { return append(os.Environ(), "OVENLIGHT_NOTIFY_TOKEN=from-the-shell"), nil }
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: 4317, Run: `echo "token=$OVENLIGHT_NOTIFY_TOKEN"; exec sleep 30`, Dir: dir}})
	waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "token=tok-coach\n") }, "the app's notify token")
}

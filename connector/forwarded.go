package main

import (
	"net"
	"net/http"
)

// noAddress is what the connector's own requests carry as the caller's address, those for a
// copy and check's, so the app answers them as it would a phone, not its own computer: one
// kept for documentation (RFC 5737), which belongs to nobody.
const noAddress = "192.0.2.1"

// setForwarded sets the forwarding headers of a phone's request, a copy's and check's:
// https, which is all the connector serves, the name asked for, if any, and the caller's
// address, with or without a port. It goes after applyIdentity, which drops every
// client-sent copy.
func setForwarded(h http.Header, host, addr string) {
	h.Set("X-Forwarded-Proto", "https")
	if host != "" {
		h.Set("X-Forwarded-Host", host)
	}
	if ip, _, err := net.SplitHostPort(addr); err == nil {
		addr = ip
	}
	h.Set("X-Forwarded-For", addr)
}

// proxyRejection recognizes an app that refuses a request for the address it was forwarded
// for: the same request without X-Forwarded-For gets another answer. Home Assistant says 400
// until it trusts the proxy, and an app that lets in only the addresses on its list says 403.
// It returns what to say and the setting that allows it. A 401 gets neither: it may be a
// login the app leaves out for its own computer, which the setting would leave out for
// everyone.
func proxyRejection(app App, host string, status int) (message, fix string) {
	if status != http.StatusBadRequest && status != http.StatusForbidden {
		return "", ""
	}
	req, err := appRequest(app, host, "/")
	if err != nil {
		return "", ""
	}
	req.Header.Del("X-Forwarded-For")
	resp, err := appClient.Do(req)
	if err != nil {
		return "", ""
	}
	resp.Body.Close()
	switch {
	case status == http.StatusBadRequest && resp.StatusCode != http.StatusBadRequest:
		return app.Name + " answers 400 to requests that come through a proxy, as your phone's do",
			"Add 127.0.0.1 to the app's trusted proxies setting (trusted_proxies in Home Assistant), then restart it."
	case status == http.StatusForbidden && resp.StatusCode >= 200 && resp.StatusCode < 400:
		return app.Name + " answers 403 to addresses it doesn't know, though it lets in this computer",
			"In the app's setting for allowed addresses, add your tailnet's, 100.64.0.0/10 and fd7a:115c:a1e0::/48, for the phones, " +
				"and " + noAddress + " for this check and Keep Warm's copies. Then restart it."
	}
	return "", ""
}
